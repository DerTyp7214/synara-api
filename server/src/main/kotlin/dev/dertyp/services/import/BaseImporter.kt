package dev.dertyp.services.import

import dev.dertyp.PlatformUUID
import dev.dertyp.audio.AtmosProcessor
import dev.dertyp.audio.LossyDownloadConverter
import dev.dertyp.core.*
import dev.dertyp.core.process.ExternalTool
import dev.dertyp.data.User
import dev.dertyp.data.UserSong
import dev.dertyp.plugins.IImporter
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.plugins.SearchResult
import dev.dertyp.plugins.isAtmosVariant
import dev.dertyp.services.Service
import dev.dertyp.services.credentials.CredentialProvider
import dev.dertyp.services.credentials.ImporterCredentialMaterializer
import dev.dertyp.services.metadata.IMetadataService
import kotlinx.coroutines.yield
import org.koin.core.component.inject
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.path.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalAtomicApi::class)
abstract class BaseImporter(override var indexer: IPluginIndexer, internal val storageService: IServerStorageService) :
    Service(), IImporter {
    override val id: String get() = this::class.simpleName!!.lowercase().removeSuffix("service")
    override val name: String get() = this::class.simpleName!!.removeSuffix("service")
    override val pluginId: String get() = id

    protected val pluginStorage by lazy { storageService.forImporter(ImportBackend(id)) }
    internal open val atmosProcessor: AtmosProcessor by inject()
    internal open val lossyDownloadConverter: LossyDownloadConverter by inject()
    protected val credentialProvider by inject<CredentialProvider>()
    private val credentialMaterializer by inject<ImporterCredentialMaterializer>()

    open val credentialName: String? = null

    open fun credentialTargets(): Map<String, File> = emptyMap()

    protected fun credentialManagedRemotely(): Boolean =
        credentialName?.let { credentialProvider.isManagedRemotely(it) } ?: false

    protected fun credentialPresent(localFile: File): Boolean {
        val name = credentialName
        if (name != null && credentialProvider.isManagedRemotely(name)) return credentialProvider.isAvailable(name)
        return localFile.exists()
    }

    open val workingDirectory: File? get() = pluginStorage.tracksPath?.let { File(it).apply { mkdirs() } }

    internal val loggingIn = AtomicBoolean(false)

    protected abstract val tool: ExternalTool

    internal abstract fun authorizedCheck(result: ProcessExecutionResult): Boolean
    internal open fun parseFavType(favType: ImportFavType): String = favType.name
    abstract override fun canHandle(url: String): Boolean
    abstract val loginCommand: MutableList<String>
    abstract val importCommand: MutableList<String>
    abstract val favImportCommand: MutableList<String>

    /**
     * The output files of this [command], if the importer can tell them from the command alone (fixed output
     * template). A non-null result replaces the modified-since scan of the storage directories: only these
     * files are collected, including ones that predate the run (the tool skipped them because they already
     * existed). Files of other imports whose mtime changed during this run are never picked up then.
     * Null means the outputs are unknown and everything modified since the import started is collected.
     */
    internal open fun expectedOutputPaths(command: Collection<String>): List<Path>? = null

    internal open suspend fun handleErrors(
        command: Collection<String>,
        result: ProcessExecutionResult,
        currentTry: Int,
        maxRetries: Int,
        paths: MutableList<Path>,
        aliveCheck: suspend () -> Boolean,
        userId: PlatformUUID? = null,
        logProxy: suspend (String) -> Unit
    ): ProcessExecutionResult = result

    /** A lossy download the indexer would skip; it is converted to the lossless format before indexing. */
    private fun isLossyDownload(path: Path): Boolean =
        path.extension.lowercase() in LossyDownloadConverter.EXTENSIONS && !path.isAtmosVariant && !indexer.isAudio(path)

    @OptIn(ExperimentalAtomicApi::class)
    internal open suspend fun collectImportedFiles(
        command: Collection<String>,
        maxRetries: Int = 5,
        currentTry: Int = 0,
        aliveCheck: suspend () -> Boolean,
        userId: PlatformUUID? = null,
        logProxy: suspend (String) -> Unit,
        onFilesFound: suspend (MutableList<Path>) -> Unit = {}
    ): Pair<ProcessExecutionResult, List<Path>> {
        val startTime = Instant.now().toEpochMilli()
        val pathLines = mutableListOf<String>()

        val paths = mutableListOf<Path>()
        val songPaths = mutableListOf<Path>()
        val playlistPaths = mutableListOf<Path>()

        var result: ProcessExecutionResult

        try {
            logProxy("Starting import process...")
            result = executeImporter(command, aliveCheck, workingDirectory) {
                if (!aliveCheck()) throw ClientCloseException()
                logProxy(it)
            }

            val ownOutputs = expectedOutputPaths(command)
                ?.map { it.toAbsolutePath().normalize() }
                ?.distinct()
            if (ownOutputs != null) {
                logProxy("Found ${ownOutputs.size} output files of this import.")
                pathLines.addAll(ownOutputs.map { it.absolutePathString() })
            } else {
                for (root in listOfNotNull(pluginStorage.tracksPath, pluginStorage.playlistsPath)) {
                    for (path in Path(root).getModifiedSince(startTime)) {
                        pathLines.add(path.absolutePathString())
                    }
                }

                logProxy("Found ${pathLines.size} files since the import started.")
            }

            paths.addAll(pathLines.map { Path(it) }.filter { it.exists() }.toMutableList())

            logProxy("Found ${paths.size} valid paths.")

            val atmosPaths = if (paths.any { it.extension.equals("m4a", ignoreCase = true) }) {
                paths.filter { atmosProcessor.isAtmos(it) }.toSet()
            } else emptySet()
            for (m4a in atmosPaths) {
                val lossless = atmosProcessor.process(m4a, logProxy) ?: continue
                paths[paths.indexOf(m4a)] = lossless
            }
            for (index in paths.indices) {
                val path = paths[index]
                if (path in atmosPaths || !isLossyDownload(path)) continue
                val lossless = lossyDownloadConverter.convert(path, logProxy) ?: continue
                paths[index] = lossless
            }
            logProxy("Import process finished with exit code ${result.exitCode}.")

            val pathAlternation =
                "(${pluginStorage.playlistsPath}|${pluginStorage.albumsPath})"

            val playlistRegex =
                Regex("${pathAlternation}/([^/]+?)/_[^/]+?\\.m3u", RegexOption.DOT_MATCHES_ALL)

            playlistRegex.findAll(result.fullOutput.oneLine()).forEach { matchResult ->
                val fullMatch = matchResult.value

                try {
                    val path = Path(fullMatch)
                    if (path.exists()) paths.add(path)
                    else {
                        val siblings = path.parent.listDirectoryEntries()
                        val siblingPath = siblings.find { it.extension == indexer.playlistExtension }
                        if (siblingPath?.exists() == true) paths.add(siblingPath)
                        else logger.info("PlaylistPath $path ($fullMatch) does not exist")
                    }
                } catch (e: Throwable) {
                    e.printStackTrace()
                }
            }

            for (path in paths.filter { it.extension == indexer.playlistExtension }) {
                if (!path.exists()) continue
                for (line in path.readLines()) {
                    try {
                        val songPath = path.resolveRelativeAbsolute(line)
                        if (songPath.exists()) paths.add(songPath)
                    } catch (_: Throwable) {
                    }
                }
            }

            if (result.exitCode == 1 && pluginStorage.playlistsPath != null) {
                result = handleErrors(command, result, currentTry, maxRetries, paths, aliveCheck, userId, logProxy)
            }

            onFilesFound(paths)
        } finally {
            if (currentTry == 0) {
                songPaths.addAll(
                    paths
                        .filter { indexer.isAudio(it) }
                        .distinctBy { it.absolutePathString() }
                )

                playlistPaths.addAll(
                    paths
                        .filter { it.isInside(pluginStorage.playlistsPath ?: it.parent.absolutePathString()) }
                        .filter { it.extension == indexer.playlistExtension }
                        .distinctBy { it.absolutePathString() }
                )

                logProxy("Queueing ${songPaths.size} songs and ${playlistPaths.size} playlists for indexing...")
                indexer.queue(
                    songPaths = songPaths.distinct(),
                    playlistPaths = playlistPaths.distinct(),
                    type = indexer.id,
                    userId = userId,
                    stdout = logProxy,
                ).await()
            }
        }

        return Pair(result, paths)
    }

    @OptIn(ExperimentalAtomicApi::class)
    override suspend fun getWrapper(
        type: Type,
        ids: List<String>,
        user: User
    ): IdsWrapper {
        return when (type) {
            Type.MIX -> IdsWrapper.from(type, ids.associateBy { UUID.randomUUID().mostSignificantBits })
            Type.SONG -> IdsWrapper.from(type, ids.associateBy { UUID.randomUUID().mostSignificantBits })
            else -> IdsWrapper.from(type, emptyMap())
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    override suspend fun importIds(
        ids: List<String>,
        type: Type,
        user: User,
        callback: suspend (List<String>) -> Unit
    ): Pair<Boolean, List<UserSong>> {
        return Pair(false, emptyList())
    }

    override suspend fun syncFavorites(
        user: User,
        onProgress: suspend (Double, String) -> Unit
    ) {
    }

    override suspend fun search(
        query: String,
        count: Int
    ): List<SearchResult> {
        return emptyList()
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

        val command = importCommand + urls
        val (result) = collectImportedFiles(command, maxRetries, 0, aliveCheck, userId, onLiveOutput)
        return result
    }

    @OptIn(ExperimentalAtomicApi::class)
    override suspend fun importFavoriteCollection(
        type: ImportFavType,
        maxRetries: Int,
        aliveCheck: suspend () -> Boolean,
        userId: PlatformUUID?,
        onLiveOutput: suspend (String) -> Unit
    ): ProcessExecutionResult {
        loggingIn.waitForChange(false)

        val command = favImportCommand + parseFavType(favType = type)
        val (result) = collectImportedFiles(command, maxRetries, 0, aliveCheck, userId, onLiveOutput)
        return result
    }

    @OptIn(ExperimentalTime::class)
    override suspend fun login(
        aliveCheck: suspend () -> Boolean,
        onLiveOutput: suspend (String) -> Unit
    ): ProcessExecutionResult {
        loggingIn.waitForChange(false)

        if (credentialManagedRemotely()) {
            val message = "Credentials for $id are managed by the credential server ($credentialName)"
            onLiveOutput(message)
            return ProcessExecutionResult(0, message, "")
        }

        loggingIn.store(true)

        val command = loginCommand
        val startTime = Clock.System.now()
        val response = try {
            executeImporter(command, {
                Clock.System.now().minus(startTime) < 3.minutes && aliveCheck()
            }, workingDirectory) {
                onLiveOutput(it)
                yield()
            }
        } finally {
            loggingIn.store(false)
        }

        return response
    }

    @ExperimentalTime
    override suspend fun authorized(
        aliveCheck: suspend () -> Boolean,
    ): Boolean {
        loggingIn.waitForChange(false)
        loggingIn.store(true)

        val command = loginCommand
        val startTime = Clock.System.now()
        val result = try {
            executeImporter(
                command,
                { Clock.System.now().minus(startTime) < 10.seconds && aliveCheck() },
                workingDirectory
            ) {
                yield()
            }
        } finally {
            loggingIn.store(false)
        }

        return authorizedCheck(result)
    }

    override fun tokenFileExists(): Boolean {
        return true
    }

    internal open suspend fun executeImporter(
        command: Collection<String>,
        aliveCheck: suspend () -> Boolean,
        directory: File? = workingDirectory,
        onLineReceived: suspend (String) -> Unit = {}
    ): ProcessExecutionResult {
        val name = credentialName ?: return tool.runCommand(command, logger, aliveCheck, directory, onLineReceived)
        return credentialMaterializer.withFiles(name, credentialTargets()) {
            tool.runCommand(command, logger, aliveCheck, directory, onLineReceived)
        }
    }
}
