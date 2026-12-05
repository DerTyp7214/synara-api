package dev.dertyp.services

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.data.Image
import dev.dertyp.data.MergeArtists
import dev.dertyp.data.MusicBrainzArtist
import dev.dertyp.data.SplitArtist
import dev.dertyp.db.*
import dev.dertyp.services.metadata.CachedMusicBrainzService
import dev.dertyp.services.release.ArtistSourceRuleKind
import dev.dertyp.services.release.ArtistSourceRulePolarity
import dev.dertyp.services.release.ReleaseArtistService
import dev.dertyp.services.metadata.MusicBrainzCacheService
import dev.dertyp.services.metadata.MusicBrainzService
import dev.dertyp.testing.entityChangeTables
import dev.dertyp.testing.entityEventsModule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.util.UUID

class ArtistServiceTest : KoinTest {
    private lateinit var database: Database
    private lateinit var service: ArtistService
    private val musicBrainzService = mockk<MusicBrainzService>()
    private val metadataFetchingService = mockk<MetadataFetchingService>(relaxed = true)
    private val imageService = mockk<ImageService>(relaxed = true)

    fun setup(dialect: DbDialect) {
        startKoin {
            modules(module {
                includes(entityEventsModule())
                single { musicBrainzService }
                single { metadataFetchingService }
                single { MusicBrainzCacheService() }
                single { imageService }
                single { CachedMusicBrainzService(get(), get()) }
                single { SongService() }
                single { AlbumService() }
                single { GenreService() }
                single { ReleaseArtistService() }
                single { LibraryFileDeleter() }
                single { mockk<RedisSearchService>(relaxed = true) }
            })
        }

        database = TestDatabase.connect(
            dialect, "artist_test",
            *entityChangeTables,
            UserTable,
            ArtistTable,
            ArtistMusicBrainzTable,
            ArtistAliasTable,
            FollowedArtistTable,
            ArtistSplitAliasTable,
            ImageTable,
            ImageMetadataTable,
            SongTable, SongVariantTable,
            SongArtistTable,
            AlbumTable,
            AlbumArtistTable,
            ArtistMemberTable,
            GenreTable,
            ArtistGenreTable,
            SongGenreTable,
            AlbumGenreTable,
            CollectionTable,
            CollectionArtistTable,
            *allMusicBrainzTables,
            RecentReleaseTable,
            ProviderReleaseTable,
            HiddenReleaseTable,
            ArtistSourceRuleTable,
            ReleaseArtistTable
        )

        service = ArtistService()
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byId should return artist if it exists`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val id = UUID.randomUUID()
        transaction(database) {
            ArtistTable.insert {
                it[ArtistTable.id] = id
                it[name] = "Test Artist"
                it[isGroup] = false
                it[about] = ""
            }
        }

        val artist = service.byId(id)
        assertNotNull(artist)
        assertEquals(id, artist?.id)
        assertEquals("Test Artist", artist?.name)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byId should return artist with image blurHash`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        val imageId = UUID.randomUUID()
        transaction(database) {
            ImageTable.insert {
                it[id] = imageId
                it[path] = "test.jpg"
                it[imageHash] = "hash"
                it[origin] = "test"
                it[blurHash] = "test_blurhash"
            }
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Artist with Image"
                it[image] = imageId
            }
        }

