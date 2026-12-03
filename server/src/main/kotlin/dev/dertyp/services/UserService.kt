package dev.dertyp.services

import at.favre.lib.crypto.bcrypt.BCrypt
import dev.dertyp.data.AuthenticationRequest
import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.data.UserPasswordHash
import dev.dertyp.data.UserProfile
import dev.dertyp.db.ImageTable
import dev.dertyp.db.UserCapabilityTable
import dev.dertyp.db.UserTable
import dev.dertyp.core.db.dbQuery
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.jdbc.*
import java.util.UUID

class RpcUserService(
    private val user: User,
    private val userService: UserService,
    private val imageService: ImageService
) : IUserService {
    override suspend fun byId(id: UUID) = userService.findUserById(id)?.let(::visibleToCaller)

    override suspend fun byUsername(username: String) = userService.findUserByUsername(username)?.let(::visibleToCaller)

    private fun visibleToCaller(found: User): User =
        if (user.isAdmin || found.id == user.id) found else found.copy(isAdmin = false, capabilities = emptyList())

    override suspend fun me() = userService.findUserById(user.id)!!

    override suspend fun allUsers(): List<User> = userService.queryUser()

    override suspend fun allProfiles(): List<UserProfile> = userService.allProfiles()

    override suspend fun setProfileImage(bytes: ByteArray) {
        val imageId = imageService.createImage(bytes, "profile")
        userService.updateProfileImage(user.id, imageId)
    }

    override suspend fun setDisplayName(name: String?) {
        userService.updateDisplayName(user.id, name)
    }

    override suspend fun setCapabilities(id: UUID, capabilities: List<UserCapability>) {
        userService.setCapabilities(id, capabilities)
    }

    override suspend fun createUser(
        user: AuthenticationRequest,
        isAdmin: Boolean,
        capabilities: List<UserCapability>
    ): User? {
        return userService.createUser(user, isAdmin, capabilities)
    }
}

class UserService : Service() {
    companion object {
        fun mapUser(row: ResultRow): User {
            return User(
                id = row[UserTable.id].value,
                username = row[UserTable.username],
                displayName = row[UserTable.displayName],
                isAdmin = row[UserTable.isAdmin],
                profileImageId = row[UserTable.profileImage]?.value,
                blurHash = row.getOrNull(ImageTable.blurHash)
            )
        }
    }

    private fun map(row: ResultRow) = mapUser(row)

    suspend fun findUserById(id: UUID): User? = queryUser {
        where { UserTable.id eq id }
    }.singleOrNull()

    suspend fun findUserByUsername(username: String): User? = queryUser {
        where { UserTable.username eq username }
    }.singleOrNull()

    suspend fun findAdmin(): User? = dbQuery {
        UserTable
            .selectAll()
            .where { UserTable.isAdmin eq true }
            .map(::map)
            .firstOrNull()
    }

    suspend fun allProfiles(): List<UserProfile> = dbQuery {
        UserTable
            .leftJoin(ImageTable, onColumn = { UserTable.profileImage }, otherColumn = { ImageTable.id })
            .select(UserTable.id, UserTable.username, UserTable.displayName, UserTable.profileImage, ImageTable.blurHash)
            .orderBy(UserTable.username)
            .map {
                UserProfile(
                    id = it[UserTable.id].value,
                    username = it[UserTable.username],
                    displayName = it[UserTable.displayName],
                    profileImageId = it[UserTable.profileImage]?.value,
                    blurHash = it.getOrNull(ImageTable.blurHash),
                )
            }
    }

    suspend fun updateProfileImage(id: UUID, imageId: UUID?) = dbQuery {
        UserTable.update({ UserTable.id eq id }) {
            it[profileImage] = imageId
        }
    }

    suspend fun updateDisplayName(id: UUID, name: String?) = dbQuery {
        UserTable.update({ UserTable.id eq id }) {
            it[displayName] = name
        }
    }

    suspend fun setCapabilities(id: UUID, capabilities: List<UserCapability>) = dbQuery {
        UserCapabilityTable.deleteWhere { userId eq id }
        UserCapabilityTable.batchInsert(capabilities) {
            this[UserCapabilityTable.userId] = id
            this[UserCapabilityTable.capability] = it
        }
    }

    suspend fun createUser(
        user: AuthenticationRequest,
        isAdmin: Boolean = false,
        capabilities: List<UserCapability> = emptyList()
    ): User? {
        val createdUser = dbQuery {
            UserTable.batchInsert(listOf(user)) {
                this[UserTable.username] = it.username
                this[UserTable.passwordHash] = BCrypt.withDefaults()
                    .hashToString(12, it.password.toCharArray())
                this[UserTable.isAdmin] = isAdmin
            }.map(::map)
        }.singleOrNull()

        if (createdUser != null && capabilities.isNotEmpty()) {
            setCapabilities(createdUser.id, capabilities)
            return findUserById(createdUser.id)
        }

        return createdUser
    }

    suspend fun passwordHashOf(username: String): String? = dbQuery {
        UserTable
            .select(UserTable.passwordHash)
            .where { UserTable.username eq username }
            .singleOrNull()
            ?.get(UserTable.passwordHash)
    }

    suspend fun passwordHashes(): List<UserPasswordHash> = dbQuery {
        UserTable
            .select(UserTable.id, UserTable.passwordHash)
            .map { UserPasswordHash(id = it[UserTable.id].value, passwordHash = it[UserTable.passwordHash]) }
    }

    suspend fun setPasswordHash(id: UUID, hash: String) = dbQuery {
        UserTable.update({ UserTable.id eq id }) {
            it[passwordHash] = hash
        }
    }

    suspend fun upsertUser(user: User) = dbQuery {
        UserTable.upsert(onUpdateExclude = listOf(UserTable.passwordHash)) {
            it[id] = user.id
            it[username] = user.username
            it[passwordHash] = ""
            it[displayName] = user.displayName
            it[isAdmin] = user.isAdmin
            it[profileImage] = user.profileImageId
        }

        UserCapabilityTable.deleteWhere { userId eq user.id }
        UserCapabilityTable.batchInsert(user.capabilities) {
            this[UserCapabilityTable.userId] = user.id
            this[UserCapabilityTable.capability] = it
        }
    }

    suspend fun queryUser(query: Query.() -> Query = { this }): List<User> {
        return dbQuery {
            val users = UserTable
                .leftJoin(ImageTable, onColumn = { UserTable.profileImage }, otherColumn = { ImageTable.id })
                .selectAll()
                .query()
                .map(::map)

            val userIds = users.map { it.id }
            val capabilitiesMap = UserCapabilityTable
                .selectAll()
                .where { UserCapabilityTable.userId inList userIds }
                .groupBy { it[UserCapabilityTable.userId].value }
                .mapValues { entry -> entry.value.map { it[UserCapabilityTable.capability] } }

            users.map { user ->
                user.copy(capabilities = capabilitiesMap[user.id] ?: emptyList())
            }
        }
    }
}
