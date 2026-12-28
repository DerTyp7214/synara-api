package dev.dertyp.services.import

import dev.dertyp.ApiClient
import dev.dertyp.PlatformUUID
import dev.dertyp.core.*
import dev.dertyp.data.*
import dev.dertyp.db.*
import dev.dertyp.core.db.dbQuery
import dev.dertyp.credentials.ResolvedCredential
import dev.dertyp.plugins.*
import dev.dertyp.services.*
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.IMusicBrainzService
import dev.dertyp.services.metadata.MetadataService
import dev.dertyp.services.release.AlbumEditions
import dev.dertyp.utils.Barcodes
import dev.dertyp.utils.parsers.ParserFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.koin.core.component.get
import org.koin.core.component.inject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.path.absolutePathString
import kotlin.io.path.exists
import kotlin.io.path.nameWithoutExtension

/**
 * What a downloaded file is tagged with. For a licensed copy of a blocked track, [downloadUrl] and
 * [fileTidalId] are the copy's, everything else (URL, ids, album, position) is the original track's,
 * so the library files the copy exactly where the original would have gone.
 */
private data class TrackMetadata(
    /** The URL the song is filed under: the original track's. */
    val url: String,
    /** The URL handed to the download tool: the licensed copy's for a substituted track. */
    val downloadUrl: String,
    /** The Tidal id the song is filed under: the original track's. */
    val tidalId: String,
    /** The Tidal id of the downloaded track (file names carry it). */
    val fileTidalId: String,
    /** The Tidal album the downloaded track comes from (the download folder carries it). */
    val fileTidalAlbumId: String?,
    val title: String,
    val artist: String,
    val album: String?,
    val date: String?,
    val mbId: String?,
    val mbReleaseId: String?,
    val coverUrl: String?,
    val originalTitle: String,
    val originalArtists: List<String>,
    val animatedCoverUrl: String? = null,
    val tidalAlbumId: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val trackTotal: Int? = null,
    val albumArtist: String? = null,
    val barcode: String? = null,
    val replaceCover: Boolean = false,
    val isrc: String? = null,
) {
    val substituted: Boolean get() = fileTidalId != tidalId
}

private val CANT_STREAM = Regex("Can't stream")

