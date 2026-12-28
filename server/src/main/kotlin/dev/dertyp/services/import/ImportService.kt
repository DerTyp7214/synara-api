package dev.dertyp.services.import

import dev.dertyp.PrefixedId
import dev.dertyp.core.*
import dev.dertyp.data.User
import dev.dertyp.data.UserSong
import dev.dertyp.getPrefix
import dev.dertyp.core.process.killAll
import dev.dertyp.plugins.IImporter
import dev.dertyp.plugins.IPluginImportService
import dev.dertyp.plugins.JobContext
import dev.dertyp.plugins.JobInfo
import dev.dertyp.plugins.JobStatus
import dev.dertyp.services.jobs.JobService
import dev.dertyp.plugins.PluginManager
import dev.dertyp.services.*
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.LinkResolverService
import dev.dertyp.services.sync.SyncService
import dev.dertyp.stripPrefix
import dev.dertyp.utils.LogParam
import dev.dertyp.utils.parsers.ParserFactory
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.engine.launchOnCancellation
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.milliseconds

class ImportRpcService(
    private val user: User,
    private val call: ApplicationCall,
    private val importService: ImportService,
    private val importerProxy: ImporterProxy,
) : IImportService, KoinComponent {
    private val applicationEnvironment by inject<ApplicationEnvironment>()
    private val linkResolver by inject<LinkResolverService>()
    private val upcomingReleases by inject<UpcomingReleaseImportService>()
    private val syncService by lazy {
        SyncService.getInstance(
            user,
            applicationEnvironment,
            ISyncService.SyncServiceType.tidal
        )
    }

    override fun logs(): Flow<LogLine> = importService.logs()
    override suspend fun currentImport(): ImportQueueEntry? = importService.currentImport(user)
    override suspend fun importQueue(): List<ImportQueueEntry> = importService.importQueue(user)
    override suspend fun finishedImports(): List<FinishedImportQueueEntry> = importService.finishedImports(user)
    override suspend fun syncFavouritesAvailable(): Boolean = importService.syncFavouritesAvailable(call)
    override suspend fun syncFavourites() {
        importService.syncFavourites(call, true).invokeOnCompletion {}
    }

    override suspend fun importIds(@LogParam("size") ids: List<PrefixedId>, type: Type, importer: ImportBackend?) {
        if (importer != null) {
            importService.importIds(
                ids = ids.asFlow(),
                type = type,
                user = user,
                importerId = importer.id,
                callback = {}
            )
        } else {
            val groups = ids.groupBy { it.getPrefix() ?: importerProxy.defaultService.id }

            groups.forEach { (importerId, groupIds) ->
                val finalIds = groupIds.map { it.stripPrefix() }

                importService.importIds(
                    ids = finalIds.asFlow(),
                    type = type,
                    user = user,
                    importerId = importerId,
                    callback = {}
                )
            }
        }
    }

    override suspend fun importUrls(urls: List<String>) {
        importService.logger.info("Processing ${urls.size} import inputs for user ${user.username}")

        val targets = urls.mapNotNull { input ->
            val trimmed = input.trim()
            when (val code = MusicCode.classify(trimmed)) {
                MusicCode.Url -> ImportTarget.Route(input)
                is MusicCode.Isrc -> resolveCode(trimmed, isrc = code.value)
                is MusicCode.Upc -> resolveCode(trimmed, upc = code.value)
            }
        }

        if (targets.isEmpty()) {
            importService.logger.warn("No import inputs could be resolved")
            return
        }

        targets.filterIsInstance<ImportTarget.Ids>().forEach { target ->
            importService.logger.info("Routing ${target.ids.size} items of type ${target.type} to ${target.importerId} (resolved via metadata)")
            importService.importIds(target.ids.asFlow(), target.type, user, target.importerId)
        }

        val routed = targets.filterIsInstance<ImportTarget.Route>().map { it.url }
        if (routed.isEmpty()) return

        val defaultImporter = importerProxy.getImporter(importerProxy.defaultService)
        val urlsToImport = routed.filterNot { url -> importMusicBrainzRelease(url, defaultImporter) }
        if (urlsToImport.isEmpty()) return

        val resolved = urlsToImport.map { it to importerProxy.resolveImporter(it) }
        val groups = resolved.groupBy({ it.second?.first }) { (originalUrl, match) ->
            match?.second ?: originalUrl
        }

        groups.forEach { (importer, groupUrls) ->
            if (importer == null) {
                val remaining = mutableListOf<String>()
                groupUrls.forEach { url ->
                    val upcoming = upcomingReleases.detect(url, defaultImporter)
                    if (upcoming == null) {
                        remaining += url
                        return@forEach
                    }
                    val queued = upcomingReleases.importRelease(upcoming, defaultImporter, user)
                    importService.logger.info(
                        "Queued $queued already released tracks of upcoming release '${upcoming.title}' for ${defaultImporter.id}"
                    )
                }
                if (remaining.isNotEmpty()) {
                    importService.logger.warn("No specific importer found for ${remaining.size} URLs, using default queue")
                    importService.addToQueue(
                        UrlImportQueueEntry(
                            urls = remaining,
                            byUser = user.id
                        )
                    )
                }
            } else {
                importService.logger.info("Routing ${groupUrls.size} URLs to importer: ${importer.id}")
                val parsed = groupUrls.map { it to importer.parseUrl(it) }
                val unparsed = parsed.filter { it.second == null }.map { it.first }
                if (unparsed.isNotEmpty()) {
                    importService.logger.info("Queueing ${unparsed.size} unparsed URLs for ${importer.id}")
                    importService.addToQueue(
                        UrlImportQueueEntry(
                            urls = unparsed.toMutableList(),
                            byUser = user.id,
                            importer = ImportBackend(importer.id)
                        )
                    )
                }

                parsed.mapNotNull { it.second }.groupBy { it.second ?: Type.SONG }.forEach { (type, resultPairs) ->
                    val ids = resultPairs.map { it.first }
                    importService.logger.info("Routing ${ids.size} items of type $type to ${importer.id}")
                    importService.importIds(ids.asFlow(), type, user, importer.id)
                }
            }
        }
    }

    /**
     * A MusicBrainz release URL is mapped onto Tidal tracks by ISRC (released or upcoming), so a release
     * that is blocked in the account's country still imports with its own metadata. True if it was queued.
     */
    private suspend fun importMusicBrainzRelease(url: String, defaultImporter: IImporter): Boolean {
        if (ParserFactory.getParser(url)?.name != "musicbrainz") return false
        val release = upcomingReleases.detect(url, defaultImporter) ?: return false
        val queued = upcomingReleases.importRelease(release, defaultImporter, user)
        importService.logger.info("Queued $queued tracks of MusicBrainz release '${release.title}' for ${defaultImporter.id}")
        return true
    }

    private sealed interface ImportTarget {
        data class Route(val url: String) : ImportTarget
        data class Ids(val importerId: String, val ids: List<String>, val type: Type) : ImportTarget
    }

    private suspend fun resolveCode(original: String, isrc: String? = null, upc: String? = null): ImportTarget? {
        val label = if (isrc != null) "ISRC" else "UPC"

        if (linkResolver.enabled) {
            val resolved = importerProxy.resolveImporterByCode(isrc = isrc, upc = upc)
            if (resolved == null) {
                importService.logger.warn("Link resolver could not resolve $label $original")
                return null
            }
            val (importer, url) = resolved
            val parsed = importer.parseUrl(url)
            return if (parsed != null) ImportTarget.Ids(importer.id, listOf(parsed.first), parsed.second ?: Type.SONG)
            else ImportTarget.Route(url)
        }

        val importer = importerProxy.getImporter(importerProxy.defaultService)
        val metadataType = importer.metadataType
        if (metadataType == null) {
            importService.logger.warn("Default importer ${importer.id} has no metadata service to resolve $label $original")
            return null
        }
        val metadata = call.getMetadataProvider(metadataType)
        if (metadata == null) {
            importService.logger.warn("No metadata provider for ${metadataType.value} to resolve $label $original")
            return null
        }

        val id: String?
        val type: Type
        if (isrc != null) {
            id = metadata.getTrackByIsrc(isrc)?.id
            type = Type.SONG
        } else {
            id = metadata.getAlbumByBarcode(upc!!)?.id
            type = Type.ALBUM
        }

        if (id == null) {
            importService.logger.warn("Default importer ${importer.id} metadata could not resolve $label $original")
            return null
        }

        return ImportTarget.Ids(importer.id, listOf(id), type)
    }

    override suspend fun getImporterForUrl(url: String): ImportBackend? {
        return importerProxy.resolveImporter(url)?.let { ImportBackend(it.first.id) }
    }

    override suspend fun existsByOriginalId(id: PrefixedId, type: Type): Boolean {
        val (importer, actualId) = getImporterAndId(id)

        if (importer == null) return false

        val metadataService = try {
            call.getMetadataProvider(importer.metadataType)
        } catch (_: Exception) {
            null
        } ?: return false

        return when (type) {
            Type.SONG -> metadataService.getTrackById(actualId) != null
            Type.ALBUM -> metadataService.albumExistsById(actualId)
            Type.PLAYLIST -> metadataService.getPlaylistsByIds(listOf(actualId)).firstOrNull() != null
            else -> false
        }
    }

    private fun getImporterAndId(id: PrefixedId): Pair<IImporter?, String> {
        val prefix = id.getPrefix()
        return if (prefix != null) {
            importService.pluginManager.getImporter(prefix) to id.stripPrefix()
        } else {
            importService.pluginManager.getImporter(importerProxy.defaultService.id) to id
        }
    }

    override suspend fun getImportService(): ImportBackend = importerProxy.defaultService
    override suspend fun allImportServices(): List<ImportBackend> = importService.getAllImportServices()
    override suspend fun setImportService(service: ImportBackend) {
        importerProxy.defaultService = service
    }

    override suspend fun getImporterCapabilities(): Map<String, Set<ImporterCapability>> =
        importService.pluginManager.getAllImporters().associate { it.id to it.capabilities }

    override suspend fun setImportCredentials(backend: ImportBackend, credentials: ImporterCredentials) {
        val importer = importService.pluginManager.getImporter(backend.id)
            ?: throw IllegalArgumentException("Unknown importer backend: ${backend.id}")
        require(importer.capabilities.contains(ImporterCapability.CREDENTIALS)) {
            "Importer '${backend.id}' does not support credential injection."
        }
        importer.provideCredentials(credentials)
    }

    override suspend fun importAuthorized(): Boolean = importerProxy.tokenFileExists()

    override fun importLogin() = channelFlow {
        val importer = importerProxy.getImporter(importerProxy.defaultService)
        importer.login(
            aliveCheck = { currentCoroutineContext().isActive },
            onLiveOutput = { log ->
                importer.extractLoginUrl(log)?.let { url ->
                    trySend(url)
                }
                yield()
            }
        )
    }

    override suspend fun tidalSyncAuthorized(): Boolean = syncService.getAccessToken() != null
    override suspend fun getAuthUrl(): String = syncService.buildAuthUrl(call)

    override suspend fun killAllChildProcesses() = killAll()

    override suspend fun search(
        query: String?,
        title: String?,
        artist: String?,
        count: Int
    ): List<ImportSong> {
        return importService.search(call, query, title, artist, count)
    }

    override suspend fun searchAlbums(
        query: String?,
        title: String?,
        artist: String?,
        count: Int
    ): List<ImportAlbum> {
        return importService.searchAlbums(call, query, title, artist, count)
    }
}