        val artist = service.byId(artistId)
        assertNotNull(artist)
        assertEquals(imageId, artist?.imageId)
        assertEquals("test_blurhash", artist?.blurHash)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should find artists by name`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        transaction(database) {
            val unrelatedGroupId = UUID.randomUUID()
            ArtistTable.insert {
                it[id] = unrelatedGroupId
                it[name] = "The Beatles"
                it[isGroup] = true
                it[about] = ""
            }
            val johnLennonId = UUID.randomUUID()
            ArtistTable.insert {
                it[id] = johnLennonId
                it[name] = "John Lennon"
                it[isGroup] = false
            }
            ArtistMemberTable.insert {
                it[artistId] = johnLennonId
                it[groupId] = unrelatedGroupId
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "Metallica"
                it[isGroup] = true
                it[about] = ""
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "Megadeth"
                it[isGroup] = true
                it[about] = ""
            }
        }

        val result = service.rankedSearch(0, 10, "Metal")
        assertEquals(1, result.data.size)
        assertEquals("Metallica", result.data[0].name)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should find groups by member name`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val testGroupId = UUID.randomUUID()
        val testMemberId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = testGroupId
                it[name] = "The Beatles"
                it[isGroup] = true
            }
            ArtistTable.insert {
                it[id] = testMemberId
                it[name] = "John Lennon"
            }
            ArtistMemberTable.insert {
                it[artistId] = testMemberId
                it[groupId] = testGroupId
            }
        }

        val result = service.rankedSearch(0, 10, "Lennon")
        assertTrue(result.data.any { it.name == "The Beatles" }, "Should find the group by member name")
        assertTrue(result.data.any { it.name == "John Lennon" }, "Should find the member by its own name")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should find members by group name`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val testGroupId = UUID.randomUUID()
        val testMemberId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = testGroupId
                it[name] = "The Beatles"
                it[isGroup] = true
            }
            ArtistTable.insert {
                it[id] = testMemberId
                it[name] = "John Lennon"
            }
            ArtistMemberTable.insert {
                it[artistId] = testMemberId
                it[groupId] = testGroupId
            }
        }

        val result = service.rankedSearch(0, 10, "Beatles")
        assertTrue(result.data.any { it.name == "John Lennon" }, "Should find the member by group name")
        assertTrue(result.data.any { it.name == "The Beatles" }, "Should find the group by its own name")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should support negative keywords with group member name`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val testGroupId = UUID.randomUUID()
        val testMemberId = UUID.randomUUID()
        val testArtistId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = testGroupId
                it[name] = "The Beatles"
                it[isGroup] = true
            }
            ArtistTable.insert {
                it[id] = testMemberId
                it[name] = "John Lennon"
            }
            ArtistMemberTable.insert {
                it[artistId] = testMemberId
                it[groupId] = testGroupId
            }
            ArtistTable.insert {
                it[id] = testArtistId
                it[name] = "Beatles Tribute"
            }
        }

        val result = service.rankedSearch(0, 10, "Beatles -Lennon")
        assertTrue(result.data.any { it.name == "Beatles Tribute" })
        assertFalse(result.data.any { it.name == "John Lennon" })
        assertFalse(result.data.any { it.name == "The Beatles" })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should find all members by group name`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val testGroupId = UUID.randomUUID()
        val testMember1Id = UUID.randomUUID()
        val testMember2Id = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = testGroupId
                it[name] = "The Beatles"
                it[isGroup] = true
            }
            ArtistTable.insert {
                it[id] = testMember1Id
                it[name] = "John Lennon"
            }
            ArtistTable.insert {
                it[id] = testMember2Id
                it[name] = "Paul McCartney"
            }
            ArtistMemberTable.insert {
                it[artistId] = testMember1Id
                it[groupId] = testGroupId
            }
            ArtistMemberTable.insert {
                it[artistId] = testMember2Id
                it[groupId] = testGroupId
            }
        }

        val result = service.rankedSearch(0, 10, "Beatles")
        assertTrue(result.data.any { it.name == "John Lennon" })
        assertTrue(result.data.any { it.name == "Paul McCartney" })
        assertTrue(result.data.any { it.name == "The Beatles" })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should find artists with short names`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        transaction(database) {
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "ABC"
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "XYZ"
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "A"
            }
        }

        val result3Chars = service.rankedSearch(0, 10, "ABC")
        assertEquals(1, result3Chars.data.size)
        assertEquals("ABC", result3Chars.data[0].name)

        val result1Char = service.rankedSearch(0, 10, "A")
        assertTrue(result1Char.data.any { it.name == "A" })
        assertTrue(result1Char.data.any { it.name == "ABC" })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should prioritize exact matches over partial matches`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        transaction(database) {
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "MARINA"
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "RIN"
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "CORINA"
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "GRIND"
            }
        }

        val result = service.rankedSearch(0, 10, "RIN")
        assertEquals("RIN", result.data[0].name, "Exact match 'RIN' should be the first result")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should be case-insensitive for exact matches`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        transaction(database) {
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "Rin"
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "MARINA"
            }
        }

        val result = service.rankedSearch(0, 10, "RIN")
        assertEquals("Rin", result.data[0].name, "Exact match 'Rin' should be found for query 'RIN'")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should handle multiple tokens with exact match`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        transaction(database) {
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "The Offspring"
            }
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "Offspring"
            }
        }

        val result = service.rankedSearch(0, 10, "Offspring")
        assertEquals(
            "Offspring",
            result.data[0].name,
            "Exact match 'Offspring' should be preferred over 'The Offspring'"
        )
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should prioritize exact name match over alias partial match`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        transaction(database) {
            val artist1Id = UUID.randomUUID()
            ArtistTable.insert {
                it[id] = artist1Id
                it[name] = "RIN"
            }

            val artist2Id = UUID.randomUUID()
            ArtistTable.insert {
                it[id] = artist2Id
                it[name] = "Other"
            }
            ArtistAliasTable.insert {
                it[artistId] = artist2Id
                it[name] = "MARINA"
            }
        }

        val result = service.rankedSearch(0, 10, "RIN")
        assertEquals("RIN", result.data[0].name, "Exact match in main column should be first")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `createArtist should create a new artist`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val name = "New Artist"
        val created = service.createArtist(name)

        assertNotNull(created)
        assertEquals(name, created.name)

        val fromDb = service.byId(created.id)
        assertNotNull(fromDb)
        assertEquals(name, fromDb?.name)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `createArtist should support more data`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val name = "New Group"
        val about = "About the group"
        val mbId = UUID.randomUUID()
        transaction(database) {
            MBArtistTable.insert {
                it[id] = mbId
                it[this.name] = name
                it[sortName] = name
            }
        }
        val created = service.createArtist(name, isGroup = true, about = about, musicBrainzId = mbId)

        assertNotNull(created)
        assertEquals(name, created.name)
        assertEquals(true, created.isGroup)
        assertEquals(about, created.about)
        assertEquals(mbId, created.musicBrainzId)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byIds should return multiple artists`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val ids = List(3) { UUID.randomUUID() }
        transaction(database) {
            ids.forEachIndexed { index, id ->
                ArtistTable.insert {
                    it[ArtistTable.id] = id
                    it[name] = "Artist $index"
                }
            }
        }

        val artists = service.byIds(ids)
        assertEquals(3, artists.size)
        assertEquals(ids.toSet(), artists.map { it.id }.toSet())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `allArtists should return paginated results`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        transaction(database) {
            repeat(5) {
                ArtistTable.insert {
                    it[id] = UUID.randomUUID()
                    it[name] = "Artist $it"
                }
            }
        }

        val result = service.allArtists(0, 3)
        assertEquals(3, result.data.size)
        assertEquals(5, result.total)
        assertEquals(true, result.hasNextPage)
    }

    private fun numbered(number: Int): UUID = UUID(0L, number.toLong())

    private val artistsInInsertionOrder = listOf(
        "Zed" to numbered(8),
        "Gamma" to numbered(5),
        "beta" to numbered(6),
        "ALPHA" to numbered(3),
        "10cc" to numbered(7),
        "Gamma" to numbered(4),
        "Alpha" to numbered(2),
        "alpha" to numbered(1),
    )

    private val artistsInListOrder = listOf(
        "10cc" to numbered(7),
        "alpha" to numbered(1),
        "Alpha" to numbered(2),
        "ALPHA" to numbered(3),
        "beta" to numbered(6),
        "Gamma" to numbered(4),
        "Gamma" to numbered(5),
        "Zed" to numbered(8),
    )

    private fun insertArtistsInInsertionOrder() = transaction(database) {
        artistsInInsertionOrder.forEach { (artistName, artistId) ->
            ArtistTable.insert {
                it[id] = artistId
                it[name] = artistName
            }
        }
        listOf("First alias", "Second alias").forEach { aliasName ->
            ArtistAliasTable.insert {
                it[artistId] = numbered(3)
                it[name] = aliasName
            }
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `allArtists orders by name without regard to case and then by id`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        insertArtistsInInsertionOrder()

        val whole = service.allArtists(0, 50)

        assertEquals(artistsInListOrder, whole.data.map { it.name to it.id })
        assertEquals(8, whole.total)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `allArtists pages follow the order of the whole list`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        insertArtistsInInsertionOrder()

        val pages = (0..3).map { service.allArtists(it, 3) }

        assertEquals(listOf(3, 3, 2, 0), pages.map { it.data.size })
        assertEquals(listOf(8, 8, 8, 8), pages.map { it.total })
        assertEquals(artistsInListOrder, pages.flatMap { page -> page.data.map { it.name to it.id } })
        assertEquals(pages[1].data, service.allArtists(1, 3).data)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byGroup orders the members like the list of all artists across pages`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        insertArtistsInInsertionOrder()
        val band = numbered(9)
        transaction(database) {
            ArtistTable.insert {
                it[id] = band
                it[name] = "Band"
                it[isGroup] = true
            }
        }
        service.setGroup(band, artistsInInsertionOrder.map { it.second })

        val pages = (0..2).map { service.byGroup(it, 3, band) }

        assertEquals(artistsInListOrder, pages.flatMap { page -> page.data.map { it.name to it.id } })
        assertEquals(artistsInListOrder, service.byGroup(0, 50, band).data.map { it.name to it.id })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `setGroup and byGroup should manage artist groups`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val groupId = UUID.randomUUID()
        val memberIds = List(2) { UUID.randomUUID() }

        transaction(database) {
            ArtistTable.insert {
                it[id] = groupId
                it[name] = "The Group"
                it[isGroup] = true
            }
            memberIds.forEach { memberId ->
                ArtistTable.insert {
                    it[id] = memberId
                    it[name] = "Member $memberId"
                }
            }
        }

        service.setGroup(groupId, memberIds)

        val group = service.byId(groupId)
        assertEquals(2, group?.artists?.size)

        val membersResult = service.byGroup(0, 10, groupId)
        assertEquals(2, membersResult.data.size)
        assertEquals(memberIds.toSet(), membersResult.data.map { it.id }.toSet())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byGroup should not return duplicate members when an artist is followed by multiple users or has multiple genres`(
        dialect: DbDialect
    ) = runBlocking {
        setup(dialect)
        val testGroupId = UUID.randomUUID()
        val testMemberId = UUID.randomUUID()
        val user1Id = UUID.randomUUID()
        val user2Id = UUID.randomUUID()
        val genre1Id = UUID.randomUUID()
        val genre2Id = UUID.randomUUID()

        transaction(database) {
            UserTable.insert {
                it[id] = user1Id
                it[username] = "user1"
                it[passwordHash] = "hash"
            }
            UserTable.insert {
                it[id] = user2Id
                it[username] = "user2"
                it[passwordHash] = "hash"
            }
            ArtistTable.insert {
                it[id] = testGroupId
                it[name] = "The Group"
                it[isGroup] = true
            }
            ArtistTable.insert {
                it[id] = testMemberId
                it[name] = "The Member"
            }
            ArtistMemberTable.insert {
                it[artistId] = testMemberId
                it[groupId] = testGroupId
            }
            FollowedArtistTable.insert {
                it[userId] = user1Id
                it[artistId] = testMemberId
            }
            FollowedArtistTable.insert {
                it[userId] = user2Id
                it[artistId] = testMemberId
            }
            GenreTable.insert {
                it[id] = genre1Id
                it[name] = "Genre 1"
            }
            GenreTable.insert {
                it[id] = genre2Id
                it[name] = "Genre 2"
            }
            ArtistGenreTable.insert {
                it[artistId] = testMemberId
                it[genreId] = genre1Id
            }
            ArtistGenreTable.insert {
                it[artistId] = testMemberId
                it[genreId] = genre2Id
            }
        }

        val group = service.byId(testGroupId)
        assertNotNull(group)
        assertEquals(1, group?.artists?.size, "Group should have exactly one member")
        assertEquals(testMemberId, group?.artists?.firstOrNull()?.id)

        val result = service.byGroup(0, 10, testGroupId)
        assertEquals(1, result.data.size, "byGroup should return exactly one member")
        assertEquals(testMemberId, result.data[0].id)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rankedSearch should find artists by MusicBrainz metadata`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        val mbId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Library Name"
            }
            MBArtistTable.insert {
                it[id] = mbId
                it[name] = "MusicBrainz Name"
                it[sortName] = "MusicBrainz Name"
                it[disambiguation] = "Special Disambiguation"
            }
            ArtistMusicBrainzTable.insert {
                it[this.artistId] = artistId
                it[musicBrainzId] = mbId
            }
            MBArtistAliasTable.insert {
                it[MBArtistAliasTable.artistId] = mbId
                it[name] = "MB Alias"
                it[sortName] = "MB Alias"
            }
        }

        val mbNameResult = service.rankedSearch(0, 10, "MusicBrainz")
        assertEquals(1, mbNameResult.data.size)
        assertEquals(artistId, mbNameResult.data[0].id)

        val mbDisambiguationResult = service.rankedSearch(0, 10, "Special")
        assertEquals(1, mbDisambiguationResult.data.size)
        assertEquals(artistId, mbDisambiguationResult.data[0].id)

        val mbAliasResult = service.rankedSearch(0, 10, "Alias")
        assertEquals(1, mbAliasResult.data.size)
        assertEquals(artistId, mbAliasResult.data[0].id)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists should combine multiple artists into one`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId1 = UUID.randomUUID()
        val artistId2 = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = artistId1
                it[name] = "Artist A"
            }
            ArtistTable.insert {
                it[id] = artistId2
                it[name] = "Artist B"
            }
        }

        val mergeArtists = MergeArtists(
            name = "Merged Artist",
            artistIds = listOf(artistId1, artistId2),
            image = null
        )

        val merged = service.mergeArtists(mergeArtists)
        assertNotNull(merged)
        assertEquals("Merged Artist", merged?.name)

        val aliases = transaction(database) {
            ArtistAliasTable.selectAll().where { ArtistAliasTable.artistId eq merged!!.id }
                .map { it[ArtistAliasTable.name] }
        }
        assertTrue(aliases.contains("Artist A"))
        assertTrue(aliases.contains("Artist B"))

        assertEquals(null, service.byId(artistId1))
        assertEquals(null, service.byId(artistId2))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists repoints collection memberships to the merged artist`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId1 = UUID.randomUUID()
        val artistId2 = UUID.randomUUID()
        val collectionId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = artistId1; it[name] = "Artist A" }
            ArtistTable.insert { it[id] = artistId2; it[name] = "Artist B" }
            val userId = UserTable.insert { it[username] = "u"; it[passwordHash] = "p" }[UserTable.id]
            CollectionTable.insert { it[id] = collectionId; it[name] = "C"; it[creator] = userId }

            CollectionArtistTable.insert {
                it[CollectionArtistTable.collectionId] = collectionId; it[artistId] = artistId1
            }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(artistId1, artistId2)))
        assertNotNull(merged)

        val artistsInCollection = transaction(database) {
            CollectionArtistTable.selectAll().where { CollectionArtistTable.collectionId eq collectionId }
                .map { it[CollectionArtistTable.artistId].value }
        }

        assertEquals(listOf(merged!!.id), artistsInCollection)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists collapses a collection holding several merged artists into one row`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val artistId1 = UUID.randomUUID()
            val artistId2 = UUID.randomUUID()
            val collectionId = UUID.randomUUID()

            transaction(database) {
                ArtistTable.insert { it[id] = artistId1; it[name] = "Artist A" }
                ArtistTable.insert { it[id] = artistId2; it[name] = "Artist B" }
                val userId = UserTable.insert { it[username] = "u"; it[passwordHash] = "p" }[UserTable.id]
                CollectionTable.insert { it[id] = collectionId; it[name] = "C"; it[creator] = userId }

                CollectionArtistTable.insert {
                    it[CollectionArtistTable.collectionId] = collectionId; it[artistId] = artistId1
                }
                CollectionArtistTable.insert {
                    it[CollectionArtistTable.collectionId] = collectionId; it[artistId] = artistId2
                }
            }

            val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(artistId1, artistId2)))
            assertNotNull(merged)

            val artistsInCollection = transaction(database) {
                CollectionArtistTable.selectAll().where { CollectionArtistTable.collectionId eq collectionId }
                    .map { it[CollectionArtistTable.artistId].value }
            }

            assertEquals(listOf(merged!!.id), artistsInCollection)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists repoints followers to the merged artist`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId1 = UUID.randomUUID()
        val artistId2 = UUID.randomUUID()
        val userId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = artistId1; it[name] = "Artist A" }
            ArtistTable.insert { it[id] = artistId2; it[name] = "Artist B" }
            UserTable.insert { it[id] = userId; it[username] = "u"; it[passwordHash] = "p" }

            FollowedArtistTable.insert { it[FollowedArtistTable.userId] = userId; it[artistId] = artistId1 }
            FollowedArtistTable.insert { it[FollowedArtistTable.userId] = userId; it[artistId] = artistId2 }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(artistId1, artistId2)))
        assertNotNull(merged)

        val follows = transaction(database) {
            FollowedArtistTable.selectAll()
                .map { it[FollowedArtistTable.userId].value to it[FollowedArtistTable.artistId].value }
        }

        assertEquals(listOf(userId to merged!!.id), follows)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists repoints group memberships and drops self-membership`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val memberId = UUID.randomUUID()
        val otherMergedId = UUID.randomUUID()
        val groupId = UUID.randomUUID()
        val standaloneMemberId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = memberId; it[name] = "Member" }
            ArtistTable.insert { it[id] = otherMergedId; it[name] = "Other" }
            ArtistTable.insert { it[id] = groupId; it[name] = "Group"; it[isGroup] = true }
            ArtistTable.insert { it[id] = standaloneMemberId; it[name] = "Standalone" }

            ArtistMemberTable.insert { it[artistId] = memberId; it[this.groupId] = groupId }
            ArtistMemberTable.insert { it[artistId] = memberId; it[this.groupId] = otherMergedId }
            ArtistMemberTable.insert { it[artistId] = standaloneMemberId; it[this.groupId] = otherMergedId }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(memberId, otherMergedId)))
        assertNotNull(merged)

        val memberships = transaction(database) {
            ArtistMemberTable.selectAll()
                .map { it[ArtistMemberTable.artistId].value to it[ArtistMemberTable.groupId].value }.toSet()
        }
        assertEquals(setOf(merged!!.id to groupId, standaloneMemberId to merged.id), memberships)
    }

    private fun memberships() = transaction(database) {
        ArtistMemberTable.selectAll()
            .map { it[ArtistMemberTable.artistId].value to it[ArtistMemberTable.groupId].value }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists of a group and a non-group gives a group that returns its members`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val groupId = UUID.randomUUID()
            val soloId = UUID.randomUUID()
            val memberIds = List(2) { UUID.randomUUID() }

            transaction(database) {
                ArtistTable.insert { it[id] = groupId; it[name] = "Group"; it[isGroup] = true }
                ArtistTable.insert { it[id] = soloId; it[name] = "Solo" }
                memberIds.forEachIndexed { index, memberId ->
                    ArtistTable.insert { it[id] = memberId; it[name] = "Member $index" }
                    ArtistMemberTable.insert { it[artistId] = memberId; it[this.groupId] = groupId }
                }
            }

            val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(soloId, groupId)))
            assertNotNull(merged)

            assertTrue(merged!!.isGroup)
            assertEquals(memberIds.toSet(), merged.artists.map { it.id }.toSet())

            val fetched = service.byId(merged.id)
            assertEquals(true, fetched?.isGroup)
            assertEquals(memberIds.toSet(), fetched?.artists?.map { it.id }?.toSet())
            assertEquals(memberIds.toSet(), service.byGroup(0, 10, merged.id).data.map { it.id }.toSet())
            assertEquals(memberIds.map { it to merged.id }.toSet(), memberships().toSet())
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists of two groups gives the union of their members without duplicates`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val firstGroupId = UUID.randomUUID()
            val secondGroupId = UUID.randomUUID()
            val onlyFirstId = UUID.randomUUID()
            val onlySecondId = UUID.randomUUID()
            val sharedId = UUID.randomUUID()

            transaction(database) {
                ArtistTable.insert { it[id] = firstGroupId; it[name] = "First Group"; it[isGroup] = true }
                ArtistTable.insert { it[id] = secondGroupId; it[name] = "Second Group"; it[isGroup] = true }
                ArtistTable.insert { it[id] = onlyFirstId; it[name] = "Only First" }
                ArtistTable.insert { it[id] = onlySecondId; it[name] = "Only Second" }
                ArtistTable.insert { it[id] = sharedId; it[name] = "Shared" }

                ArtistMemberTable.insert { it[artistId] = onlyFirstId; it[groupId] = firstGroupId }
                ArtistMemberTable.insert { it[artistId] = sharedId; it[groupId] = firstGroupId }
                ArtistMemberTable.insert { it[artistId] = onlySecondId; it[groupId] = secondGroupId }
                ArtistMemberTable.insert { it[artistId] = sharedId; it[groupId] = secondGroupId }
            }

            val merged = service.mergeArtists(
                MergeArtists(name = "Merged", artistIds = listOf(firstGroupId, secondGroupId))
            )
            assertNotNull(merged)

            val expectedMembers = setOf(onlyFirstId, onlySecondId, sharedId)
            assertTrue(merged!!.isGroup)
            assertEquals(3, merged.artists.size)
            assertEquals(expectedMembers, merged.artists.map { it.id }.toSet())

            val members = service.byGroup(0, 10, merged.id)
            assertEquals(3, members.data.size)
            assertEquals(expectedMembers, members.data.map { it.id }.toSet())

            val rows = memberships()
            assertEquals(3, rows.size)
            assertEquals(expectedMembers.map { it to merged.id }.toSet(), rows.toSet())
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists of a group and one of its members does not make the artist a member of itself`(
        dialect: DbDialect
    ) = runBlocking {
        setup(dialect)
        val groupId = UUID.randomUUID()
        val mergedMemberId = UUID.randomUUID()
        val otherMemberId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = groupId; it[name] = "Group"; it[isGroup] = true }
            ArtistTable.insert { it[id] = mergedMemberId; it[name] = "Merged Member" }
            ArtistTable.insert { it[id] = otherMemberId; it[name] = "Other Member" }

            ArtistMemberTable.insert { it[artistId] = mergedMemberId; it[this.groupId] = groupId }
            ArtistMemberTable.insert { it[artistId] = otherMemberId; it[this.groupId] = groupId }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(groupId, mergedMemberId)))
        assertNotNull(merged)

        assertTrue(merged!!.isGroup)
        assertEquals(listOf(otherMemberId), merged.artists.map { it.id })
        assertEquals(listOf(otherMemberId), service.byGroup(0, 10, merged.id).data.map { it.id })
        assertEquals(listOf(otherMemberId to merged.id), memberships())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists of two non-groups stays a non-group`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId1 = UUID.randomUUID()
        val artistId2 = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = artistId1; it[name] = "Artist A" }
            ArtistTable.insert { it[id] = artistId2; it[name] = "Artist B" }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(artistId1, artistId2)))
        assertNotNull(merged)

        assertFalse(merged!!.isGroup)
        assertEquals(emptyList<UUID>(), merged.artists.map { it.id })
        assertEquals(false, service.byId(merged.id)?.isGroup)
        assertEquals(emptyList<Pair<UUID, UUID>>(), memberships())
    }

    private fun insertSelectableImage(imageId: UUID) {
        transaction(database) {
            ImageTable.insert {
                it[id] = imageId
                it[path] = "$imageId.jpg"
                it[imageHash] = "hash-$imageId"
                it[origin] = "test"
            }
        }
        coEvery { imageService.byId(imageId) } returns Image(
            id = imageId,
            path = "$imageId.jpg",
            imageHash = "hash-$imageId",
            origin = "test"
        )
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists keeps the biography of the artist whose image is chosen`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val firstId = UUID.randomUUID()
        val secondId = UUID.randomUUID()
        val firstImageId = UUID.randomUUID()
        val secondImageId = UUID.randomUUID()
        insertSelectableImage(firstImageId)
        insertSelectableImage(secondImageId)

        transaction(database) {
            ArtistTable.insert { it[id] = firstId; it[name] = "Artist A"; it[about] = "Biography A"; it[image] = firstImageId }
            ArtistTable.insert { it[id] = secondId; it[name] = "Artist B"; it[about] = "Biography B"; it[image] = secondImageId }
        }

        val merged = service.mergeArtists(
            MergeArtists(name = "Artist A", image = secondImageId.toString(), artistIds = listOf(firstId, secondId))
        )
        assertNotNull(merged)

        assertEquals(secondImageId, merged!!.imageId)
        assertEquals("Biography B", merged.about)
        assertEquals("Biography B", service.byId(merged.id)?.about)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists prefers the artist with the chosen image over artists with the target name`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val firstId = UUID.randomUUID()
            val secondId = UUID.randomUUID()
            val firstImageId = UUID.randomUUID()
            val secondImageId = UUID.randomUUID()
            insertSelectableImage(firstImageId)
            insertSelectableImage(secondImageId)

            transaction(database) {
                ArtistTable.insert { it[id] = firstId; it[name] = "Same Name"; it[about] = "Biography A"; it[image] = firstImageId }
                ArtistTable.insert { it[id] = secondId; it[name] = "Same Name"; it[about] = "Biography B"; it[image] = secondImageId }
            }

            val merged = service.mergeArtists(
                MergeArtists(name = "Same Name", image = secondImageId.toString(), artistIds = listOf(firstId, secondId))
            )
            assertNotNull(merged)

            assertEquals(secondImageId, merged!!.imageId)
            assertEquals("Biography B", merged.about)
            assertEquals("Biography B", service.byId(merged.id)?.about)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists picks the first artist in list order when several use the chosen image`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val firstId = UUID.randomUUID()
            val secondId = UUID.randomUUID()
            val thirdId = UUID.randomUUID()
            val sharedImageId = UUID.randomUUID()
            insertSelectableImage(sharedImageId)

            transaction(database) {
                ArtistTable.insert { it[id] = thirdId; it[name] = "Artist C"; it[about] = "Biography C"; it[image] = sharedImageId }
                ArtistTable.insert { it[id] = secondId; it[name] = "Artist B"; it[about] = "Biography B"; it[image] = sharedImageId }
                ArtistTable.insert { it[id] = firstId; it[name] = "Artist A"; it[about] = "Biography A" }
            }

            val merged = service.mergeArtists(
                MergeArtists(
                    name = "Artist A",
                    image = sharedImageId.toString(),
                    artistIds = listOf(firstId, secondId, thirdId)
                )
            )
            assertNotNull(merged)

            assertEquals("Biography B", merged!!.about)
            assertEquals("Biography B", service.byId(merged.id)?.about)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists keeps the biography of the artist with the target name when the image belongs to none`(
        dialect: DbDialect
    ) = runBlocking {
        setup(dialect)
        val firstId = UUID.randomUUID()
        val secondId = UUID.randomUUID()
        val firstImageId = UUID.randomUUID()
        val unrelatedImageId = UUID.randomUUID()
        insertSelectableImage(firstImageId)
        insertSelectableImage(unrelatedImageId)

        transaction(database) {
            ArtistTable.insert { it[id] = firstId; it[name] = "Artist A"; it[about] = "Biography A"; it[image] = firstImageId }
            ArtistTable.insert { it[id] = secondId; it[name] = "Artist B"; it[about] = "Biography B" }
        }

        val merged = service.mergeArtists(
            MergeArtists(name = "Artist B", image = unrelatedImageId.toString(), artistIds = listOf(firstId, secondId))
        )
        assertNotNull(merged)

        assertEquals(unrelatedImageId, merged!!.imageId)
        assertEquals("Biography B", merged.about)
        assertEquals("Biography B", service.byId(merged.id)?.about)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists keeps the biography of the artist with the target name without an image`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val firstId = UUID.randomUUID()
            val secondId = UUID.randomUUID()

            transaction(database) {
                ArtistTable.insert { it[id] = firstId; it[name] = "Artist A"; it[about] = "Biography A" }
                ArtistTable.insert { it[id] = secondId; it[name] = "Artist B"; it[about] = "Biography B" }
            }

            val merged = service.mergeArtists(MergeArtists(name = "Artist B", artistIds = listOf(firstId, secondId)))
            assertNotNull(merged)

            assertEquals("Biography B", merged!!.about)
            assertEquals("Biography B", service.byId(merged.id)?.about)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists keeps the biography of the first artist in the list when neither image nor name match`(
        dialect: DbDialect
    ) = runBlocking {
        setup(dialect)
        val firstId = UUID.randomUUID()
        val secondId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = firstId; it[name] = "Artist A"; it[about] = "Biography A" }
            ArtistTable.insert { it[id] = secondId; it[name] = "Artist B"; it[about] = "Biography B" }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(firstId, secondId)))
        assertNotNull(merged)

        assertEquals("Biography A", merged!!.about)
        assertEquals("Biography A", service.byId(merged.id)?.about)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists falls back to another artist's biography when the main artist has none`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val mainId = UUID.randomUUID()
            val otherId = UUID.randomUUID()

            transaction(database) {
                ArtistTable.insert { it[id] = mainId; it[name] = "Main"; it[about] = "   " }
                ArtistTable.insert { it[id] = otherId; it[name] = "Other"; it[about] = "Biography Other" }
            }

            val merged = service.mergeArtists(MergeArtists(name = "Main", artistIds = listOf(mainId, otherId)))
            assertNotNull(merged)

            assertEquals("Biography Other", merged!!.about)
            assertEquals("Biography Other", service.byId(merged.id)?.about)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists falls back to the first other biography in list order when the main artist has none`(
        dialect: DbDialect
    ) = runBlocking {
        setup(dialect)
        val earlierOtherId = UUID.fromString("ffffffff-0000-0000-0000-000000000002")
        val blankOtherId = UUID.fromString("88888888-0000-0000-0000-000000000002")
        val mainId = UUID.fromString("77777777-0000-0000-0000-000000000002")
        val laterOtherId = UUID.fromString("00000000-0000-0000-0000-000000000002")

        transaction(database) {
            ArtistTable.insert { it[id] = laterOtherId; it[name] = "Later"; it[about] = "Biography Later" }
            ArtistTable.insert { it[id] = mainId; it[name] = "Main" }
            ArtistTable.insert { it[id] = blankOtherId; it[name] = "Blank" }
            ArtistTable.insert { it[id] = earlierOtherId; it[name] = "Earlier"; it[about] = "Biography Earlier" }
        }

        val merged = service.mergeArtists(
            MergeArtists(name = "Main", artistIds = listOf(blankOtherId, earlierOtherId, mainId, laterOtherId))
        )
        assertNotNull(merged)

        assertEquals("Biography Earlier", merged!!.about)
        assertEquals("Biography Earlier", service.byId(merged.id)?.about)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists leaves the biography empty when no merged artist has one`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val firstId = UUID.randomUUID()
        val secondId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = firstId; it[name] = "Artist A" }
            ArtistTable.insert { it[id] = secondId; it[name] = "Artist B"; it[about] = "" }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Artist A", artistIds = listOf(firstId, secondId)))
        assertNotNull(merged)

        assertEquals("", merged!!.about)
        assertEquals("", service.byId(merged.id)?.about)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists takes the main artist from the order of artistIds and not from the database order`(
        dialect: DbDialect
    ) = runBlocking {
        setup(dialect)
        val lowId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val middleId = UUID.fromString("77777777-0000-0000-0000-000000000001")
        val highId = UUID.fromString("ffffffff-0000-0000-0000-000000000001")

        transaction(database) {
            ArtistTable.insert { it[id] = lowId; it[name] = "Low"; it[about] = "Biography Low" }
            ArtistTable.insert { it[id] = highId; it[name] = "High"; it[about] = "Biography High" }
            ArtistTable.insert { it[id] = middleId; it[name] = "Middle"; it[about] = "Biography Middle" }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(middleId, highId, lowId)))
        assertNotNull(merged)

        assertEquals("Biography Middle", merged!!.about)
        assertEquals("Biography Middle", service.byId(merged.id)?.about)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists takes the first artist with the target name in the order of artistIds`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val lowId = UUID.fromString("00000000-0000-0000-0000-000000000003")
            val highId = UUID.fromString("ffffffff-0000-0000-0000-000000000003")
            val otherId = UUID.fromString("77777777-0000-0000-0000-000000000003")

            transaction(database) {
                ArtistTable.insert { it[id] = lowId; it[name] = "Same Name"; it[about] = "Biography Low" }
                ArtistTable.insert { it[id] = highId; it[name] = "Same Name"; it[about] = "Biography High" }
                ArtistTable.insert { it[id] = otherId; it[name] = "Other"; it[about] = "Biography Other" }
            }

            val merged = service.mergeArtists(
                MergeArtists(name = "Same Name", artistIds = listOf(otherId, highId, lowId))
            )
            assertNotNull(merged)

            assertEquals("Biography High", merged!!.about)
            assertEquals("Biography High", service.byId(merged.id)?.about)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists keeps the biography order with duplicated and unknown artist ids`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val lowId = UUID.fromString("00000000-0000-0000-0000-000000000004")
            val highId = UUID.fromString("ffffffff-0000-0000-0000-000000000004")
            val unknownId = UUID.fromString("11111111-0000-0000-0000-000000000004")

            transaction(database) {
                ArtistTable.insert { it[id] = lowId; it[name] = "Low"; it[about] = "Biography Low" }
                ArtistTable.insert { it[id] = highId; it[name] = "High"; it[about] = "Biography High" }
            }

            val merged = service.mergeArtists(
                MergeArtists(name = "Merged", artistIds = listOf(unknownId, highId, highId, lowId, highId))
            )
            assertNotNull(merged)

            assertEquals("Biography High", merged!!.about)
            assertEquals("Biography High", service.byId(merged.id)?.about)
            assertEquals(null, service.byId(lowId))
            assertEquals(null, service.byId(highId))
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists keeps a merged member in its group as the new artist`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val groupId = UUID.randomUUID()
        val memberId = UUID.randomUUID()
        val duplicateId = UUID.randomUUID()
        val bystanderId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = groupId; it[name] = "Group"; it[isGroup] = true }
            ArtistTable.insert { it[id] = memberId; it[name] = "Member" }
            ArtistTable.insert { it[id] = duplicateId; it[name] = "Member Duplicate" }
            ArtistTable.insert { it[id] = bystanderId; it[name] = "Bystander" }

            ArtistMemberTable.insert { it[artistId] = memberId; it[this.groupId] = groupId }
            ArtistMemberTable.insert { it[artistId] = duplicateId; it[this.groupId] = groupId }
            ArtistMemberTable.insert { it[artistId] = bystanderId; it[this.groupId] = groupId }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Member", artistIds = listOf(memberId, duplicateId)))
        assertNotNull(merged)

        assertFalse(merged!!.isGroup)
        val group = service.byId(groupId)
        assertEquals(true, group?.isGroup)
        assertEquals(2, group?.artists?.size)
        assertEquals(setOf(merged.id, bystanderId), group?.artists?.map { it.id }?.toSet())

        val rows = memberships()
        assertEquals(2, rows.size)
        assertEquals(setOf(merged.id to groupId, bystanderId to groupId), rows.toSet())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists repoints recent releases to the merged artist`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId1 = UUID.randomUUID()
        val artistId2 = UUID.randomUUID()
        val releaseGroupId = UUID.randomUUID()
        val providerReleaseId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = artistId1; it[name] = "Artist A" }
            ArtistTable.insert { it[id] = artistId2; it[name] = "Artist B" }
            MBReleaseGroupTable.insert { it[id] = releaseGroupId; it[title] = "RG" }
            RecentReleaseTable.insert {
                it[releaseId] = releaseGroupId
                it[artistId] = artistId1
                it[artistName] = "Artist A"
                it[title] = "New Release"
            }
            ProviderReleaseTable.insert {
                it[id] = providerReleaseId
                it[provider] = "apple"
                it[externalId] = providerReleaseId.toString()
                it[artistId] = artistId2
                it[artistName] = "Artist B"
                it[title] = "Apple Release"
            }
            listOf(artistId1, artistId2).forEach { linked ->
                ReleaseArtistTable.insert {
                    it[ReleaseArtistTable.releaseGroupId] = EntityID(releaseGroupId, MBReleaseGroupTable)
                    it[artistId] = linked
                }
                ReleaseArtistTable.insert {
                    it[ReleaseArtistTable.providerReleaseId] = providerReleaseId
                    it[artistId] = linked
                }
            }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(artistId1, artistId2)))
        assertNotNull(merged)

        val release = transaction(database) { RecentReleaseTable.selectAll().single() }

        assertEquals(merged!!.id, release[RecentReleaseTable.artistId].value)
        assertEquals("Merged", release[RecentReleaseTable.artistName])

        val providerRelease = transaction(database) { ProviderReleaseTable.selectAll().single() }

        assertEquals(providerReleaseId, providerRelease[ProviderReleaseTable.id].value)
        assertEquals(merged.id, providerRelease[ProviderReleaseTable.artistId].value)
        assertEquals("Merged", providerRelease[ProviderReleaseTable.artistName])

        val links = transaction(database) {
            ReleaseArtistTable.selectAll().map {
                Triple(
                    it[ReleaseArtistTable.releaseGroupId]?.value,
                    it[ReleaseArtistTable.providerReleaseId]?.value,
                    it[ReleaseArtistTable.artistId].value
                )
            }
        }

        assertEquals(
            setOf(
                Triple(releaseGroupId, null, merged.id),
                Triple(null, providerReleaseId, merged.id)
            ),
            links.toSet()
        )
        assertEquals(2, links.size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists repoints hidden releases and source rules to the merged artist`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val artistId1 = UUID.randomUUID()
            val artistId2 = UUID.randomUUID()
            val hiddenReleaseId = UUID.randomUUID()

            transaction(database) {
                ArtistTable.insert { it[id] = artistId1; it[name] = "Artist A" }
                ArtistTable.insert { it[id] = artistId2; it[name] = "Artist B" }
                MBReleaseGroupTable.insert { it[id] = hiddenReleaseId; it[title] = "Hidden RG" }
                HiddenReleaseTable.insert {
                    it[HiddenReleaseTable.releaseGroupId] = hiddenReleaseId
                    it[HiddenReleaseTable.artistId] = artistId1
                }
                ArtistSourceRuleTable.insert {
                    it[artistId] = artistId1
                    it[provider] = "apple"
                    it[kind] = ArtistSourceRuleKind.LABEL
                    it[value] = "Shared Label"
                    it[rule] = ArtistSourceRulePolarity.TRUST
                    it[createdAt] = 1_000L
                }
                ArtistSourceRuleTable.insert {
                    it[artistId] = artistId2
                    it[provider] = "apple"
                    it[kind] = ArtistSourceRuleKind.LABEL
                    it[value] = "Shared Label"
                    it[rule] = ArtistSourceRulePolarity.BLOCK
                    it[createdAt] = 2_000L
                }
                ArtistSourceRuleTable.insert {
                    it[artistId] = artistId2
                    it[provider] = "apple"
                    it[kind] = ArtistSourceRuleKind.COPYRIGHT_HOLDER
                    it[value] = "Other Holder"
                    it[rule] = ArtistSourceRulePolarity.BLOCK
                    it[createdAt] = 3_000L
                }
            }

            val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(artistId1, artistId2)))
            assertNotNull(merged)

            val mergedId = merged!!.id

            val hidden = transaction(database) { HiddenReleaseTable.selectAll().toList() }
            assertEquals(1, hidden.size)
            assertEquals(mergedId, hidden.single()[HiddenReleaseTable.artistId].value)
            assertEquals(hiddenReleaseId, hidden.single()[HiddenReleaseTable.releaseGroupId]?.value)
            assertNull(hidden.single()[HiddenReleaseTable.providerReleaseId])

            val mergedRules = transaction(database) {
                ArtistSourceRuleTable
                    .selectAll()
                    .where { ArtistSourceRuleTable.artistId eq mergedId }
                    .map {
                        Triple(
                            it[ArtistSourceRuleTable.kind],
                            it[ArtistSourceRuleTable.value],
                            it[ArtistSourceRuleTable.rule]
                        )
                    }
            }

            assertEquals(
                setOf(
                    Triple(ArtistSourceRuleKind.LABEL, "Shared Label", ArtistSourceRulePolarity.TRUST),
                    Triple(ArtistSourceRuleKind.COPYRIGHT_HOLDER, "Other Holder", ArtistSourceRulePolarity.BLOCK)
                ),
                mergedRules.toSet()
            )
            assertEquals(2, mergedRules.size)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `setMusicBrainzId should update mbId`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val id = UUID.randomUUID()
        transaction(database) {
            ArtistTable.insert {
                it[ArtistTable.id] = id
                it[name] = "Artist"
            }
        }

        val mbId = UUID.randomUUID()
        transaction(database) {
            MBArtistTable.insert {
                it[this.id] = mbId
                it[name] = "Artist"
                it[sortName] = "Artist"
            }
        }
        service.setMusicBrainzId(id, mbId)

        val updated = service.byId(id)
        assertEquals(mbId, updated?.musicBrainzId)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byId should return isFollowed true if artist is followed by user`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        val userId = UUID.randomUUID()

        transaction(database) {
            UserTable.insert {
                it[id] = userId
                it[username] = "user1"
                it[passwordHash] = "hash"
            }
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Followed Artist"
            }
            FollowedArtistTable.insert {
                it[FollowedArtistTable.artistId] = artistId
                it[FollowedArtistTable.userId] = userId
            }
        }

        val artist = service.byId(artistId, userId)
        assertNotNull(artist)
        assertEquals(true, artist?.isFollowed)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byId should return isFollowed false if artist is not followed by user`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val otherUserId = UUID.randomUUID()

        transaction(database) {
            UserTable.insert {
                it[id] = userId
                it[username] = "user1"
                it[passwordHash] = "hash"
            }
            UserTable.insert {
                it[id] = otherUserId
                it[username] = "user2"
                it[passwordHash] = "hash"
            }
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Unfollowed Artist"
            }
            FollowedArtistTable.insert {
                it[FollowedArtistTable.artistId] = artistId
                it[FollowedArtistTable.userId] = otherUserId
            }
        }

        val artist = service.byId(artistId, userId)
        assertNotNull(artist)
        assertEquals(false, artist?.isFollowed)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `splitArtist should split one artist into multiple`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        val songId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Artist A & Artist B"
            }
            SongTable.insert {
                it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"
                it[id] = songId
                it[title] = "Shared Song"
                it[albumId] = UUID.randomUUID().also { albumId ->
                    AlbumTable.insert { album ->
                        album[id] = albumId
                        album[name] = "Album"
                    }
                }
            }
            SongArtistTable.insert {
                it[SongArtistTable.songId] = songId
                it[SongArtistTable.artistId] = artistId
            }
        }

        val splitArtist = SplitArtist(
            artistId = artistId,
            newArtists = mapOf(
                "Artist A" to null,
                "Artist B" to null
            )
        )

        val result = service.splitArtist(splitArtist)
        assertEquals(2, result.size)

        val newArtistIds = result.map { it.id }
        transaction(database) {
            val linkedArtists = SongArtistTable.selectAll().where { SongArtistTable.songId eq songId }
                .map { it[SongArtistTable.artistId].value }
            assertEquals(2, linkedArtists.size)
            assertTrue(linkedArtists.containsAll(newArtistIds))

            assertNull(ArtistTable.selectAll().where { ArtistTable.id eq artistId }.singleOrNull())
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `getOrBulkCreate should return existing and create new`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val existingId = UUID.randomUUID()
        transaction(database) {
            ArtistTable.insert {
                it[id] = existingId
                it[name] = "Existing"
            }
        }

        val names = listOf("Existing", "New Artist")
        val result = service.getOrBulkCreate(names)

        assertEquals(2, result.size)
        assertTrue(result["Existing"]!!.contains(existingId))
        assertTrue(result.containsKey("New Artist"))

        val newArtistId = result["New Artist"]!!.first()
        assertNotNull(service.byId(newArtistId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `deleteUnreferencedArtists should remove artists with no songs or albums`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        transaction(database) {
            ArtistTable.insert {
                it[id] = UUID.randomUUID()
                it[name] = "Unreferenced"
            }
            val referencedId = UUID.randomUUID()
            ArtistTable.insert {
                it[id] = referencedId
                it[name] = "Referenced"
            }
            val songId = UUID.randomUUID()
            SongTable.insert {
                it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"
                it[id] = songId
                it[title] = "Song"
                it[albumId] = UUID.randomUUID().also { albumId ->
                    AlbumTable.insert { album -> album[id] = albumId; album[name] = "Album" }
                }
            }
            SongArtistTable.insert {
                it[SongArtistTable.songId] = songId
                it[SongArtistTable.artistId] = referencedId
            }
        }

        val deletedCount = service.deleteUnreferencedArtists()
        assertEquals(1, deletedCount)

        val artists = service.allArtists(0, 10).data
        assertEquals(1, artists.size)
        assertEquals("Referenced", artists[0].name)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `deleteUnreferencedArtists should not remove artists that are group members`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val testGroupId = UUID.randomUUID()
        val testMemberId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = testGroupId
                it[name] = "The Group"
                it[isGroup] = true
            }
            ArtistTable.insert {
                it[id] = testMemberId
                it[name] = "The Member"
            }
            ArtistMemberTable.insert {
                it[artistId] = testMemberId
                it[groupId] = testGroupId
            }

            val songId = UUID.randomUUID()
            SongTable.insert {
                it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"
                it[id] = songId
                it[title] = "Song"
                it[albumId] = UUID.randomUUID().also { albumId ->
                    AlbumTable.insert { album -> album[id] = albumId; album[name] = "Album" }
                }
            }
            SongArtistTable.insert {
                it[SongArtistTable.songId] = songId
                it[SongArtistTable.artistId] = testGroupId
            }
        }

        val deletedCount = service.deleteUnreferencedArtists()
        assertEquals(0, deletedCount)

        val artists = service.allArtists(0, 10).data
        assertEquals(2, artists.size)
        assertTrue(artists.any { it.name == "The Group" })
        assertTrue(artists.any { it.name == "The Member" })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byId should return artist with genres`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val id = UUID.randomUUID()
        val genreId = UUID.randomUUID()
        transaction(database) {
            ArtistTable.insert {
                it[ArtistTable.id] = id
                it[name] = "Artist with Genre"
            }
            GenreTable.insert {
                it[GenreTable.id] = genreId
                it[name] = "jazz"
            }
            ArtistGenreTable.insert {
                it[ArtistGenreTable.artistId] = id
                it[ArtistGenreTable.genreId] = genreId
            }
        }

        val artist = service.byId(id)
        assertNotNull(artist)
        assertEquals(1, artist?.genres?.size)
        assertEquals("jazz", artist?.genres?.firstOrNull()?.name)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists should combine genres`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId1 = UUID.randomUUID()
        val artistId2 = UUID.randomUUID()
        val genreId1 = UUID.randomUUID()
        val genreId2 = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = artistId1
                it[name] = "Artist 1"
            }
            ArtistTable.insert {
                it[id] = artistId2
                it[name] = "Artist 2"
            }
            GenreTable.insert {
                it[id] = genreId1
                it[name] = "rock"
            }
            GenreTable.insert {
                it[id] = genreId2
                it[name] = "pop"
            }
            ArtistGenreTable.insert {
                it[artistId] = artistId1
                it[genreId] = genreId1
            }
            ArtistGenreTable.insert {
                it[artistId] = artistId2
                it[genreId] = genreId2
            }
        }

        val mergeArtists = MergeArtists(
            name = "Merged Artist",
            artistIds = listOf(artistId1, artistId2),
            image = null
        )

        val merged = service.mergeArtists(mergeArtists)
        assertNotNull(merged)
        assertEquals(2, merged?.genres?.size)
        val genreNames = merged?.genres?.map { it.name }
        assertTrue(genreNames?.contains("rock") == true)
        assertTrue(genreNames?.contains("pop") == true)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `setMusicBrainzId should fetch metadata if not in cache`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        val mbId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Artist"
            }
        }

        coEvery { musicBrainzService.fetchArtistById(mbId, any()) } returns MusicBrainzArtist(
            id = mbId,
            name = "Fetched Artist",
            sortName = "Fetched Artist"
        )

        service.setMusicBrainzId(artistId, mbId)

        val mbArtist = transaction(database) {
            MBArtistTable.selectAll().where { MBArtistTable.id eq mbId }.singleOrNull()
        }
        assertNotNull(mbArtist)
        assertEquals("Fetched Artist", mbArtist!![MBArtistTable.name])
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `setMusicBrainzId should clear metadata and refresh when mbId changes`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        val oldMbId = UUID.randomUUID()
        val newMbId = UUID.randomUUID()
        val imageId = UUID.randomUUID()

        transaction(database) {
            ImageTable.insert {
                it[id] = imageId
                it[path] = "some/path"
                it[imageHash] = "hash"
                it[origin] = "origin"
            }
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Artist"
                it[about] = "Old Biography"
                it[image] = imageId
                it[lastImageCheck] = 12345L
                it[lastMetadataCheck] = 67890L
            }
            MBArtistTable.insert {
                it[id] = oldMbId
                it[name] = "Old MB Artist"
                it[sortName] = "Old MB Artist"
            }
            ArtistMusicBrainzTable.insert {
                it[this.artistId] = artistId
                it[musicBrainzId] = oldMbId
            }
            MBArtistTable.insert {
                it[id] = newMbId
                it[name] = "New Artist"
                it[sortName] = "New Artist"
            }
        }

        service.setMusicBrainzId(artistId, newMbId)

        val updatedArtist = transaction(database) {
            ArtistTable.selectAll().where { ArtistTable.id eq artistId }.single()
        }

        assertEquals("", updatedArtist[ArtistTable.about])
        assertNull(updatedArtist[ArtistTable.image])
        assertEquals(0L, updatedArtist[ArtistTable.lastImageCheck])
        assertEquals(0L, updatedArtist[ArtistTable.lastMetadataCheck])

        coVerify { metadataFetchingService.refreshArtistMetadata(artistId) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `setMusicBrainzId should not clear metadata but refresh when mbId is set for the first time`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val artistId = UUID.randomUUID()
            val mbId = UUID.randomUUID()
            val imageId = UUID.randomUUID()

            transaction(database) {
                ImageTable.insert {
                    it[id] = imageId
                    it[path] = "some/path"
                    it[imageHash] = "hash"
                    it[origin] = "origin"
                }
                ArtistTable.insert {
                    it[id] = artistId
                    it[name] = "Artist"
                    it[about] = "Existing Biography"
                    it[image] = imageId
                    it[lastImageCheck] = 12345L
                    it[lastMetadataCheck] = 67890L
                }
                MBArtistTable.insert {
                    it[id] = mbId
                    it[name] = "Artist"
                    it[sortName] = "Artist"
                }
            }

            service.setMusicBrainzId(artistId, mbId)

            val updatedArtist = transaction(database) {
                ArtistTable.selectAll().where { ArtistTable.id eq artistId }.single()
            }

            assertEquals("Existing Biography", updatedArtist[ArtistTable.about])
            assertEquals(imageId, updatedArtist[ArtistTable.image]?.value)
            assertEquals(12345L, updatedArtist[ArtistTable.lastImageCheck])
            assertEquals(67890L, updatedArtist[ArtistTable.lastMetadataCheck])

            coVerify { metadataFetchingService.refreshArtistMetadata(artistId) }
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `byMusicBrainzId should return matching artists`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val mbId = UUID.randomUUID()
        val artistId1 = UUID.randomUUID()
        val artistId2 = UUID.randomUUID()

        transaction(database) {
            MBArtistTable.insert {
                it[id] = mbId
                it[name] = "MB Artist"
                it[sortName] = "MB Artist"
            }
            ArtistTable.insert {
                it[id] = artistId1
                it[name] = "Artist 1"
            }
            ArtistTable.insert {
                it[id] = artistId2
                it[name] = "Artist 2"
            }
            ArtistMusicBrainzTable.insert {
                it[artistId] = artistId1
                it[musicBrainzId] = mbId
            }
            ArtistMusicBrainzTable.insert {
                it[artistId] = artistId2
                it[musicBrainzId] = mbId
            }
        }

        val results = service.byMusicBrainzId(mbId)
        assertEquals(2, results.size)
        assertTrue(results.any { it.id == artistId1 })
        assertTrue(results.any { it.id == artistId2 })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `setMusicBrainzId should do nothing when mbId is set to the same value`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        val mbId = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Artist"
                it[about] = "Biography"
            }
            MBArtistTable.insert {
                it[id] = mbId
                it[name] = "MB Artist"
                it[sortName] = "MB Artist"
            }
            ArtistMusicBrainzTable.insert {
                it[this.artistId] = artistId
                it[musicBrainzId] = mbId
            }
        }

        service.setMusicBrainzId(artistId, mbId)

        coVerify(exactly = 0) { metadataFetchingService.refreshArtistMetadata(any()) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `alias management should work`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistId = UUID.randomUUID()
        transaction(database) {
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Main Artist"
            }
        }

        val added = service.addAlias(artistId, "Alias 1")
        assertTrue(added)

        val alreadyAdded = service.addAlias(artistId, "Alias 1")
        assertFalse(alreadyAdded)

        val aliases = service.aliases(artistId)
        assertEquals(1, aliases.size)
        assertEquals("Alias 1", aliases[0].name)
        assertEquals(artistId, aliases[0].artistId)

        val removed = service.removeAlias(artistId, "Alias 1")
        assertTrue(removed)

        val aliasesEmpty = service.aliases(artistId)
        assertEquals(0, aliasesEmpty.size)

        val removedAgain = service.removeAlias(artistId, "Alias 1")
        assertFalse(removedAgain)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mergeArtists keeps the credit position and join phrase of the merged links`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val artistA = UUID.randomUUID()
        val artistB = UUID.randomUUID()
        val other = UUID.randomUUID()
        val albumId = UUID.randomUUID()
        val featuredSong = UUID.randomUUID()
        val duetSong = UUID.randomUUID()

        transaction(database) {
            ArtistTable.insert { it[id] = artistA; it[name] = "Artist A" }
            ArtistTable.insert { it[id] = artistB; it[name] = "Artist B" }
            ArtistTable.insert { it[id] = other; it[name] = "Other" }
            AlbumTable.insert { it[id] = albumId; it[name] = "Album" }
            SongTable.insert { it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"; it[id] = featuredSong; it[title] = "Featured"; it[this.albumId] = albumId }
            SongTable.insert { it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"; it[id] = duetSong; it[title] = "Duet"; it[this.albumId] = albumId }
            SongArtistTable.insert {
                it[songId] = featuredSong; it[artistId] = other; it[position] = 0; it[joinPhrase] = " feat. "
            }
            SongArtistTable.insert {
                it[songId] = featuredSong; it[artistId] = artistA; it[position] = 1; it[joinPhrase] = ""
            }
            SongArtistTable.insert {
                it[songId] = duetSong; it[artistId] = artistA; it[position] = 0; it[joinPhrase] = " & "
            }
            SongArtistTable.insert {
                it[songId] = duetSong; it[artistId] = artistB; it[position] = 1; it[joinPhrase] = " with "
            }
            SongArtistTable.insert {
                it[songId] = duetSong; it[artistId] = other; it[position] = 2; it[joinPhrase] = ""
            }
            AlbumArtistTable.insert {
                it[this.albumId] = albumId; it[artistId] = artistB; it[position] = 0; it[joinPhrase] = " x "
            }
            AlbumArtistTable.insert {
                it[this.albumId] = albumId; it[artistId] = other; it[position] = 1; it[joinPhrase] = ""
            }
        }

        val merged = service.mergeArtists(MergeArtists(name = "Merged", artistIds = listOf(artistA, artistB)))!!

        transaction(database) {
            fun songLink(songId: UUID) = SongArtistTable.selectAll()
                .where { SongArtistTable.songId eq songId }
                .andWhere { SongArtistTable.artistId eq merged.id }
                .single()

            assertEquals(1, songLink(featuredSong)[SongArtistTable.position])
            assertEquals("", songLink(featuredSong)[SongArtistTable.joinPhrase])
            assertEquals(0, songLink(duetSong)[SongArtistTable.position])
            assertEquals(" with ", songLink(duetSong)[SongArtistTable.joinPhrase])

            val albumLink = AlbumArtistTable.selectAll()
                .where { AlbumArtistTable.albumId eq albumId }
                .andWhere { AlbumArtistTable.artistId eq merged.id }
                .single()
            assertEquals(0, albumLink[AlbumArtistTable.position])
            assertEquals(" x ", albumLink[AlbumArtistTable.joinPhrase])
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `splitArtist gives the split artists the credit position and hands the join phrase to the last one`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val combined = UUID.randomUUID()
            val other = UUID.randomUUID()
            val albumId = UUID.randomUUID()
            val songId = UUID.randomUUID()

            transaction(database) {
                ArtistTable.insert { it[id] = combined; it[name] = "Artist A & Artist B" }
                ArtistTable.insert { it[id] = other; it[name] = "Other" }
                AlbumTable.insert { it[id] = albumId; it[name] = "Album" }
                SongTable.insert { it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"; it[id] = songId; it[title] = "Song"; it[this.albumId] = albumId }
                SongArtistTable.insert {
                    it[this.songId] = songId; it[artistId] = other; it[position] = 0; it[joinPhrase] = " feat. "
                }
                SongArtistTable.insert {
                    it[this.songId] = songId; it[artistId] = combined; it[position] = 1; it[joinPhrase] = " remix"
                }
                AlbumArtistTable.insert {
                    it[this.albumId] = albumId; it[artistId] = combined; it[position] = 0; it[joinPhrase] = " x "
                }
            }

            val result = service.splitArtist(
                SplitArtist(
                    artistId = combined,
                    newArtists = mapOf("Artist A" to null, "Artist B" to null)
                )
            )
            val splitIds = result.map { it.id }.sortedBy { it.toString() }
            assertEquals(2, splitIds.size)

            transaction(database) {
                val songLinks = SongArtistTable.selectAll()
                    .where { SongArtistTable.songId eq songId }
                    .andWhere { SongArtistTable.artistId inList splitIds }
                    .associate { it[SongArtistTable.artistId].value to (it[SongArtistTable.position] to it[SongArtistTable.joinPhrase]) }
                assertEquals(mapOf(splitIds[0] to (1 to null), splitIds[1] to (1 to " remix")), songLinks)

                val albumLinks = AlbumArtistTable.selectAll()
                    .where { AlbumArtistTable.albumId eq albumId }
                    .associate { it[AlbumArtistTable.artistId].value to (it[AlbumArtistTable.position] to it[AlbumArtistTable.joinPhrase]) }
                assertEquals(mapOf(splitIds[0] to (0 to null), splitIds[1] to (0 to " x ")), albumLinks)

                val otherLink = SongArtistTable.selectAll()
                    .where { SongArtistTable.songId eq songId }
                    .andWhere { SongArtistTable.artistId eq other }
                    .single()
                assertEquals(0, otherLink[SongArtistTable.position])
                assertEquals(" feat. ", otherLink[SongArtistTable.joinPhrase])
            }
        }
}
