package dev.dertyp.services.gamdl

import dev.dertyp.PlatformUUID
import dev.dertyp.audio.AudioConfig
import dev.dertyp.audio.LosslessFormat
import dev.dertyp.audio.Transcoder
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.*
import dev.dertyp.core.process.ExternalTool
import dev.dertyp.credentials.CredentialFileRoles
import dev.dertyp.credentials.CredentialNames
import dev.dertyp.data.User
import dev.dertyp.data.UserSong
import dev.dertyp.plugins.ALAC_EXTENSION
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.plugins.atmosSibling
import dev.dertyp.plugins.isAtmosVariant
import dev.dertyp.services.SongService
import dev.dertyp.services.import.*
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.MetadataService
import dev.dertyp.utils.parsers.ParserFactory
import io.ktor.server.application.ApplicationEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.component.inject
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.path.*

@OptIn(ExperimentalAtomicApi::class)
class GamdlService(
    indexer: IPluginIndexer,
    storageService: IServerStorageService
) : BaseImporter(indexer, storageService) {
    override val id: String = ID
    override val metadataType = IMetadataService.MetadataType.appleMusic
    override val installed: Boolean get() = tool.installed
    override val enabled: Boolean get() = installed && tokenFileExists()
    override val credentialName: String = CredentialNames.IMPORTER_GAMDL

    private val environment by inject<ApplicationEnvironment>()
    private val serverConfig by inject<ServerConfig>()
    private val songService by inject<SongService>()
    private val audioConfig by inject<AudioConfig>()
    private val importService by inject<ImportService>()
    private val transcoder by inject<Transcoder>()

    override val tool = ExternalTool("gamdl", acceptsResolvedPath = true)

    internal val processLock = Mutex()

    companion object {
        val ID = ImportBackend.Gamdl.id
        private const val STOREFRONT = "us"
        private const val CODEC_ALAC = "alac"
        private const val CODEC_ATMOS = "atmos"
    }

    override val capabilities: Set<ImporterCapability> = setOf(
        ImporterCapability.IMPORT_SONG,
        ImporterCapability.IMPORT_ALBUM,
        ImporterCapability.IMPORT_ARTIST,
        ImporterCapability.IMPORT_PLAYLIST,
        ImporterCapability.CREDENTIALS,
    )

    val appleAuthFile: File
        get() = File(serverConfig.importers.gamdl.appleAuthPath)
    internal val signedOutMarker: File
        get() = File(appleAuthFile.path + ".signed-out")
    private val wvdPath: String?
        get() = serverConfig.importers.gamdl.wvdPath

    override val loginCommand: MutableList<String> = mutableListOf()
    override val favImportCommand: MutableList<String> = mutableListOf()

    override val importCommand: MutableList<String>
        get() = buildList {
            add("gamdl")
            add("--no-config")
            add("rip")
            add("--apple-auth-path"); add(appleAuthFile.absolutePath)
            add("--album-folder-template"); add("{album_id}")
            add("--compilation-folder-template"); add("{album_id}")
            add("--single-disc-file-template"); add("{title_id}")
            add("--multi-disc-file-template"); add("{title_id}")
            add("--no-database")
            add("--no-progress")
            add("--no-lyrics-file")
            add("--no-tracebacks")
            wvdPath?.let { add("--widevine-device-path"); add(it) }
        }.toMutableList()

    override fun credentialTargets(): Map<String, File> = buildMap {
        put(CredentialFileRoles.GAMDL_ACCOUNT, appleAuthFile)
        wvdPath?.let { put(CredentialFileRoles.GAMDL_WVD, File(it)) }
    }

    override fun authorizedCheck(result: ProcessExecutionResult): Boolean = tokenFileExists()

    override fun tokenFileExists(): Boolean =
        credentialPresent(appleAuthFile) && (credentialManagedRemotely() || !signedOutMarker.exists())

    override fun canHandle(url: String): Boolean =
        ParserFactory.getParserForProvider("apple")?.canHandle(url) ?: false

    override suspend fun parseUrl(url: String): Pair<String, Type?>? =
        ParserFactory.getParserForProvider("apple")?.parse(url)

    override suspend fun provideCredentials(credentials: ImporterCredentials) {
        throw IllegalArgumentException(
            "gamdl signs in with an Apple Account in the importer settings, cookies are no longer supported"
        )
    }

    override suspend fun importFavoriteCollection(
        type: ImportFavType,
        maxRetries: Int,
        aliveCheck: suspend () -> Boolean,
        userId: PlatformUUID?,
        onLiveOutput: suspend (String) -> Unit
    ): ProcessExecutionResult =
        ProcessExecutionResult(-1, "gamdl does not support favorite imports.", "")

    private fun songUrl(id: String) = "https://music.apple.com/$STOREFRONT/song/$id"

    override suspend fun getWrapper(type: Type, ids: List<String>, user: User): IdsWrapper {
        val meta = MetadataService.getMetadataService(IMetadataService.MetadataType.appleMusic, environment)
        return when (type) {
            Type.MIX, Type.SONG, Type.VIDEO ->
                IdsWrapper.from(type, ids.associateBy { UUID.randomUUID().mostSignificantBits })

            Type.ARTIST -> {
                val groups = ids.asFlow().map { id ->
                    IdsGroup(
                        id,
                        emptyFlow(),
                        IMetadataService.FlowArtist(
                            id = id,
                            tracks = meta.getArtistTracks(id, priority = HttpClientPriority.HIGH)
                        )
                    )
                }
                IdsWrapper(type, groups)
            }

            Type.ALBUM -> {
                val groups = ids.asFlow().map { id ->
                    IdsGroup(
                        id,
                        emptyFlow(),
                        IMetadataService.Album(
                            id = id,
                            title = "",
                            tracks = meta.getAlbumTracks(id, priority = HttpClientPriority.HIGH)
                        )
                    )
                }
                IdsWrapper(type, groups)
            }

            Type.PLAYLIST -> {
                val groups =
                    meta.getPlaylistsByIds(ids, true, user, priority = HttpClientPriority.HIGH).map { playlist ->
                        IdsGroup(
                            playlist.id,
                            playlist.sharedTracks.map { UUID.randomUUID().mostSignificantBits to it.id },
                            playlist
                        )
                    }
                IdsWrapper(type, groups)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun importIds(
        ids: List<String>,
        type: Type,
        user: User,
        callback: suspend (List<String>) -> Unit
    ): Pair<Boolean, List<UserSong>> {
        var contentToImport = false

        when (type) {
            Type.SONG, Type.MIX -> {
                val urls = ids.map { songUrl(it) }
                val existingSongs = songService.byOriginalIds(urls, user.id)
                val existingUrls = existingSongs.map { it.originalUrl }
                val toImport = urls.filter { it !in existingUrls }
                if (toImport.isNotEmpty()) {
                    contentToImport = true
                    importService.addToQueue(
                        UrlImportQueueEntry(
                            urls = toImport.toMutableList(),
                            ids = ids,
                            byUser = user.id,
                            type = type,
                            importer = ImportBackend(id)
                        ) { callback(ids) }
                    )
                }
                return contentToImport to existingSongs
            }

            Type.ALBUM, Type.ARTIST, Type.PLAYLIST -> {
                // getWrapper carries the expanded tracks in each group's metadata flow
                // (ids is empty for these types), so read from there — mirrors TidalBaseImporter.
                getWrapper(type, ids, user).idGroups.buffer(2).collect { idGroup ->
                    val tracks = when (val meta = idGroup.metadata) {
                        is IMetadataService.Album -> meta.tracks
                        is IMetadataService.FlowArtist -> meta.sharedTracks
                        is IMetadataService.FlowPlaylist -> meta.sharedTracks
                        else -> emptyFlow()
                    }
                    tracks.buffer(100)
                        .filterExisting(songService = songService, user = user, deduplicateByIsrc = false)
                        .collect { trackChunk ->
                            contentToImport = true
                            val trackIds = trackChunk.map { it.id }
                            importService.addToQueue(
                                UrlImportQueueEntry(
                                    urls = trackIds.map { songUrl(it) }.toMutableList(),
                                    ids = trackIds,
                                    byUser = user.id,
                                    maxRetries = trackChunk.size,
                                    type = Type.SONG,
                                    importer = ImportBackend(id)
                                ) { callback(trackIds) }
                            )
                        }
                }
            }

            else -> {}
        }

        return contentToImport to emptyList()
    }

    @OptIn(ExperimentalAtomicApi::class)
    override suspend fun importContent(
        urls: List<String>,
        maxRetries: Int,
        aliveCheck: suspend () -> Boolean,
        userId: PlatformUUID?,
        metadata: IMetadataService.BaseMetadata?,
        onLiveOutput: suspend (String) -> Unit
    ): ProcessExecutionResult {
        loggingIn.waitForChange(false)

        val tracksPath = pluginStorage.tracksPath?.let { Path(it) }
            ?: return ProcessExecutionResult(-1, "", "No tracks path is configured for gamdl")
        val staging = tracksPath.resolve(".gamdl-atmos-${UUID.randomUUID()}")

        return try {
            val mainFiles = mutableListOf<Path>()
            val (alacResult, atmosResult) = processLock.withLock {
                appleAuthFile.absoluteFile.parentFile?.mkdirs()
                val startTime = Instant.now().toEpochMilli()

                onLiveOutput("Starting gamdl ALAC pass for ${urls.size} url(s)...")
                val alac = runPass(CODEC_ALAC, tracksPath, urls, aliveCheck, onLiveOutput)
                val alacFiles = tracksPath.getModifiedSince(startTime)
                    .filter { it.extension == ALAC_EXTENSION && !it.isAtmosVariant && !it.startsWith(staging) && it.exists() }

                onLiveOutput("Starting gamdl Dolby Atmos pass for ${urls.size} url(s)...")
                val atmos = runPass(CODEC_ATMOS, staging, urls, aliveCheck, onLiveOutput)
                val atmosFiles = staging.takeIf { it.exists() }?.toFile()?.walkTopDown()
                    ?.map { it.toPath() }
                    ?.filter { it.isRegularFile() && it.extension == ALAC_EXTENSION }
                    ?.toList().orEmpty()

                mainFiles += postProcess(tracksPath, staging, alacFiles, atmosFiles, onLiveOutput)
                alac to atmos
            }

            val missing = requestedSongIds(urls) - mainFiles.map { it.nameWithoutExtension }.toSet()
            missing.forEach { onLiveOutput("No ALAC or Dolby Atmos stream was downloaded for $it") }

            onLiveOutput("Queueing ${mainFiles.size} song(s) for indexing...")
            indexer.queue(
                songPaths = mainFiles.distinct(),
                playlistPaths = emptyList(),
                type = indexer.id,
                userId = userId,
                stdout = onLiveOutput,
            ).await()

            val failed = missing.isNotEmpty() || (mainFiles.isEmpty() && alacResult.exitCode != 0)
            ProcessExecutionResult(
                exitCode = if (failed) alacResult.exitCode.takeIf { it != 0 } ?: 1 else 0,
                fullOutput = alacResult.fullOutput + atmosResult.fullOutput,
                error = if (missing.isEmpty()) alacResult.error
                else "No ALAC or Dolby Atmos stream for ${missing.joinToString()}",
            )
        } finally {
            staging.toFile().deleteRecursively()
        }
    }

    private suspend fun runPass(
        codec: String,
        outputDir: Path,
        urls: List<String>,
        aliveCheck: suspend () -> Boolean,
        onLiveOutput: suspend (String) -> Unit
    ): ProcessExecutionResult {
        val command = importCommand + listOf("--song-codec", codec, "--output-dir", outputDir.absolutePathString()) + urls
        return executeImporter(command, aliveCheck, workingDirectory) {
            if (!aliveCheck()) throw ClientCloseException()
            onLiveOutput(it)
        }
    }

    private suspend fun postProcess(
        tracksPath: Path,
        staging: Path,
        alacFiles: List<Path>,
        atmosFiles: List<Path>,
        onLiveOutput: suspend (String) -> Unit
    ): List<Path> {
        val alacById = alacFiles.associateBy { it.nameWithoutExtension }
        val atmosById = atmosFiles.associateBy { it.nameWithoutExtension }
        return (alacById.keys + atmosById.keys).mapNotNull { id ->
            val alac = alacById[id]
            val atmos = atmosById[id]
            when {
                alac != null -> finishAlac(alac, onLiveOutput)?.also { main ->
                    atmos?.let {
                        it.moveTo(main.atmosSibling, overwrite = true)
                        onLiveOutput("Dolby Atmos: ${main.atmosSibling.name} next to ${main.name}")
                    }
                }

                atmos != null -> {
                    val target = tracksPath.resolve(staging.relativize(atmos))
                    target.parent.createDirectories()
                    atmos.moveTo(target, overwrite = true)
                    atmosProcessor.process(target, onLiveOutput)
                }

                else -> null
            }
        }
    }

    private suspend fun finishAlac(alac: Path, onLiveOutput: suspend (String) -> Unit): Path? {
        val target = audioConfig.losslessFormat
        if (target == LosslessFormat.ALAC) return alac
        val output = alac.resolveSibling(alac.nameWithoutExtension + "." + target.extension)
        return try {
            transcoder.convertLossless(alac.toFile(), output.toFile(), target)
            alac.deleteIfExists()
            output
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Converting ${alac.absolutePathString()} to ${target.extension} failed", e)
            onLiveOutput("Converting ${alac.name} to ${target.extension} failed, the song is not imported: ${e.message}")
            output.deleteIfExists()
            alac.deleteIfExists()
            null
        }
    }

    private suspend fun requestedSongIds(urls: List<String>): Set<String> =
        urls.mapNotNull { url -> parseUrl(url)?.takeIf { it.second == Type.SONG }?.first }.toSet()
}
