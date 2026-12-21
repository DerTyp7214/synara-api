package dev.dertyp.core

import dev.dertyp.data.ApiVersion
import dev.dertyp.ui.ClientTimeZone
import dev.dertyp.ui.UiSchemaVersion
import io.ktor.http.HttpHeaders
import io.ktor.http.parseHeaderValue
import io.ktor.server.application.ApplicationCall
import java.time.ZoneId

@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
annotation class FeatureDoc(
    val introduces: String,
    val fallback: String
)

enum class ClientFeature(val minApiVersion: Int, val maxApiVersion: Int? = null) {
    @FeatureDoc(
        introduces = "Streaming WAV and AIFF source files as they are.",
        fallback = "The server transcodes the file to FLAC before streaming it.",
    )
    LOSSLESS_WAV_AIFF(2),

    @FeatureDoc(
        introduces = "The Dolby Atmos variant of a song (E-AC-3 JOC in MP4) and the `streamSongAtmos` endpoint.",
        fallback = "The Atmos stream resolves to nothing — there is no Atmos playback. Songs still carry `atmos`.",
    )
    DOLBY_ATMOS(3),

    @FeatureDoc(
        introduces = "File properties nested in `audio` and `atmos` as @AudioInfo — `codec`, `sampleRate`, `bitsPerSample`, `bitRate`, `fileSize`, `channels`.",
        fallback = "There is no fallback. The flat top-level fields are gone, so clients below this version get no file properties.",
    )
    AUDIO_INFO(4),

    @FeatureDoc(
        introduces = "Component trees from the server, rendered natively by the client.",
        fallback = "Nothing to render. The companion `X-Ui-Schema-Version` header controls the detail.",
    )
    SERVER_DRIVEN_UI(5),

    @FeatureDoc(
        introduces = "`tags`: version markers such as *Radio Edit*, *feat. Drake* or *Live at Wembley*, split off the title into @TitleTag entries, so `title` is clean.",
        fallback = "`title` is put back together into the full original title and `tags` is emptied.",
    )
    TITLE_TAGS(6),

    @FeatureDoc(
        introduces = "`versions` on @RecentRelease: the editions of one release (explicit, deluxe, remastered, or the same release from another catalog) are folded under a single feed entry.",
        fallback = "Every edition is its own feed entry, following the entry it was folded into, and `versions` is empty.",
    )
    RELEASE_VERSIONS(7),

    @FeatureDoc(
        introduces = "Renamed fields under their new names: `musicBrainzId` on @Album, @Artist and @ArtistCredit, `isPlaying` on @PlaybackReport, `directMember` on @CollectionSongMatch and @RadioChannelSongMatch, `isShuffled` on @PlaybackState, @QueueInfo, @QueueMeta and @RemotePlaybackStatus, and `userAdded` on @QueueItem. The queue entry with full song metadata has the type `WithSong`.",
        fallback = "There is no fallback. The old names are no longer served, so clients below this version cannot read or send these fields.",
    )
    FIELD_RENAMES(8),

    @FeatureDoc(
        introduces = "`tags` on @Album: edition markers such as *Deluxe Edition*, *10th Anniversary* or *2011 Remaster*, split off the album name into @TitleTag entries, so `name` is clean.",
        fallback = "`name` is put back together into the full original name and `tags` is emptied.",
    )
    ALBUM_TITLE_TAGS(9),

    @FeatureDoc(
        introduces = "`versions` on @Album: the editions of one album (deluxe, anniversary, remastered, explicit or clean) are folded under a single entry in the album lists.",
        fallback = "Every edition is its own entry, following the entry it was folded into, and `versions` is empty.",
    )
    ALBUM_VERSIONS(9),

    @FeatureDoc(
        introduces = "The @IEntityChangeService service, which answers what changed in the library since a time the client names.",
        fallback = "There is none, a client reads everything again.",
    )
    ENTITY_CHANGES(10),

    @FeatureDoc(
        introduces = "`lyricsInfo` on @Song and @UserSong. The `lyrics` field is gone, lyrics are read through @ILyricsCandidateService.",
        fallback = "Songs carry `lyrics` with the stored plain or line-synced text and no `lyricsInfo`.",
    )
    LYRICS_SERVICE(11),

    @FeatureDoc(
        introduces = "`createBackup` on @IBackupService starts the backup as a background task and returns null once it has started. Progress and outcome appear in the scheduled task logs.",
        fallback = "The call waits for that backup run to finish and returns its @BackupResult, or fails if the run fails. Cancelling the call leaves the backup running.",
    )
    BACKUP_AS_TASK(12),

    @FeatureDoc(
        introduces = "Streaming ALAC (Apple Lossless in an m4a file) source files as they are.",
        fallback = "The server transcodes the file to FLAC before streaming it.",
    )
    LOSSLESS_ALAC(13),

    @FeatureDoc(
        introduces = "`versions` on @TopSongEntry: library songs sharing an ISRC are ranked as one entry with summed counts, each song listed with its own counts.",
        fallback = "Every song is its own entry with its own counts, in the place of the entry it was folded into, and `versions` is empty.",
    )
    LISTEN_SONG_GROUPS(14),
}

data class ClientInfo(
    val apiVersion: Int,
    val uiSchemaVersion: Int = UiSchemaVersion.NONE,
    val locale: String = DEFAULT_LOCALE,
    val timeZone: ZoneId? = null,
) {
    fun supports(feature: ClientFeature): Boolean =
        apiVersion >= feature.minApiVersion && (feature.maxApiVersion == null || apiVersion <= feature.maxApiVersion)

    fun supportsUiSchema(version: Int): Boolean = uiSchemaVersion >= version

    companion object {
        const val DEFAULT_LOCALE = "en"

        val LEGACY = ClientInfo(ApiVersion.LEGACY)

        fun fromHeader(value: String?): ClientInfo = fromHeaders(value, null, null)

        fun fromHeaders(
            apiVersion: String?,
            uiSchemaVersion: String?,
            acceptLanguage: String?,
            timeZone: String? = null
        ): ClientInfo = ClientInfo(
            apiVersion = apiVersion?.trim()?.toIntOrNull()?.takeIf { it >= ApiVersion.LEGACY } ?: ApiVersion.LEGACY,
            uiSchemaVersion = uiSchemaVersion?.trim()?.toIntOrNull()?.takeIf { it >= UiSchemaVersion.NONE }
                ?: UiSchemaVersion.NONE,
            locale = parseLocale(acceptLanguage),
            timeZone = timeZone?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { ZoneId.of(it) }.getOrNull() },
        )

        fun parseLocale(acceptLanguage: String?): String {
            if (acceptLanguage.isNullOrBlank()) return DEFAULT_LOCALE
            return parseHeaderValue(acceptLanguage)
                .filter { it.value.isNotBlank() && it.value != "*" && it.quality > 0.0 }
                .maxByOrNull { it.quality }
                ?.value
                ?.trim()
                ?.lowercase()
                ?: DEFAULT_LOCALE
        }

        fun from(call: ApplicationCall): ClientInfo = fromHeaders(
            call.request.headers[ApiVersion.HEADER],
            call.request.headers[UiSchemaVersion.HEADER],
            call.request.headers[HttpHeaders.AcceptLanguage],
            call.request.headers[ClientTimeZone.HEADER],
        )
    }
}

val ApplicationCall.clientInfo: ClientInfo get() = ClientInfo.from(this)
