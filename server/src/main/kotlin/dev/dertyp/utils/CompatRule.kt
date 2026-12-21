package dev.dertyp.utils

import dev.dertyp.core.ClientFeature
import dev.dertyp.core.ClientInfo
import dev.dertyp.core.fullName
import dev.dertyp.core.fullTitle
import dev.dertyp.data.Album
import dev.dertyp.data.Song
import dev.dertyp.data.TaskKeys
import dev.dertyp.data.TaskStatus
import dev.dertyp.data.TopSongEntry
import dev.dertyp.data.User
import dev.dertyp.data.UserSong
import dev.dertyp.services.models.RecentRelease
import dev.dertyp.ui.UiComponent
import dev.dertyp.ui.UiContext
import dev.dertyp.ui.UiInvokePayload
import dev.dertyp.ui.UiInvokeResult
import dev.dertyp.services.BackupResult
import dev.dertyp.services.LegacyLyricsCache
import dev.dertyp.services.ScheduledTaskLogService
import dev.dertyp.services.schedule.DatabaseBackupWorker
import dev.dertyp.services.schedule.WorkerTasks
import io.ktor.server.application.ApplicationCall
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.util.UUID
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

data class CompatScope(
    val client: ClientInfo,
    val user: User? = null,
    val contributionId: String? = null,
    val context: UiContext = UiContext(),
    val call: ApplicationCall? = null,
)

interface CompatRule {
    val feature: ClientFeature
    fun isActive(client: ClientInfo): Boolean = !client.supports(feature)
    fun shapeAlbum(album: Album): Album = album
    fun shapeSong(song: Song): Song = song
    fun shapeUserSong(song: UserSong): UserSong = song
    suspend fun shapeUiComponent(component: UiComponent, scope: CompatScope): UiComponent = component
    suspend fun interceptUiInvoke(
        scope: CompatScope,
        contributionId: String,
        actionId: String,
        payload: UiInvokePayload,
    ): UiInvokeResult? = null
    suspend fun interceptCreateBackup(scope: CompatScope, start: suspend () -> Unit): BackupResult? = null
    fun shapeAlbums(albums: List<Album>): List<Album> = albums
    fun shapeRecentReleases(releases: List<RecentRelease>): List<RecentRelease> = releases
    fun shapeTopSongs(entries: List<TopSongEntry>): List<TopSongEntry> = entries
    suspend fun prefetch(songIds: Set<UUID>) {}
}

object TitleTagsCompat : CompatRule {
    override val feature = ClientFeature.TITLE_TAGS

    override fun shapeSong(song: Song): Song = song.copy(title = song.fullTitle, tags = emptyList())

    override fun shapeUserSong(song: UserSong): UserSong = song.copy(title = song.fullTitle, tags = emptyList())
}

object AlbumTitleTagsCompat : CompatRule {
    override val feature = ClientFeature.ALBUM_TITLE_TAGS

    override fun shapeAlbum(album: Album): Album = album.copy(name = album.fullName, tags = emptyList())

    override fun shapeSong(song: Song): Song = song.copy(album = song.album?.let(::shapeAlbum))

    override fun shapeUserSong(song: UserSong): UserSong = song.copy(album = song.album?.let(::shapeAlbum))
}

object ReleaseVersionsCompat : CompatRule {
    override val feature = ClientFeature.RELEASE_VERSIONS

    override fun shapeRecentReleases(releases: List<RecentRelease>): List<RecentRelease> =
        releases.flatMap { release ->
            listOf(release.copy(versions = emptyList())) + release.versions.map {
                it.copy(
                    versions = emptyList()
                )
            }
        }
}

object AlbumVersionsCompat : CompatRule {
    override val feature = ClientFeature.ALBUM_VERSIONS

    override fun shapeAlbum(album: Album): Album = album.copy(versions = emptyList())

    override fun shapeAlbums(albums: List<Album>): List<Album> =
        albums.flatMap { album -> listOf(album.copy(versions = emptyList())) + album.versions.map { it.copy(versions = emptyList()) } }
}

object ListenSongGroupsCompat : CompatRule {
    override val feature = ClientFeature.LISTEN_SONG_GROUPS

    override fun shapeTopSongs(entries: List<TopSongEntry>): List<TopSongEntry> =
        entries.flatMap { entry -> entry.versions.ifEmpty { listOf(entry) }.map { it.copy(versions = emptyList()) } }
}

object LegacyLyricsCompat : CompatRule, KoinComponent {
    override val feature = ClientFeature.LYRICS_SERVICE

    override fun shapeSong(song: Song): Song = song.copy(lyricsInfo = null)

    override fun shapeUserSong(song: UserSong): UserSong = song.copy(lyricsInfo = null)

    override suspend fun prefetch(songIds: Set<UUID>) {
        if (songIds.isNotEmpty()) get<LegacyLyricsCache>().prefetch(songIds)
    }
}

object BackupAsTaskCompat : CompatRule, KoinComponent {
    override val feature = ClientFeature.BACKUP_AS_TASK

    private val startTimeout = 1.minutes
    private val finishTimeout = 12.hours

    override suspend fun interceptCreateBackup(scope: CompatScope, start: suspend () -> Unit): BackupResult {
        val logService = get<ScheduledTaskLogService>()
        val taskName = WorkerTasks.byKey.getValue(TaskKeys.DATABASE_BACKUP).name
        val runId = logService.startRun(taskName, startTimeout, start)
            ?: throw IllegalStateException("The backup did not start within $startTimeout")
        val run = logService.awaitFinished(runId, finishTimeout)
            ?: throw IllegalStateException("The backup did not finish within $finishTimeout")
        if (run.status == TaskStatus.FAILURE) throw IllegalStateException(run.message ?: "The backup failed")
        val details = run.details.orEmpty()
        return BackupResult(
            fileName = details.getValue(DatabaseBackupWorker.FILE_NAME),
            size = details.getValue(DatabaseBackupWorker.SIZE).toLong(),
            imageCount = details.getValue(DatabaseBackupWorker.IMAGE_COUNT).toInt(),
        )
    }
}

object CompatRules {
    val all: List<CompatRule> = listOf(
        TitleTagsCompat,
        ReleaseVersionsCompat,
        AlbumTitleTagsCompat,
        AlbumVersionsCompat,
        LegacyLyricsCompat,
        BackupAsTaskCompat,
        ListenSongGroupsCompat,
        UiSchemaCompat(),
    )
}