@OptIn(ExperimentalAtomicApi::class)
abstract class TidalBaseImporter(
    indexer: IPluginIndexer,
    storageService: IServerStorageService
) : BaseImporter(indexer, storageService) {
    override val metadataType = IMetadataService.MetadataType.tidal

    private val songService by inject<SongService>()
    private val albumService by inject<AlbumService>()
    private val userPlaylistService by inject<UserPlaylistService>()
    private val imageService by inject<ImageService>()
    private val animatedImageService by inject<AnimatedImageService>()
    private val entityEvents by inject<EntityEventPublisher>()
    private val importService by inject<ImportService>()
    private val lrcLibService by inject<ILrcLibService>()
    private val musicBrainzService by inject<IMusicBrainzService>()

    override suspend fun importContent(
        urls: List<String>,
        maxRetries: Int,
        aliveCheck: suspend () -> Boolean,
        userId: PlatformUUID?,
        metadata: IMetadataService.BaseMetadata?,
        onLiveOutput: suspend (String) -> Unit
    ): ProcessExecutionResult = coroutineScope {
        loggingIn.waitForChange(false)

        val metadataService = MetadataService.getMetadataService(IMetadataService.MetadataType.tidal, get())

        val providedTracks = (metadata as? IMetadataService.Album)?.tracks?.toList().orEmpty().associateBy { it.id }
        val providedAlbum = (metadata as? IMetadataService.Album)?.takeIf { providedTracks.isNotEmpty() }
        val providedRelease = providedAlbum?.id
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?.let { musicBrainzService.getRelease(it) }

        if (providedAlbum != null) {
            onLiveOutput("Using provided album metadata: ${providedAlbum.title} (${providedTracks.size} tracks)")
        }

        onLiveOutput("Fetching metadata for ${urls.size} tracks...")

        val tidalTracks = urls.map { url ->
            async {
                val parsed = parseUrl(url) ?: return@async null
                if (parsed.second != Type.SONG) return@async null
                val tidalTrack =
                    metadataService.getTrackById(parsed.first, HttpClientPriority.HIGH) ?: return@async null
                url to tidalTrack
            }
        }.awaitAll().filterNotNull().toMap()

        val region = checkStreamability(tidalTracks.values.toList(), onLiveOutput)
        val downloadUrls = urls.mapNotNull { url ->
            val track = tidalTracks[url] ?: return@mapNotNull url
            when (val outcome = region?.outcome(track.id)) {
                is TidalRegionCheck.Outcome.Substituted -> trackUrl(outcome.substitute.id)
                TidalRegionCheck.Outcome.Missing -> null
                else -> url
            }
        }.distinct()

        if (downloadUrls.isEmpty()) {
            val message = "Import result: no files downloaded${importReasons(region, 0).asSuffix()}"
            onLiveOutput(message)
            return@coroutineScope ProcessExecutionResult(0, message, "")
        }

        val trackMetadataMap = mutableMapOf<String, TrackMetadata>()
        val tracksByAlbum = tidalTracks.values.groupBy { it.albumId ?: it.albumTitle ?: "unknown" }

        onLiveOutput("Grouping ${tidalTracks.size} tracks into ${tracksByAlbum.size} album(s) for MusicBrainz matching...")

        val coverDownloads = mutableMapOf<String, Deferred<ByteArray?>>()
        val animatedCoverDownloads = mutableMapOf<String, Deferred<ByteArray?>>()

        tracksByAlbum.forEach { (albumId, tracks) ->
            val firstTrack = tracks.first()
            val albumTitle = firstTrack.albumTitle
            val albumArtists = firstTrack.artists

            var mbRelease: MusicBrainzRelease? = null
            var providerBarcode = providedAlbum?.barcode
            var originalAlbum: IMetadataService.Album? = null
            val albumHasSubstitutes = tracks.any { region?.outcome(it.id) is TidalRegionCheck.Outcome.Substituted }

            if (providedAlbum != null) {
                mbRelease = providedRelease
            }

            if (providedAlbum == null && albumId != "unknown") {
                try {
                    val tidalAlbum = metadataService.getAlbumsByIds(listOf(albumId)).firstOrNull()
                    originalAlbum = tidalAlbum
                    val barcode = tidalAlbum?.barcode
                    providerBarcode = barcode
                    if (barcode != null && Barcodes.normalize(barcode) != null) {
                        onLiveOutput("Searching MusicBrainz for album by barcode: $barcode")
                        mbRelease = musicBrainzService.searchReleaseByBarcode(barcode, albumArtists)
                        if (mbRelease != null) {
                            onLiveOutput("Matched MusicBrainz Release by barcode: ${mbRelease.title}")
                            val fullRelease = musicBrainzService.getRelease(mbRelease.id)
                            if (fullRelease != null) mbRelease = fullRelease
                            if (!mbRelease.hasTracks()) {
                                onLiveOutput("MusicBrainz Release '${mbRelease.title}' has no tracks, ignoring it")
                                mbRelease = null
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("Failed to fetch Tidal album metadata for barcode matching: $albumId", e)
                }
            }

            if (providedAlbum == null && mbRelease == null && metadata is IMetadataService.Album) {
                val mbid = try {
                    UUID.fromString(metadata.id)
                } catch (_: Exception) {
                    null
                }
                if (mbid != null) {
                    onLiveOutput("Using provided MusicBrainz metadata for album: ${metadata.title}")
                    mbRelease = musicBrainzService.getRelease(mbid)?.takeIf { it.hasTracks() }
                }
            }

            if (providedAlbum == null && mbRelease == null && !albumTitle.isNullOrBlank()) {
                onLiveOutput("Searching MusicBrainz for album: $albumTitle")
                mbRelease = musicBrainzService.searchRelease(albumTitle, albumArtists)
                if (mbRelease != null) {
                    onLiveOutput("Matched MusicBrainz Release: ${mbRelease.title}")
                    val fullRelease = musicBrainzService.getRelease(mbRelease.id)
                    if (fullRelease != null) mbRelease = fullRelease
                    if (!mbRelease.hasTracks()) {
                        onLiveOutput("MusicBrainz Release '${mbRelease.title}' has no tracks, ignoring it")
                        mbRelease = null
                    }
                } else {
                    onLiveOutput("No direct MusicBrainz match found for album: $albumTitle")
                }
            }

            tracks.forEach { tidalTrack ->
                val sourceUrl = tidalTracks.entries.find { it.value.id == tidalTrack.id }?.key ?: return@forEach
                val outcome = region?.outcome(tidalTrack.id)
                if (outcome == TidalRegionCheck.Outcome.Missing) return@forEach
                val substituted = outcome as? TidalRegionCheck.Outcome.Substituted
                val url = substituted?.let { trackUrl(it.substitute.id) } ?: sourceUrl

                onLiveOutput("Resolving metadata for: ${tidalTrack.title}")

                val provided = providedTracks[tidalTrack.id].takeIf { providedAlbum != null }
                val tidalCoverUrl = tidalTrack.images.takeIf { it.isNotEmpty() }?.largest?.url

                var finalTitle = provided?.title ?: tidalTrack.title
                var finalArtist = provided?.artists?.takeIf { it.isNotEmpty() }?.joinToString(indexer.artistDelimiter)
                    ?: tidalTrack.artists.joinToString(indexer.artistDelimiter)
                var finalAlbum = providedAlbum?.title ?: tidalTrack.albumTitle
                var finalDate: String? = providedAlbum?.releaseDate?.toString()
                var finalMbId: String? = null
                var finalMbReleaseId: String? = null
                var finalTrackNumber = provided?.trackNumber ?: substituted?.position?.trackNumber
                var finalDiscNumber = provided?.discNumber ?: substituted?.position?.volumeNumber
                var releaseBarcode = mbRelease?.barcode

                if (metadata is IMetadataService.Track) {
                    val mbid = try {
                        UUID.fromString(metadata.id)
                    } catch (_: Exception) {
                        null
                    }
                    if (mbid != null) {
                        onLiveOutput("Using provided MusicBrainz metadata for track: ${metadata.title}")
                        finalMbId = metadata.id
                        finalTitle = metadata.title
                        finalArtist = metadata.artists.joinToString(indexer.artistDelimiter)
                        finalAlbum = AlbumEditions.fullName(metadata.albumTitle, null, tidalTrack.albumTitle)
                        finalMbReleaseId = metadata.albumId
                    }
                }

                val matchIsrcs = listOfNotNull(tidalTrack.isrc, provided?.isrc)
                val matchTitles = listOfNotNull(tidalTrack.title, provided?.title)

                val mbTrack = mbRelease?.findTrack(matchIsrcs, matchTitles)

                if (mbTrack != null) {
                    onLiveOutput("Found track '${tidalTrack.title}' in matched release '${mbRelease.title}'")
                    finalTitle = mbTrack.title ?: finalTitle
                    finalArtist = mbTrack.recording?.artistCredit?.joinToString(indexer.artistDelimiter) {
                        it.name ?: it.artist?.name ?: ""
                    } ?: finalArtist
                    finalAlbum = AlbumEditions.fullName(mbRelease.title, mbRelease.disambiguation, finalAlbum)
                    finalDate = mbRelease.date ?: finalDate
                    finalMbId = mbTrack.recording?.id?.toString()
                    finalMbReleaseId = mbRelease.id.toString()
                    finalTrackNumber = mbTrack.position ?: finalTrackNumber
                    val mediumIndex = mbRelease.media?.indexOfFirst { medium ->
                        medium.tracks?.any { it.id == mbTrack.id } == true
                    } ?: -1
                    if (mediumIndex >= 0) finalDiscNumber = mediumIndex + 1
                } else if (finalMbId == null && providedAlbum == null) {
                    if (mbRelease != null) {
                        onLiveOutput("Track '${tidalTrack.title}' not found in album '${mbRelease.title}'. Falling back to recording search.")
                    }
                    val mbRecording = musicBrainzService.searchRecording(finalTitle, tidalTrack.artists)
                    if (mbRecording != null) {
                        onLiveOutput("Matched MusicBrainz Recording: ${mbRecording.title}")
                        finalTitle = mbRecording.title ?: finalTitle
                        finalArtist = mbRecording.artistCredit?.joinToString(indexer.artistDelimiter) {
                            it.name ?: it.artist?.name ?: ""
                        } ?: finalArtist

                        val bestRelease = mbRecording.releases?.find {
                            it.title?.cleanTitle()?.equals(albumTitle?.cleanTitle(), true) == true
                        }
                            ?: mbRecording.releases?.firstOrNull()

                        finalAlbum = AlbumEditions.fullName(bestRelease?.title, bestRelease?.disambiguation, finalAlbum)
                        finalDate = bestRelease?.date
                        releaseBarcode = bestRelease?.barcode
                        finalMbId = mbRecording.id.toString()
                        finalMbReleaseId = bestRelease?.id?.toString()
                    } else {
                        onLiveOutput("No MusicBrainz recording match found for: ${tidalTrack.title}")
                    }
                }

                if (finalDate == null && albumHasSubstitutes) finalDate = originalAlbum?.releaseDate?.toString()

                val finalCoverUrl = providedAlbum?.images?.takeIf { it.isNotEmpty() }?.largest?.url
                    ?: finalMbReleaseId?.let { "https://coverartarchive.org/release/$it/front" }
                    ?: tidalCoverUrl

                if (finalCoverUrl != null) {
                    @Suppress("UnusedVariable", "unused")
                    val coverDeferred = coverDownloads.getOrPut(finalCoverUrl) {
                        async {
                            try {
                                if (finalCoverUrl != tidalCoverUrl) {
                                    onLiveOutput("Fetching enriched cover art for: $finalTitle")
                                }
                                ApiClient.queueInstance.safeQueuedGetImage(finalCoverUrl)
                                    ?: tidalCoverUrl?.takeIf { it != finalCoverUrl }
                                        ?.let { ApiClient.queueInstance.safeQueuedGetImage(it) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }

                val animatedImage = tidalTrack.images.filter { it.animated }.maxByOrNull { it.width }
                val animatedCoverUrl = animatedImage?.url
                if (animatedCoverUrl != null) {
                    @Suppress("UnusedVariable", "unused")
                    val animatedCoverDeferred = animatedCoverDownloads.getOrPut(animatedCoverUrl) {
                        async {
                            try {
                                ApiClient.queueInstance.safeQueuedGet<ByteArray>(animatedCoverUrl)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }

                trackMetadataMap[url] = TrackMetadata(
                    url = sourceUrl,
                    downloadUrl = url,
                    tidalId = tidalTrack.id,
                    fileTidalId = substituted?.substitute?.id?.toString() ?: tidalTrack.id,
                    fileTidalAlbumId = if (substituted != null) substituted.substitute.album?.id?.toString() else tidalTrack.albumId,
                    title = finalTitle,
                    artist = finalArtist,
                    album = finalAlbum,
                    date = finalDate,
                    mbId = finalMbId,
                    mbReleaseId = finalMbReleaseId,
                    coverUrl = finalCoverUrl,
                    originalTitle = substituted?.substitute?.title ?: tidalTrack.title,
                    originalArtists = substituted?.substitute?.artistNames?.takeIf { it.isNotEmpty() }
                        ?: tidalTrack.artists,
                    animatedCoverUrl = animatedCoverUrl,
                    tidalAlbumId = tidalTrack.albumId,
                    trackNumber = finalTrackNumber,
                    discNumber = finalDiscNumber,
                    trackTotal = (providedAlbum?.trackCount ?: originalAlbum?.takeIf { albumHasSubstitutes }?.trackCount)
                        ?.takeIf { it > 0 },
                    albumArtist = (providedAlbum ?: originalAlbum?.takeIf { albumHasSubstitutes })?.let {
                        val names = mbRelease?.artistCredit
                            ?.mapNotNull { credit -> credit.name ?: credit.artist?.name }
                            ?.takeIf { credits -> credits.isNotEmpty() }
                            ?: it.artists
                        names.joinToString(indexer.artistDelimiter).takeIf { joined -> joined.isNotBlank() }
                    },
                    barcode = listOf(providerBarcode, releaseBarcode).firstOrNull { Barcodes.normalize(it) != null },
                    replaceCover = providedAlbum != null || substituted != null,
                    isrc = tidalTrack.isrc ?: provided?.isrc,
                )
            }
        }

        onLiveOutput("Metadata pre-fetch complete. Starting import process...")

        val command = importCommand + downloadUrls
        val (result, importedPaths) = collectImportedFiles(command, maxRetries, 0, aliveCheck, userId, onLiveOutput) { paths ->
            onLiveOutput("Waiting for cover art imports to finish...")
            val coverDataMap = coverDownloads.mapValues { it.value.await() }

            val libraryPaths = if (trackMetadataMap.values.any { it.substituted }) libraryFilePaths(paths) else emptySet()
            paths.withIndex().filter { indexer.isAudio(it.value) }.forEach { (index, downloaded) ->
                onLiveOutput("Post-processing: ${downloaded.absolutePathString()}")
                try {
                    var audioFile = AudioFileIO.read(downloaded.toFile())
                    val metadata = matchTrackMetadata(trackMetadataMap.values, downloaded, audioFile)
                    if (metadata == null) {
                        onLiveOutput("Could not find metadata match for: ${downloaded.absolutePathString()}")
                        return@forEach
                    }

                    val path = if (metadata.substituted) {
                        relocateSubstitute(downloaded, metadata, downloaded.absolutePathString() in libraryPaths, onLiveOutput)
                    } else downloaded
                    if (path != downloaded) {
                        paths[index] = path
                        audioFile = AudioFileIO.read(path.toFile())
                    }
                    val tag = audioFile.tag

                    if (providedAlbum != null || metadata.replaceCover) {
                        val position = metadata.trackNumber?.toString() ?: "?"
                        val total = metadata.trackTotal?.toString() ?: "?"
                        val disc = metadata.discNumber?.let { ", disc $it" }.orEmpty()
                        onLiveOutput("Tagged: ${metadata.title} - ${metadata.artist} (track $position/$total$disc of ${metadata.album ?: providedAlbum?.title})")
                    } else {
                        onLiveOutput("Tagged: ${metadata.title} - ${metadata.artist}")
                    }
                    tag.setField(FieldKey.TITLE, metadata.title)
                    tag.setField(FieldKey.ARTIST, metadata.artist)
                    metadata.album?.let { tag.setField(FieldKey.ALBUM, it) }
                    metadata.date?.let { tag.setField(FieldKey.YEAR, it) }
                    // A licensed copy carries the ids of its own release; the original's (or none) replace them.
                    val replaceIds = providedAlbum != null || metadata.substituted
                    if (replaceIds || tag.getFirst(FieldKey.MUSICBRAINZ_TRACK_ID).isNullOrBlank()) {
                        when {
                            metadata.mbId != null -> tag.setField(FieldKey.MUSICBRAINZ_TRACK_ID, metadata.mbId)
                            metadata.substituted -> tag.deleteField(FieldKey.MUSICBRAINZ_TRACK_ID)
                        }
                    }
                    if (replaceIds || tag.getFirst(FieldKey.MUSICBRAINZ_RELEASEID).isNullOrBlank()) {
                        when {
                            metadata.mbReleaseId != null -> tag.setField(FieldKey.MUSICBRAINZ_RELEASEID, metadata.mbReleaseId)
                            metadata.substituted -> tag.deleteField(FieldKey.MUSICBRAINZ_RELEASEID)
                        }
                    }
                    metadata.trackNumber?.let { tag.setField(FieldKey.TRACK, it.toString()) }
                    metadata.discNumber?.let { tag.setField(FieldKey.DISC_NO, it.toString()) }
                    metadata.trackTotal?.let { tag.setField(FieldKey.TRACK_TOTAL, it.toString()) }
                    metadata.albumArtist?.let { tag.setField(FieldKey.ALBUM_ARTIST, it) }
                    metadata.barcode?.let { tag.setField(FieldKey.BARCODE, it) }
                    if (metadata.substituted) {
                        metadata.isrc?.let { tag.setField(FieldKey.ISRC, it) }
                        metadata.tidalAlbumId?.let { audioFile.setAlbumUrl(albumUrl(it)) }
                    }
                    audioFile.setOriginalUrl(metadata.url)

                    if (tag.getFirst(FieldKey.LYRICS).isNullOrBlank()) {
                        val duration = (audioFile.audioHeader.preciseTrackLength * 1000).toLong()
                        val lyricsResponse =
                            lrcLibService.getLyrics(metadata.artist, metadata.title, metadata.album, duration)
                        lyricsResponse?.syncedLyrics?.let { synced ->
                            if (synced.isNotBlank()) {
                                tag.setField(FieldKey.LYRICS, synced)
                            }
                        }
                    }

                    if (audioFile.coverImage == null || metadata.replaceCover) {
                        val coverData = metadata.coverUrl?.let { coverDataMap[it] }
                        coverData?.let { data ->
                            audioFile.setCoverImage(data, imageUrl = metadata.coverUrl)
                        }
                    }
                    audioFile.commit()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error("Failed to post-process $downloaded", e)
                }
            }
        }

        val libraryUrls = urls.filter { url ->
            val track = tidalTracks[url] ?: return@filter true
            region?.outcome(track.id) != TidalRegionCheck.Outcome.Missing
        }.distinct()
        logImportResult(libraryUrls, result, importedPaths, region, userId, onLiveOutput)

        val animatedDataMap = animatedCoverDownloads.mapValues { it.value.await() }
        val insertables = trackMetadataMap.values
            .mapNotNull { meta ->
                val bytes = animatedDataMap[meta.animatedCoverUrl] ?: return@mapNotNull null
                InsertableAnimatedImage(bytes, bytes.sha256(), meta.animatedCoverUrl!!)
            }
            .distinctBy { it.contentHash }

        if (insertables.isNotEmpty()) {
            try {
                val hashToId = animatedImageService.createBatch(insertables)
                val providerName = metadataType.value

                dbQuery {
                    val tidalIdToSongId = SongProviderTable
                        .select(SongProviderTable.songId, SongProviderTable.externalId)
                        .where { SongProviderTable.provider eq providerName }
                        .andWhere { SongProviderTable.externalId inList trackMetadataMap.values.map { it.tidalId } }
                        .associate { it[SongProviderTable.externalId] to it[SongProviderTable.songId].value }
                    val songsBefore = entityStates(EntityType.SONG, tidalIdToSongId.values)

                    trackMetadataMap.values.forEach { meta ->
                        val bytes = animatedDataMap[meta.animatedCoverUrl] ?: return@forEach
                        val animId = hashToId[bytes.sha256()] ?: return@forEach
                        val songId = tidalIdToSongId[meta.tidalId] ?: return@forEach
                        SongTable.update({ SongTable.id eq songId }) {
                            it[SongTable.animatedCover] = EntityID(animId, AnimatedImageTable)
                        }
                    }
                    entityEvents.recordChanges(songsBefore)

                    val animatedByAlbum = trackMetadataMap.values
                        .filter { it.animatedCoverUrl != null && it.tidalAlbumId != null }
                        .groupBy { it.tidalAlbumId!! }

                    if (animatedByAlbum.isNotEmpty()) {
                        val tidalAlbumIdToAlbumId = AlbumProviderTable
                            .select(AlbumProviderTable.albumId, AlbumProviderTable.externalId)
                            .where { AlbumProviderTable.provider eq providerName }
                            .andWhere { AlbumProviderTable.externalId inList animatedByAlbum.keys.toList() }
                            .associate { it[AlbumProviderTable.externalId] to it[AlbumProviderTable.albumId].value }
                        val albumsBefore = entityStates(EntityType.ALBUM, tidalAlbumIdToAlbumId.values)

                        animatedByAlbum.forEach { (tidalAlbumId, tracks) ->
                            val meta = tracks.first()
                            val bytes = animatedDataMap[meta.animatedCoverUrl] ?: return@forEach
                            val animId = hashToId[bytes.sha256()] ?: return@forEach
                            val albumId = tidalAlbumIdToAlbumId[tidalAlbumId] ?: return@forEach
                            AlbumTable.update({ AlbumTable.id eq albumId }) {
                                it[AlbumTable.animatedCover] = EntityID(animId, AnimatedImageTable)
                            }
                        }
                        entityEvents.recordChanges(albumsBefore)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to save animated covers", e)
            }
        }

        result
    }

    /** The session of the account the download tool uses (token and, if known, its country). */
    internal open suspend fun accountSession(): TidalAccountSession? = null

    /** Catalog lookups in the country of [accountSession], or null if there is no usable session. */
    internal open suspend fun accountCatalog(log: suspend (String) -> Unit): TidalAccountCatalog? {
        val session = try {
            accountSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to read the Tidal session of $id", e)
            null
        }
        if (session == null) {
            log("Streamability check skipped: no Tidal session of $id available")
            return null
        }
        val country = session.countryCode?.takeIf { it.isNotBlank() } ?: TidalApiCatalog.sessionCountry(session.token)
        if (country == null) {
            log("Streamability check skipped: the country of the Tidal account is unknown")
            return null
        }
        return TidalApiCatalog(session.token, country)
    }

    /** Reads a credential file of this importer, from the credential server if it manages it. */
    protected suspend fun readCredentialFile(role: String, localFile: File): ByteArray? {
        val name = credentialName
        if (name != null && credentialManagedRemotely()) {
            val resolved = credentialProvider.resolve(name) as? ResolvedCredential.Files ?: return null
            return resolved.files.firstOrNull { it.role == role }?.let { Base64.decode(it.contentBase64) }
        }
        return localFile.takeIf { it.isFile }?.readBytes()
    }

    private suspend fun checkStreamability(
        tracks: List<IMetadataService.Track>,
        log: suspend (String) -> Unit
    ): TidalRegionCheck.Report? {
        if (tracks.isEmpty()) return null
        return try {
            val catalog = accountCatalog(log) ?: return null
            TidalRegionCheck(catalog).check(tracks, log)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Streamability check failed", e)
            log("Streamability check failed (${e.message}), downloading the tracks as they are")
            null
        }
    }

    private fun trackUrl(id: Long) = "https://tidal.com/track/$id"

    private fun albumUrl(id: String) = "https://tidal.com/album/$id"

    /** The metadata of a downloaded file: by the track id in its name first, then by title and artist. */
    private fun matchTrackMetadata(candidates: Collection<TrackMetadata>, path: Path, audioFile: AudioFile): TrackMetadata? {
        val name = path.nameWithoutExtension
        candidates.find { name == it.fileTidalId || name.startsWith("${it.fileTidalId} ") }?.let { return it }

        val fileTitle = audioFile.title
        val fileArtists = audioFile.getArtists(indexer.artistDelimiter)
        return candidates.find { meta ->
            meta.originalTitle.equals(fileTitle, true) &&
                meta.originalArtists.any { artist -> fileArtists.any { it.equals(artist, true) } }
        }
    }

    /** Downloaded files that already belong to a song in the library; they are copied, never moved. */
    private suspend fun libraryFilePaths(paths: List<Path>): Set<String> {
        val audio = paths.filter { indexer.isAudio(it) }.map { it.absolutePathString() }
        if (audio.isEmpty()) return emptySet()
        return try {
            songService.existingFilePaths(audio)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to look up downloaded files in the library", e)
            audio.toSet()
        }
    }

    /**
     * Moves a licensed copy to the path the original track would have been downloaded to: tiddl files a
     * track under `<album id>/<track id>`, so the copy's ids in the folder and file name are replaced by
     * the original's. Files in any other layout stay where they are (ALBUM_URL still files them). The file then neither shares its path with a direct download of the
     * copy nor lands in the folder of the copy's release. A file that already belongs to a library song
     * ([inLibrary], e.g. an earlier import of the copy's release) is copied instead of moved.
     */
    private suspend fun relocateSubstitute(
        downloaded: Path,
        metadata: TrackMetadata,
        inLibrary: Boolean,
        log: suspend (String) -> Unit,
    ): Path {
        val parent = downloaded.parent ?: return downloaded
        val originalAlbumId = metadata.tidalAlbumId ?: return downloaded
        if (parent.fileName?.toString() != metadata.fileTidalAlbumId) return downloaded
        val targetFolder = parent.resolveSibling(originalAlbumId)
        val name = downloaded.fileName.toString()
        val targetName = if (downloaded.nameWithoutExtension == metadata.fileTidalId || name.startsWith("${metadata.fileTidalId} ")) {
            metadata.tidalId + name.removePrefix(metadata.fileTidalId)
        } else name
        val target = targetFolder.resolve(targetName)
        if (target == downloaded) return downloaded

        return try {
            Files.createDirectories(targetFolder)
            val siblings = listOf(downloaded to target, downloaded.atmosSibling to target.atmosSibling)
                .filter { (source, _) -> source.exists() }
            siblings.forEach { (source, destination) ->
                if (inLibrary) Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
                else Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
            }
            log("Filed licensed copy ${metadata.fileTidalId} as ${metadata.tidalId}: ${target.absolutePathString()}")
            target
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to move licensed copy $downloaded to $target", e)
            downloaded
        }
    }

    private fun importReasons(region: TidalRegionCheck.Report?, notStreamed: Int): List<String> = buildList {
        if (region != null && region.blocked > 0) {
            add("${region.streamable} of ${region.total} tracks streamable in ${region.countryCode}")
            if (region.substituted > 0) add("${region.substituted} replaced by licensed copies")
            if (region.missing > 0) add("${region.missing} without a licensed copy")
        }
        if (notStreamed > 0) add("$id could not stream $notStreamed tracks")
    }

    private fun List<String>.asSuffix(): String = if (isEmpty()) "" else " (${joinToString(", ")})"

    private suspend fun logImportResult(
        libraryUrls: List<String>,
        result: ProcessExecutionResult,
        paths: List<Path>,
        region: TidalRegionCheck.Report?,
        userId: PlatformUUID?,
        log: suspend (String) -> Unit
    ) {
        val files = paths.filter { indexer.isAudio(it) }.map { it.absolutePathString() }.distinct().size
        val notStreamed = CANT_STREAM.findAll(result.fullOutput).count()
        val reasons = importReasons(region, notStreamed).asSuffix()

        if (files == 0) {
            log("Import result: no files downloaded$reasons")
            return
        }

        val trackUrls = libraryUrls.filter { parseUrl(it)?.second == Type.SONG }
        val inLibrary = if (userId != null && trackUrls.isNotEmpty()) {
            try {
                songService.byOriginalUrls(trackUrls, userId).values.count { it != null }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to count the imported songs", e)
                null
            }
        } else null

        val library = when {
            inLibrary == null -> ""
            inLibrary == 0 -> ", none of them indexed"
            else -> ", $inLibrary of ${trackUrls.size} tracks in the library" +
                (files - inLibrary).takeIf { it > 0 }?.let { " ($it files not indexed)" }.orEmpty()
        }
        log("Import result: $files files downloaded$library$reasons")
    }

    override suspend fun getWrapper(type: Type, ids: List<String>, user: User): IdsWrapper {
        val metadataService = MetadataService.getMetadataService(IMetadataService.MetadataType.tidal, get())
        return when (type) {
            Type.MIX -> IdsWrapper.from(type, ids.associateBy { UUID.randomUUID().mostSignificantBits })
            Type.SONG, Type.VIDEO -> IdsWrapper.from(
                type,
                ids.associateBy { UUID.randomUUID().mostSignificantBits })

            Type.ARTIST -> {
                val groups = ids.asFlow().map { id ->
                    val tracks = metadataService.getArtistTracks(id, priority = HttpClientPriority.HIGH)
                    IdsGroup(
                        id,
                        emptyFlow(),
                        IMetadataService.FlowArtist(
                            id = id,
                            tracks = tracks
                        )
                    )
                }
                IdsWrapper(type, groups)
            }

            Type.ALBUM -> {
                val groups = ids.asFlow().map { id ->
                    val tidalAlbum = try {
                        metadataService.getAlbumsByIds(listOf(id), HttpClientPriority.HIGH).firstOrNull()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("Failed to load Tidal album $id", e)
                        null
                    }
                    IdsGroup(
                        id,
                        emptyFlow(),
                        IMetadataService.Album(
                            id = id,
                            title = tidalAlbum?.title ?: "",
                            barcode = tidalAlbum?.barcode,
                            tracks = metadataService.getAlbumTracks(id, priority = HttpClientPriority.HIGH),
                        )
                    )
                }
                IdsWrapper(type, groups)
            }

            Type.PLAYLIST -> {
                val groups = metadataService.getPlaylistsByIds(ids, true, user, priority = HttpClientPriority.HIGH)
                    .map { playlist ->
                        IdsGroup(
                            playlist.id,
                            playlist.sharedTracks.map {
                                Pair(
                                    it.addedAt?.toInstant()?.toEpochMilli()
                                        ?: UUID.randomUUID().mostSignificantBits, it.id
                                )
                            },
                            playlist
                        )
                    }
                IdsWrapper(type, groups)
            }
        }
    }

    override suspend fun updateAlbumMetadata(albumId: PlatformUUID, originalId: String): Boolean {
        return try {
            val tidalId = originalId.removePrefix("tidal:")
            val metadataService = MetadataService.getMetadataService(IMetadataService.MetadataType.tidal, get())
            val tidalAlbums = metadataService.getAlbumsByIds(listOf(tidalId))
            val tidalAlbum = tidalAlbums.firstOrNull()
            if (tidalAlbum != null) {
                dbQuery {
                    val before = entityStates(EntityType.ALBUM, listOf(albumId))
                    AlbumTable.update({ AlbumTable.id eq albumId }) {
                        it[AlbumTable.songCount] = tidalAlbum.trackCount
                    }
                    entityEvents.recordChanges(before)
                    tidalAlbum.releaseDate?.let { albumService.fillUnknownReleaseDatesTx(mapOf(albumId to it)) }
                }
                true
            } else false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to update Tidal album metadata for $originalId", e)
            false
        }
    }

    override fun extractLoginUrl(log: String): String? {
        val regex = Regex("""https?://link\.tidal\.com/[^\s,]+""")
        return regex.find(log)?.value
    }

    override suspend fun parseUrl(url: String): Pair<String, Type?>? {
        return ParserFactory.getParserForProvider("tidal")?.parse(url)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun importIds(
        ids: List<String>,
        type: Type,
        user: User,
        callback: suspend (List<String>) -> Unit
    ): Pair<Boolean, List<UserSong>> {
        val downloadStage = mutableListOf<String>()
        val downloadStageMutex = Mutex()

        val wrapper = getWrapper(type, ids, user)

        val existingSongs = if (wrapper.fetchExistingSongs()) {
            songService.byOriginalIds(ids.map { "https://tidal.com/track/$it" }, user.id)
        } else emptyList()

        val existingUrls = existingSongs.map { it.originalUrl }
        var contentToDownload = false

        when (type) {
            Type.PLAYLIST -> {
                wrapper.idGroups.buffer(2).collect { idGroup ->
                    val playlistId = idGroup.metadata?.let { playlist ->
                        if (playlist is IMetadataService.FlowPlaylist) {
                            val image = playlist.images.largest
                            val imageBytes = ApiClient.instance.safeGetImage(image.url)

                            val imageHash = imageBytes?.let { bytes ->
                                val hash = bytes.sha256()
                                imageService.createBatch(
                                    listOf(
                                        InsertableImage(
                                            data = bytes,
                                            imageHash = hash,
                                            origin = image.url
                                        )
                                    )
                                )
                                hash
                            }

                            userPlaylistService.getOrAddPlaylist(
                                user.id, idGroup.id, InsertablePlaylist(
                                    name = playlist.name,
                                    description = playlist.description,
                                    songPaths = emptyList(),
                                    imageHash = imageHash,
                                    origin = "https://tidal.com/playlist/${playlist.id}"
                                )
                            )
                        } else null
                    }

                    idGroup.metadata?.let { playlist ->
                        if (playlist is IMetadataService.FlowPlaylist) {
                            playlist.sharedTracks
                                .buffer(100)
                                .filterExisting(
                                    songService = songService,
                                    user = user
                                ) { songIds ->
                                    if (playlistId != null) {
                                        userPlaylistService.addToPlaylist(playlistId, songIds)
                                        importService.logger.info("Added ${songIds.size} songs to playlist $playlistId")
                                    }
                                }
                                .collect { trackChunk ->
                                    contentToDownload = true
                                    importService.addToQueue(
                                        UrlImportQueueEntry(
                                            urls = trackChunk
                                                .map { track -> "https://tidal.com/track/${track.id}" }
                                                .toMutableList(),
                                            ids = trackChunk.map { it.id },
                                            byUser = user.id,
                                            maxRetries = trackChunk.size,
                                            type = Type.SONG,
                                            importer = ImportBackend(id)
                                        ),
                                        playlistId?.let {
                                            ImportCompletion.AddToPlaylist(
                                                it,
                                                trackChunk.mapNotNull { track ->
                                                    track.addedAt?.let { addedAt ->
                                                        ImportCompletion.AddToPlaylist.Slot(
                                                            url = "https://tidal.com/track/${track.id}",
                                                            addedAt = addedAt.toInstant().toEpochMilli()
                                                        )
                                                    }
                                                }
                                            )
                                        }
                                    )
                                }
                        }
                    }
                }
            }

            Type.ALBUM -> {
                wrapper.idGroups.buffer(2).collect { idGroup ->
                    idGroup.metadata?.let { metadata ->
                        val barcode = (metadata as? IMetadataService.Album)?.barcode
                        when (metadata) {
                            is IMetadataService.Album -> metadata.tracks
                            else -> emptyFlow()
                        }
                            .buffer(100)
                            .filterExisting(
                                songService = songService,
                                user = user,
                                chunkSize = 100,
                                deduplicateByIsrc = barcode != null,
                                isrcAlbumBarcode = barcode
                            ).collect { trackChunk ->
                                importService.addToQueue(
                                    UrlImportQueueEntry(
                                        urls = trackChunk
                                            .map { track -> "https://tidal.com/track/${track.id}" }
                                            .toMutableList(),
                                        ids = trackChunk.map { it.id },
                                        byUser = user.id,
                                        maxRetries = trackChunk.size,
                                        type = Type.SONG,
                                        importer = ImportBackend(id)
                                    )
                                )
                            }
                    }
                }
            }

            Type.ARTIST -> {
                wrapper.idGroups.buffer(2).collect { idGroup ->
                    idGroup.metadata?.let { metadata ->
                        when (metadata) {
                            is IMetadataService.FlowArtist -> metadata.sharedTracks
                            else -> emptyFlow()
                        }
                            .buffer(100)
                            .filterExisting(
                                songService = songService,
                                user = user,
                                deduplicateByIsrc = false
                            ).collect { trackChunk ->
                                importService.addToQueue(
                                    UrlImportQueueEntry(
                                        urls = trackChunk
                                            .map { track -> "https://tidal.com/track/${track.id}" }
                                            .toMutableList(),
                                        ids = trackChunk.map { it.id },
                                        byUser = user.id,
                                        maxRetries = trackChunk.size,
                                        type = Type.SONG,
                                        importer = ImportBackend(id)
                                    )
                                )
                            }
                    }
                }
            }

            Type.MIX, Type.SONG, Type.VIDEO -> {
                downloadStageMutex.withLock {
                    downloadStage.addAll(wrapper.getIds().toList().filter { id ->
                        existingUrls.none { url ->
                            url.split("/").contains(id)
                        }
                    })
                }

                val chunkSize = 20
                while (downloadStageMutex.withLock { downloadStage.isNotEmpty() }) {
                    contentToDownload = true
                    val urls = downloadStageMutex.withLock {
                        val chunk = downloadStage.take(chunkSize)
                        downloadStage.removeAll(chunk)
                        chunk
                    }
                    importService.addToQueue(
                        UrlImportQueueEntry(
                            urls = urls.map { "https://tidal.com/${wrapper.type.value}/${it}" }
                                .toMutableList(),
                            ids = urls,
                            byUser = user.id,
                            type = wrapper.type,
                            importer = ImportBackend(id)
                        ) {
                            callback(urls)
                        })
                    if (downloadStage.isEmpty()) break
                }
            }
        }

        return Pair(contentToDownload, existingSongs)
    }
}
