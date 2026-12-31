package dev.dertyp.services.oidc

import dev.dertyp.config.OidcConfig
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.db.dbQuery
import dev.dertyp.data.PasswordLogin
import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.db.UserCapabilityTable
import dev.dertyp.db.UserIdentityTable
import dev.dertyp.db.UserTable
import dev.dertyp.services.Service
import dev.dertyp.services.UserService
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Clock
import java.util.UUID

data class UserIdentity(
    val id: UUID,
    val userId: UUID,
    val issuer: String,
    val subject: String,
    val label: String,
    val createdAt: Long,
    val lastLoginAt: Long?,
)

data class LinkedAccount(
    val identity: UserIdentity,
    val username: String,
    val displayName: String?,
    val hasPassword: Boolean,
    val mayUsePassword: Boolean,
)

enum class LinkResult { LINKED, IDENTITY_TAKEN, ACCOUNT_ALREADY_LINKED, ACCOUNT_MISSING }

enum class UnlinkResult { UNLINKED, NOT_LINKED, NO_PASSWORD, PASSWORD_LOGIN_OFF }

class UserIdentityService(
    private val serverConfig: ServerConfig,
    private val userService: UserService,
    private val clock: Clock,
) : Service() {
    private val updates = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun changes(): Flow<Unit> = updates.asSharedFlow()

    suspend fun identityOf(userId: UUID): UserIdentity? {
        val issuer = serverConfig.oidc?.issuer ?: return null
        return dbQuery { findIdentity(userId, issuer) }
    }

    suspend fun allIdentities(): List<LinkedAccount> = dbQuery {
        UserIdentityTable
            .innerJoin(UserTable)
            .select(UserIdentityTable.columns + UserTable.username + UserTable.displayName + UserTable.passwordHash + UserTable.isAdmin)
            .orderBy(UserTable.username)
            .map { row ->
                LinkedAccount(
                    identity = mapIdentity(row),
                    username = row[UserTable.username],
                    displayName = row[UserTable.displayName],
                    hasPassword = row[UserTable.passwordHash].isNotBlank(),
                    mayUsePassword = mayUsePassword(row[UserTable.isAdmin]),
                )
            }
    }

    suspend fun linkConflict(userId: UUID, identity: OidcIdentity): LinkResult? = dbQuery { findConflict(userId, identity) }

    suspend fun link(userId: UUID, identity: OidcIdentity): LinkResult = dbQuery {
        findConflict(userId, identity) ?: run {
            insertIdentity(userId, identity, signedIn = false)
            LinkResult.LINKED
        }
    }.also { if (it == LinkResult.LINKED) updates.tryEmit(Unit) }

    suspend fun unlinkRefusal(user: User): UnlinkResult? = dbQuery { findUnlinkRefusal(user) }

    suspend fun unlinkOwn(user: User): UnlinkResult {
        val issuer = serverConfig.oidc?.issuer ?: return UnlinkResult.NOT_LINKED
        return dbQuery {
            val identity = findIdentity(user.id, issuer) ?: return@dbQuery UnlinkResult.NOT_LINKED
            findUnlinkRefusal(user) ?: run {
                UserIdentityTable.deleteWhere { UserIdentityTable.id eq identity.id }
                UnlinkResult.UNLINKED
            }
        }.also { if (it == UnlinkResult.UNLINKED) updates.tryEmit(Unit) }
    }

    suspend fun removeIdentity(identityId: UUID): Boolean = dbQuery {
        UserIdentityTable.deleteWhere { UserIdentityTable.id eq identityId } > 0
    }.also { if (it) updates.tryEmit(Unit) }

    suspend fun signIn(config: OidcConfig, identity: OidcIdentity): User = dbQuery {
        val linked = UserIdentityTable
            .selectAll()
            .where { UserIdentityTable.issuer eq identity.issuer }
            .andWhere { UserIdentityTable.subject eq identity.subject }
            .singleOrNull()
            ?.let(::mapIdentity)

        val userId = if (linked != null) {
            UserIdentityTable.update({ UserIdentityTable.id eq linked.id }) {
                it[label] = identity.label
                it[lastLoginAt] = clock.millis()
            }
            linked.userId
        } else {
            createAccount(config, identity)
        }
        applyGroups(config, userId, identity)
        userService.findUserById(userId) ?: throw OidcException(OidcError.SERVER_ERROR, "The account no longer exists.")
    }.also { updates.tryEmit(Unit) }

    private fun createAccount(config: OidcConfig, identity: OidcIdentity): UUID {
        if (!config.createAccounts) {
            throw OidcException(
                OidcError.NOT_LINKED,
                "This identity is not linked to a Synara account. Connect it in the settings of your account first."
            )
        }
        val newName = identity.username?.let(::accountNameOf) ?: throw OidcException(
            OidcError.USERNAME_MISSING,
            "The sign-in provider did not send a usable user name, so no Synara account can be created."
        )
        val taken = UserTable
            .select(UserTable.username)
            .any { isSameAccountName(it[UserTable.username], newName) }
        if (taken) {
            throw OidcException(
                OidcError.USERNAME_TAKEN,
                "The user name \"$newName\" already exists on this server. If the account is yours, connect the identity " +
                    "in its settings first."
            )
        }
        val userId = UserTable.insertAndGetId {
            it[username] = newName
            it[displayName] = identity.displayName
            it[passwordHash] = ""
            it[isAdmin] = false
        }.value
        insertIdentity(userId, identity, signedIn = true)
        logger.info("Created the account \"${newName.forLog()}\" at its first OpenID Connect sign-in")
        return userId
    }

    private fun applyGroups(config: OidcConfig, userId: UUID, identity: OidcIdentity) {
        if (config.adminGroups.isEmpty() && config.capabilityGroups.isEmpty()) return
        if (identity.groups == null) {
            logger.warn(
                "The provider sent no \"${config.groupsClaim}\" claim for \"${identity.label.forLog()}\", " +
                    "the mapped rights are treated as if the user was in no group"
            )
        }
        val groups = identity.groups.orEmpty()
        if (config.adminGroups.isNotEmpty()) applyAdmin(userId, identity, config.adminGroups.any(groups::contains))
        config.capabilityGroups.forEach { (capability, names) ->
            applyCapability(userId, identity, capability, names.any(groups::contains))
        }
    }

    private fun applyAdmin(userId: UUID, identity: OidcIdentity, granted: Boolean) {
        val admins = UserTable
            .select(UserTable.id)
            .where { UserTable.isAdmin eq true }
            .orderBy(UserTable.id)
            .forUpdate()
            .map { it[UserTable.id].value }
        if (granted == userId in admins) return
        if (!granted && admins.size == 1) {
            logger.warn("\"${identity.label.forLog()}\" is in no admin group, but stays admin as the last remaining one")
            return
        }
        UserTable.update({ UserTable.id eq userId }) { it[isAdmin] = granted }
        logger.info("Admin rights of \"${identity.label.forLog()}\" ${changed(granted)} by the provider groups")
    }

    private fun applyCapability(userId: UUID, identity: OidcIdentity, capability: UserCapability, granted: Boolean) {
        val held = UserCapabilityTable
            .selectAll()
            .where { UserCapabilityTable.userId eq userId }
            .andWhere { UserCapabilityTable.capability eq capability }
            .any()
        if (held == granted) return
        if (granted) {
            UserCapabilityTable.insert {
                it[UserCapabilityTable.userId] = userId
                it[UserCapabilityTable.capability] = capability
            }
        } else {
            UserCapabilityTable.deleteWhere {
                (UserCapabilityTable.userId eq userId) and (UserCapabilityTable.capability eq capability)
            }
        }
        logger.info("Capability $capability of \"${identity.label.forLog()}\" ${changed(granted)} by the provider groups")
    }

    private fun changed(granted: Boolean): String = if (granted) "granted" else "revoked"

    private fun findUnlinkRefusal(user: User): UnlinkResult? = when {
        findPasswordHash(user.id).isBlank() -> UnlinkResult.NO_PASSWORD
        !mayUsePassword(user.isAdmin) -> UnlinkResult.PASSWORD_LOGIN_OFF
        else -> null
    }

    private fun mayUsePassword(isAdmin: Boolean): Boolean = when (serverConfig.passwordLogin) {
        PasswordLogin.EVERYONE -> true
        PasswordLogin.ADMINS -> isAdmin
        PasswordLogin.OFF -> false
    }

    private fun findIdentity(userId: UUID, issuer: String): UserIdentity? = UserIdentityTable
        .selectAll()
        .where { UserIdentityTable.userId eq userId }
        .andWhere { UserIdentityTable.issuer eq issuer }
        .singleOrNull()
        ?.let(::mapIdentity)

    private fun findPasswordHash(userId: UUID): String = UserTable
        .select(UserTable.passwordHash)
        .where { UserTable.id eq userId }
        .singleOrNull()
        ?.get(UserTable.passwordHash)
        .orEmpty()

    private fun findConflict(userId: UUID, identity: OidcIdentity): LinkResult? {
        if (UserTable.select(UserTable.id).where { UserTable.id eq userId }.empty()) return LinkResult.ACCOUNT_MISSING
        if (findIdentity(userId, identity.issuer) != null) return LinkResult.ACCOUNT_ALREADY_LINKED
        val taken = UserIdentityTable
            .selectAll()
            .where { UserIdentityTable.issuer eq identity.issuer }
            .andWhere { UserIdentityTable.subject eq identity.subject }
            .any()
        return if (taken) LinkResult.IDENTITY_TAKEN else null
    }

    private fun insertIdentity(userId: UUID, identity: OidcIdentity, signedIn: Boolean) {
        val now = clock.millis()
        UserIdentityTable.insert {
            it[UserIdentityTable.userId] = userId
            it[issuer] = identity.issuer
            it[subject] = identity.subject
            it[label] = identity.label
            it[createdAt] = now
            if (signedIn) it[lastLoginAt] = now
        }
    }

    private fun mapIdentity(row: ResultRow) = UserIdentity(
        id = row[UserIdentityTable.id].value,
        userId = row[UserIdentityTable.userId].value,
        issuer = row[UserIdentityTable.issuer],
        subject = row[UserIdentityTable.subject],
        label = row[UserIdentityTable.label],
        createdAt = row[UserIdentityTable.createdAt],
        lastLoginAt = row[UserIdentityTable.lastLoginAt],
    )
}