@Suppress("unused")
@OptIn(ExperimentalAtomicApi::class)
class ImportService(
    val importerProxy: ImporterProxy,
    val songService: SongService,
    val favSyncService: FavSyncService,
    val imageService: ImageService,
    val pluginManager: PluginManager,
    val jobService: JobService,
    private val queueStore: ImportQueueStore,
    private val userPlaylistService: UserPlaylistService,
) : IPluginImportService, Service() {
    private val maxLogLength: Int = 1000

    private val syncMutex = Mutex()
    private val finishedMutex = Mutex()
    private val queueMutex = Mutex()

    private val syncMap = ConcurrentHashMap<UUID, AtomicBoolean>()

    private val finishedImports: MutableList<FinishedImport> = arrayListOf()

    val queueChanges: Flow<Unit> = jobService.changes

    private val stopped: AtomicBoolean = AtomicBoolean(true)

    private val stopping: AtomicBoolean = AtomicBoolean(false)

    private val internalLog: MutableStateFlow<String?> = MutableStateFlow(null)
    val log = internalLog.asSharedFlow()

    var currentImport: FinishedImportQueueEntry? = null
        private set

    class ImportJob(val info: JobInfo, val entry: ImportQueueEntry)

    private class QueuedImport(val entry: ImportQueueEntry, val completion: ImportCompletion?)

    private class FinishedImport(val finished: FinishedImportQueueEntry, val completion: ImportCompletion?)

    init {
        jobService.pause(JOB_KIND)
    }

    override suspend fun startService() {
        stopping.store(false)
        try {
            restoreQueue()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to restore the import queue", e)
        }
        stopped.store(false)
        jobService.resume(JOB_KIND)
    }

    override suspend fun stopService() {
        stopping.store(true)
        stopped.store(true)
        jobService.pause(JOB_KIND)
        scope.coroutineContext.job.children.toList().joinAll()
    }

    private suspend fun restoreQueue() = queueMutex.withLock {
        val restored = queueStore.load()
            .filter { jobService.get(it.jobId) == null }
            .mapNotNull { stored ->
                if (stored.attempts >= MAX_ATTEMPTS) {
                    logger.warn("Dropping import '${titleOf(stored.entry)}', it was interrupted ${stored.attempts} times")
                    queueStore.delete(stored.jobId)
                    return@mapNotNull null
                }
                val entry = withoutExistingUrls(stored.entry)
                if (entry is UrlImportQueueEntry && entry.urls.isEmpty() && stored.completion == null) {
                    queueStore.delete(stored.jobId)
                    return@mapNotNull null
                }
                stored.jobId to QueuedImport(entry, stored.completion)
            }
        restored.asReversed().forEach { (jobId, import) -> enqueueJob(jobId, import, first = true) }
        if (restored.isNotEmpty()) logger.info("Restored ${restored.size} imports from the last run")
    }

    private suspend fun withoutExistingUrls(entry: ImportQueueEntry): ImportQueueEntry {
        val userId = entry.byUser
        if (entry !is UrlImportQueueEntry || userId == null) return entry
        val existing = songService.byOriginalUrls(entry.urls, userId).filterValues { it != null }.keys
        return entry.copy(urls = entry.urls.filterNot { it in existing }.toMutableList())
    }

    private fun importJobsRaw(): List<JobService.Job> = jobService.jobsOf(JOB_KIND)

    fun importJobs(user: User? = null): List<ImportJob> = importJobsRaw()
        .filter { user == null || user.isAdmin || it.info.user == user.id }
        .mapNotNull { job -> (job.payload as? QueuedImport)?.let { ImportJob(job.info, it.entry) } }

    private fun entriesWith(vararg statuses: JobStatus): List<ImportQueueEntry> =
        importJobs().filter { it.info.status in statuses }.map { it.entry }

    override suspend fun addToQueue(vararg importEntries: ImportQueueEntry) =
        queueImports(importEntries.map { QueuedImport(it, null) })

    suspend fun addToQueue(entry: ImportQueueEntry, completion: ImportCompletion?) =
        queueImports(listOf(QueuedImport(entry, completion)))

    private suspend fun queueImports(imports: List<QueuedImport>) = queueMutex.withLock {
        val queued = entriesWith(JobStatus.PENDING, JobStatus.RUNNING)
        val existingUrls = queued.filterIsInstance<UrlImportQueueEntry>().flatMap { it.urls }.toSet()
        val existingTypes = queued.filterIsInstance<FavouriteImportQueueEntry>().map { it.favoriteType }.toSet()

        val accepted = imports.mapNotNull { import ->
            when (val entry = import.entry) {
                is UrlImportQueueEntry -> {
                    val urls = entry.urls.filterNot { it in existingUrls }
                    if (urls.isEmpty() && import.completion == null) null
                    else QueuedImport(entry.copy(urls = urls.toMutableList()), import.completion)
                }

                is FavouriteImportQueueEntry ->
                    import.takeIf { it.completion != null || entry.favoriteType !in existingTypes }
            }
        }

        logger.info(
            "Adding ${accepted.size} to queue (${
                accepted.sumOf { (it.entry as? UrlImportQueueEntry)?.urls?.size ?: 1 }
            } urls)"
        )

        accepted.forEach { import ->
            val jobId = UUID.randomUUID()
            queueStore.insert(jobId, import.entry, import.completion)
            enqueueJob(jobId, import)
        }
    }

    private fun enqueueJob(jobId: UUID, import: QueuedImport, first: Boolean = false) {
        val entry = import.entry
        jobService.enqueue(
            kind = JOB_KIND,
            title = titleOf(entry),
            user = entry.byUser,
            summary = summaryOf(entry),
            payload = import,
            id = jobId,
            first = first,
            onFinish = {
                if (!stopping.load()) scope.launch { queueStore.delete(jobId) }
            },
        ) {
            queueStore.startAttempt(jobId)
            runImport(import, this)
        }
    }

    private fun titleOf(entry: ImportQueueEntry): String = when (entry) {
        is UrlImportQueueEntry -> entry.urls.firstOrNull() ?: "${entry.ids.size} ${entry.type?.value ?: "items"}"
        is FavouriteImportQueueEntry -> "Favorites (${entry.favoriteType.name})"
    }

    private fun summaryOf(entry: ImportQueueEntry): String = when (entry) {
        is UrlImportQueueEntry -> entry.urls.joinToString(", ")
        is FavouriteImportQueueEntry -> entry.favoriteType.name
    }

    fun queueSize(): Int = entriesWith(JobStatus.PENDING).size

    fun logs(): Flow<LogLine> = flow {
        val oldLogs = currentImport?.logs ?: emptyList()

        val currentImportQueueEntry = currentImport?.importQueueEntry

        emitAll(oldLogs.mapNotNull { line ->
            currentImportQueueEntry?.let { LogLine(it, line) }
        }.asFlow())
        log.collect { line ->
            currentImport?.let {
                emit(LogLine(it.importQueueEntry, line))
            }
        }
    }

    fun currentImport(user: User? = null): ImportQueueEntry? {
        if (user?.isAdmin == true) return currentImport?.importQueueEntry
        return when (user?.id) {
            null, currentImport?.importQueueEntry?.byUser -> currentImport?.importQueueEntry
            else -> null
        }
    }

    suspend fun importQueue(user: User? = null): List<ImportQueueEntry> =
        entriesWith(JobStatus.PENDING).filter { user == null || user.isAdmin || it.byUser == user.id }

    suspend fun finishedImports(user: User? = null): List<FinishedImportQueueEntry> {
        return finishedMutex.withLock {
            finishedImports.map { it.finished }.filter { user == null || user.isAdmin || it.importQueueEntry.byUser == user.id }
        }
    }

    suspend fun clearErrors() {
        finishedMutex.withLock {
            finishedImports.removeIf {
                !it.finished.result.successful()
            }
        }
    }

    suspend fun retryErrors() {
        val errors = finishedMutex.withLock { finishedImports.filter { it.finished.result.failed() } }

        errors.forEach { addToQueue(it.finished.importQueueEntry, it.completion) }

        clearErrors()
    }

    private suspend fun runImport(import: QueuedImport, context: JobContext) {
        val entry = import.entry
        val logs = mutableListOf<String>()
        val running = FinishedImportQueueEntry(
            importQueueEntry = entry,
            result = ProcessExecutionResult.EMPTY,
            logs = logs
        )
        currentImport = running

        val aliveCheck: suspend () -> Boolean = { context.isActive() && !stopped.load() }
        val logUnit: suspend (String) -> Unit = { line ->
            internalLog.emit(line)
            logs.add(line)
            context.log(line)

            logger.debug(line)

            if (logs.size > maxLogLength) logs.removeFirst()
        }

        try {
            val outcome = runCatchingCancellable { importEntry(entry, aliveCheck, logUnit) }
            if (import.completion != null && aliveCheck()) complete(import.completion)

            val result = outcome.getOrThrow()
            running.result = result
            if (result.successful()) entry.callback()

            finishedMutex.withLock {
                finishedImports.add(FinishedImport(running, import.completion))
                if (finishedImports.count { it.finished.result.successful() } > 100) finishedImports.removeIf {
                    it.finished.result.successful()
                }
            }

            if (result.failed()) {
                throw IllegalStateException(result.error.ifBlank { "Import failed (exit ${result.exitCode})" })
            }
        } finally {
            currentImport = null
        }
    }

    private suspend fun importEntry(
        entry: ImportQueueEntry,
        aliveCheck: suspend () -> Boolean,
        onLiveOutput: suspend (String) -> Unit,
    ): ProcessExecutionResult = try {
        when (entry) {
            is UrlImportQueueEntry -> if (entry.urls.isEmpty()) ProcessExecutionResult(0, "", "")
            else importerProxy.importContent(
                urls = entry.urls,
                maxRetries = entry.maxRetries,
                aliveCheck = aliveCheck,
                userId = entry.byUser,
                service = entry.importer,
                metadata = entry.metadata,
                onLiveOutput = onLiveOutput
            )

            is FavouriteImportQueueEntry -> importerProxy.importFavoriteCollection(
                type = entry.favoriteType,
                maxRetries = entry.maxRetries,
                aliveCheck = aliveCheck,
                userId = entry.byUser,
                service = entry.importer ?: importerProxy.defaultService,
                onLiveOutput = onLiveOutput
            )
        }
    } finally {
        internalLog.emit(null)
    }

    private suspend fun complete(completion: ImportCompletion) {
        when (completion) {
            is ImportCompletion.AddToPlaylist -> {
                val playlist = userPlaylistService.byId(completion.playlistId) ?: return
                val songs = songService.byOriginalUrls(completion.slots.map { it.url }, playlist.creator)
                val songIds = completion.slots.mapNotNull { slot -> songs[slot.url]?.let { slot.addedAt to it.id } }
                if (songIds.isNotEmpty()) userPlaylistService.addToPlaylist(playlist.id, songIds)
            }

            is ImportCompletion.LikeSongs -> {
                val songs = songService.byOriginalUrls(completion.songs.map { it.url }, completion.userId)
                completion.songs.forEach { liked ->
                    val song = songs[liked.url]?.takeUnless { it.isFavourite == true } ?: return@forEach
                    songService.setLikedReturning(
                        song.id,
                        completion.userId,
                        true,
                        liked.likedAt?.let(Instant::ofEpochMilli)
                    )
                }
            }
        }
    }

    fun getAllImportServices(): List<ImportBackend> =
        pluginManager.getAllImporters().filter { it.enabled }.map { ImportBackend(it.id) }

    suspend fun syncFavouritesAvailable(call: ApplicationCall): Boolean {
        val user = call.getUser() ?: throw IllegalStateException("No user")
        return !(syncMap[user.id]?.load() ?: false)
    }

    suspend fun importIds(
        ids: Flow<String>,
        type: Type,
        user: User,
        importerId: String? = null,
        callback: suspend (List<String>) -> Unit = {}
    ): Pair<Boolean, List<UserSong>> {
        var contentToImport = false
        val allResultSongs = mutableListOf<UserSong>()

        ids.toList().chunked(250).forEach { idChunk ->
            val im = try {
                importerProxy.getImporter(ImportBackend(importerId ?: importerProxy.defaultService.id))
            } catch (_: Exception) {
                null
            }

            if (im != null && im.enabled) {
                val result = im.importIds(idChunk, type, user, callback)
                if (result.first) contentToImport = true
                allResultSongs.addAll(result.second)
            }
        }
        return Pair(contentToImport, allResultSongs)
    }

    @OptIn(ExperimentalCoroutinesApi::class, InternalAPI::class)
    suspend fun syncFavourites(call: ApplicationCall, ignoreService: Boolean = false): CompletableJob {
        val user = call.getUser() ?: throw IllegalStateException("No user")
        if (!ignoreService && call.parameters["service"] != ISyncService.SyncServiceType.tidal.name) throw IllegalStateException(
            "Only tidal"
        )
        val service = if (ignoreService) SyncService.getInstance(
            user,
            call.application.environment,
            ISyncService.SyncServiceType.tidal
        ) else SyncService.getInstance(call, user.username)

        if (service.getAccessToken() == null) throw IllegalStateException("Tidal not authenticated")

        syncMutex.withLock {
            if (!syncMap.computeIfAbsent(user.id) { AtomicBoolean(false) }.compareAndSet(
                    expectedValue = false,
                    newValue = true
                )
            ) throw IllegalStateException("Sync service has already been started")
        }

        val handle = Job()
        jobService.enqueue(FAVOURITES_KIND, "Favorites sync", user.id, user.username) {
            try {
                val latestFavSync = favSyncService.getLatestFavSync(user, ISyncService.SyncServiceType.tidal)

                val songs = service.getLikedSongs { songs ->
                    latestFavSync == null || songs.none { it.addedAt < latestFavSync.syncedAt }
                }
                    .filter { song -> latestFavSync == null || song.addedAt > latestFavSync.syncedAt }
                    .toList()
                    .associateBy { "https://tidal.com/track/${it.id}" }

                val tidalImporter =
                    pluginManager.getAllImporters().find { it.id == "tidal" } ?: pluginManager.getAllImporters()
                        .find { it.canHandle("https://tidal.com") }
                val importer = importerProxy.getImporter(tidalImporter?.let { ImportBackend(it.id) } ?: importerProxy.defaultService)
                val existing = songService.byOriginalUrls(songs.keys, user.id)

                if (importer.enabled) {
                    songs.filterKeys { existing[it] == null }.entries.chunked(FAVOURITES_CHUNK_SIZE).forEach { chunk ->
                        addToQueue(
                            UrlImportQueueEntry(
                                urls = chunk.map { it.key }.toMutableList(),
                                ids = chunk.map { it.value.id },
                                byUser = user.id,
                                type = Type.SONG,
                                importer = ImportBackend(importer.id)
                            ),
                            ImportCompletion.LikeSongs(
                                user.id,
                                chunk.map { (url, song) -> ImportCompletion.LikeSongs.LikedUrl(url, song.addedAt.time) }
                            )
                        )
                    }
                }

                logger.info("[${user.username}] Liking existing songs")

                for (song in existing.values.filterNotNull().distinctBy { it.id }) {
                    songService.setLikedReturning(song.id, user.id, true)
                }

                syncMutex.withLock {
                    syncMap[user.id]?.store(false)
                }

                favSyncService.insertFavSync(user, ISyncService.SyncServiceType.tidal, Date.from(Instant.now()))

                logger.info("[${user.username}] Sync favourite songs finished.")
            } finally {
                syncMutex.withLock {
                    syncMap[user.id]?.store(false)
                }
                handle.complete()
            }
        }
        return handle
    }

    suspend fun search(
        call: ApplicationCall,
        query: String?,
        title: String?,
        artist: String?,
        count: Int
    ): List<ImportSong> {
        val metadataService = call.getMetadataProvider(IMetadataService.MetadataType.tidal)
            ?: throw IllegalStateException("Tidal metadata service not available")

        val searchResults = if (query != null) {
            metadataService.search(query, count)
        } else if (title != null && artist != null) {
            metadataService.search("$title - $artist", count)
        } else if (title != null) {
            metadataService.search(title, count)
        } else {
            emptyList()
        }

        return searchResults.map {
            ImportSong(
                id = it.id,
                title = it.title,
                artists = it.artists,
                cover = it.images.associate { image -> image.width to image.url },
                explicit = it.explicit,
            )
        }
    }

    suspend fun searchAlbums(
        call: ApplicationCall,
        query: String?,
        title: String?,
        artist: String?,
        count: Int
    ): List<ImportAlbum> {
        val metadataService = call.getMetadataProvider(IMetadataService.MetadataType.tidal)
            ?: throw IllegalStateException("Tidal metadata service not available")

        val searchQuery = when {
            query != null -> query
            title != null && artist != null -> "$title - $artist"
            title != null -> title
            else -> return emptyList()
        }

        return metadataService.searchAlbums(searchQuery, count).take(count).map {
            ImportAlbum(
                id = it.id,
                title = it.title,
                artists = it.artists,
                cover = it.images.associate { image -> image.width to image.url },
                releaseDate = it.releaseDate,
                trackCount = it.trackCount.takeIf { tracks -> tracks > 0 },
                explicit = it.explicit,
                albumType = it.albumType,
                upc = it.barcode,
            )
        }
    }

    companion object {
        const val JOB_KIND = "import"
        const val FAVOURITES_KIND = "favourites"
        const val MAX_ATTEMPTS = 3
        private const val FAVOURITES_CHUNK_SIZE = 20
    }
}
