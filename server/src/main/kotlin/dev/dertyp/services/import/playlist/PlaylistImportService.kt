package dev.dertyp.services.import.playlist

import dev.dertyp.data.InsertablePlaylist
import dev.dertyp.plugins.JobContext
import dev.dertyp.plugins.JobStatus
import dev.dertyp.services.Service
import dev.dertyp.services.SongService
import dev.dertyp.services.UserPlaylistService
import dev.dertyp.services.import.ImportBackend
import dev.dertyp.services.import.ImportCompletion
import dev.dertyp.services.import.ImportService
import dev.dertyp.services.import.Type
import dev.dertyp.services.import.UrlImportQueueEntry
import dev.dertyp.services.import.playlist.PlaylistImportException.Reason
import dev.dertyp.services.jobs.JobService
import dev.dertyp.services.youtube.YoutubeMusicPlaylistResult
import dev.dertyp.services.youtube.YoutubeMusicPlaylistService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class PlaylistImportService(
    private val store: PlaylistImportStore,
    private val reader: YoutubeMusicPlaylistService,
    private val matcher: PlaylistTrackMatcher,
    private val songService: SongService,
    private val userPlaylistService: UserPlaylistService,
    private val importService: ImportService,
    private val jobService: JobService,
) : Service() {
    private class Change(val importId: UUID, val user: UUID, val progress: Boolean)

    private val changeFlow =
        MutableSharedFlow<Change>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val submitting: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var stopping = false

    /** Upper bound for matching one track, see [MATCH_TIMEOUT]. Tests shorten it. */
    internal var matchTimeout: Duration = MATCH_TIMEOUT

    override suspend fun startService() {
        stopping = false
        store.withStatus(PlaylistImportStatus.SUBMITTING)
            .filter { it.id !in submitting }
            .forEach { reopen(it.id, it.playlistId) }
        val running = matchingJobs().map { it.payload }
        store.withStatus(PlaylistImportStatus.MATCHING).filter { it.id !in running }.forEach(::enqueue)
        jobService.resume(JOB_KIND)
    }

    override suspend fun stopService() {
        stopping = true
        jobService.pause(JOB_KIND)
        matchingJobs().forEach { jobService.cancel(it.id) }
        scope.coroutineContext.job.children.toList().joinAll()
    }

    suspend fun create(user: UUID, link: String): UUID {
        val playlistId = reader.playlistId(link) ?: throw PlaylistImportException(Reason.INVALID_LINK)
        val expiredBefore = System.currentTimeMillis() - RETENTION.inWholeMilliseconds
        val id = store.create(user, "$PLAYLIST_URL$playlistId", expiredBefore)
        store.load(id)?.let(::enqueue)
        changed(id, user)
        return id
    }

    /** The playlist link inside [text] (a bare link or shared text containing one), or null when there is none. */
    fun playlistLink(text: String): String? = reader.playlistLink(text)

    suspend fun find(user: UUID, id: UUID): PlaylistImport? = store.load(id, user)

    suspend fun recent(user: UUID): List<PlaylistImport> = store.recent(user, RECENT_LIMIT)

    suspend fun track(user: UUID, trackId: UUID): PlaylistImportTrack? = store.track(trackId, user)

    suspend fun awaitRead(user: UUID, id: UUID, timeout: Duration): PlaylistImport? = withTimeoutOrNull(timeout) {
        changeFlow
            .onSubscription { emit(Change(id, user, progress = false)) }
            .filter { it.importId == id }
            .map { find(user, id) }
            .first { it == null || it.status != PlaylistImportStatus.MATCHING || it.tracks.isNotEmpty() }
    }

    fun changes(user: UUID, id: UUID): Flow<Unit> = changes { it.user == user && it.importId == id }

    fun changes(user: UUID): Flow<Unit> = changes { it.user == user }

    @OptIn(FlowPreview::class)
    private fun changes(relevant: (Change) -> Boolean): Flow<Unit> = merge(
        changeFlow.filter { relevant(it) && !it.progress }.map { },
        merge(
            changeFlow.filter { relevant(it) && it.progress }.map { },
            importService.queueChanges,
        ).sample(UPDATE_INTERVAL),
    )

    private fun changed(id: UUID, user: UUID, progress: Boolean = false) {
        changeFlow.tryEmit(Change(id, user, progress))
    }

    fun importSources(): List<PlaylistMatchSource> = matcher.importSources()

    fun videoImportable(track: PlaylistImportTrack): Boolean = matcher.videoCandidate(track.source) != null

    suspend fun confirm(user: UUID, trackId: UUID) {
        val track = ownTrack(user, trackId)
        val best = track.candidates.firstOrNull() ?: throw PlaylistImportException(Reason.CANDIDATE_NOT_FOUND)
        decide(user, track, PlaylistImportTrackState.CONFIRMED, best)
    }

    suspend fun choose(user: UUID, trackId: UUID, candidateId: String) {
        val track = ownTrack(user, trackId)
        val candidate = try {
            matcher.candidateById(candidateId, track.source, user)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Looking up $candidateId failed: ${e.message}")
            throw PlaylistImportException(Reason.SOURCE_UNAVAILABLE, e)
        } ?: throw PlaylistImportException(Reason.CANDIDATE_NOT_FOUND)
        val candidates = if (candidate.source == PlaylistMatchSource.YOUTUBE) track.candidates
        else (track.candidates + candidate).distinctBy { it.id }
        decide(user, track, PlaylistImportTrackState.CONFIRMED, candidate, candidates)
    }

    suspend fun skip(user: UUID, trackId: UUID) =
        decide(user, ownTrack(user, trackId), PlaylistImportTrackState.SKIPPED, null)

    private suspend fun decide(
        user: UUID,
        track: PlaylistImportTrack,
        state: PlaylistImportTrackState,
        chosen: PlaylistMatchCandidate?,
        candidates: List<PlaylistMatchCandidate> = track.candidates,
    ) {
        if (!store.decide(track, state, chosen, candidates)) throw PlaylistImportException(Reason.NOT_EDITABLE)
        changed(track.importId, user)
    }

    suspend fun searchCandidates(user: UUID, trackId: UUID, query: String): List<PlaylistMatchCandidate> =
        matcher.search(query, ownTrack(user, trackId).source, user).candidates

    suspend fun retry(user: UUID, id: UUID) {
        val draft = ownImport(user, id)
        val restarted = when (draft.status) {
            PlaylistImportStatus.FAILED ->
                store.move(id, PlaylistImportStatus.FAILED, PlaylistImportStatus.MATCHING) { it[failure] = null }

            PlaylistImportStatus.REVIEW -> store.move(id, PlaylistImportStatus.REVIEW, PlaylistImportStatus.MATCHING) {
                it[libraryOnly] = false
            }.also { moved -> if (moved) store.forgetMatches(repeatable(draft).map { it.id }, PlaylistImportTrackState.PENDING) }

            else -> false
        }
        if (!restarted) throw PlaylistImportException(Reason.NOT_EDITABLE)
        enqueue(draft)
        changed(id, user)
    }

    fun repeatable(draft: PlaylistImport): List<PlaylistImportTrack> = draft.tracks.filter {
        val undecided = it.state == PlaylistImportTrackState.UNCERTAIN || it.state == PlaylistImportTrackState.NONE
        (undecided && (draft.libraryOnly || it.failedSources.isNotEmpty())) ||
            (it.state == PlaylistImportTrackState.CLEAR && it.failedSources.isNotEmpty())
    }

    suspend fun discard(user: UUID, id: UUID) {
        val draft = ownImport(user, id)
        if (draft.status == PlaylistImportStatus.SUBMITTING) throw PlaylistImportException(Reason.NOT_EDITABLE)
        // Stop the matching job first so it does not keep writing while the rows go away. Whatever
        // it still writes afterwards (saveMatch, move, fail on finish) only updates rows by id and
        // touches nothing once they are deleted.
        matchingJobs().filter { it.payload == id }.forEach { jobService.cancel(it.id) }
        if (!store.delete(id, user)) throw PlaylistImportException(Reason.NOT_EDITABLE)
        changed(id, user)
    }

    suspend fun submit(user: UUID, id: UUID, name: String): UUID = withContext(NonCancellable) {
        val title = name.trim().ifEmpty { throw PlaylistImportException(Reason.NAME_MISSING) }
        val draft = ownImport(user, id)
        if (draft.status == PlaylistImportStatus.REVIEW && draft.included.isEmpty()) {
            throw PlaylistImportException(Reason.NOTHING_TO_IMPORT)
        }
        if (!submitting.add(id)) throw PlaylistImportException(Reason.NOT_EDITABLE)
        try {
            if (!store.move(id, PlaylistImportStatus.REVIEW, PlaylistImportStatus.SUBMITTING)) {
                throw PlaylistImportException(Reason.NOT_EDITABLE)
            }
            changed(id, user)
            createPlaylist(ownImport(user, id), title)
        } finally {
            submitting -= id
            changed(id, user)
        }
    }

    private suspend fun createPlaylist(draft: PlaylistImport, title: String): UUID {
        var playlistId: UUID? = null
        try {
            val included = withoutMissingSongs(draft)
            if (included.isEmpty()) throw PlaylistImportException(Reason.NOTHING_TO_IMPORT)
            val existing = songService.byOriginalUrls(included.mapNotNull { it.chosen?.url }, draft.user)
            val songIds = included.associateWith { track -> track.chosen?.let { it.songId ?: existing[it.url]?.id } }

            val created = userPlaylistService.getOrAddPlaylist(
                draft.user,
                null,
                InsertablePlaylist(title, description = draft.description.orEmpty(), origin = draft.sourceUrl),
            )
            playlistId = created
            store.setPlaylist(draft.id, created, title)

            val base = System.currentTimeMillis()
            val available = songIds.mapNotNull { (track, songId) -> songId?.let { base + track.position to it } }
            if (available.isNotEmpty()) userPlaylistService.addToPlaylist(created, available)
            queueMissing(draft.user, created, base, songIds.filterValues { it == null }.keys)

            store.move(draft.id, PlaylistImportStatus.SUBMITTING, PlaylistImportStatus.IMPORTED)
            return created
        } catch (e: Exception) {
            reopen(draft.id, playlistId)
            if (e is PlaylistImportException) throw e
            logger.error("Importing playlist ${draft.id} failed", e)
            throw PlaylistImportException(Reason.SUBMIT_FAILED, e)
        }
    }

    private suspend fun withoutMissingSongs(draft: PlaylistImport): List<PlaylistImportTrack> {
        val picked = draft.included.filter { it.chosen?.songId != null }
        val found = songService.byIds(picked.mapNotNull { it.chosen?.songId }.distinct(), draft.user).map { it.id }.toSet()
        val missing = picked.filter { it.chosen?.songId !in found }
        if (missing.isNotEmpty()) store.forgetMatches(missing.map { it.id }, PlaylistImportTrackState.NONE)
        return draft.included - missing.toSet()
    }

    private suspend fun queueMissing(user: UUID, playlistId: UUID, base: Long, tracks: Collection<PlaylistImportTrack>) {
        val byUrl = tracks.groupBy { it.chosen?.url }
        val candidates = tracks.mapNotNull { it.chosen }.filter { it.url != null }.distinctBy { it.url }
        candidates.groupBy { it.importerId }.forEach { (importerId, ofImporter) ->
            ofImporter.chunked(QUEUE_CHUNK_SIZE).forEach { chunk ->
                val urls = chunk.mapNotNull { it.url }
                importService.addToQueue(
                    UrlImportQueueEntry(
                        urls = urls.toMutableList(),
                        ids = chunk.map { it.sourceId },
                        byUser = user,
                        type = Type.SONG,
                        importer = importerId?.let(::ImportBackend),
                    ),
                    ImportCompletion.AddToPlaylist(
                        playlistId,
                        urls.flatMap { url ->
                            byUrl.getValue(url).map { ImportCompletion.AddToPlaylist.Slot(url, base + it.position) }
                        },
                    ),
                )
            }
        }
    }

    private suspend fun reopen(id: UUID, playlistId: UUID?) {
        try {
            store.move(id, PlaylistImportStatus.SUBMITTING, PlaylistImportStatus.REVIEW) { it[playlist] = null }
            if (playlistId != null) userPlaylistService.delete(playlistId)
        } catch (e: Exception) {
            logger.error("Taking back the submit of playlist import $id failed", e)
        }
    }

    suspend fun progress(draft: PlaylistImport): PlaylistImportProgress {
        val external = draft.included.filter { it.chosen?.songId == null }
        val urls = external.mapNotNull { it.chosen?.url }
        val queued = importService.importJobs()
            .filter { it.info.status == JobStatus.PENDING || it.info.status == JobStatus.RUNNING }
            .flatMap { (it.entry as? UrlImportQueueEntry)?.urls.orEmpty() }
            .toSet()
        val library = songService.byOriginalUrls(urls, draft.user)
        val (arrived, open) = external.partition { library[it.chosen?.url] != null }
        val (waiting, failed) = open.partition { it.chosen?.url in queued }
        return PlaylistImportProgress(arrived, waiting, failed)
    }

    private suspend fun ownImport(user: UUID, id: UUID): PlaylistImport =
        store.load(id, user) ?: throw PlaylistImportException(Reason.NOT_FOUND)

    private suspend fun ownTrack(user: UUID, trackId: UUID): PlaylistImportTrack =
        store.track(trackId, user) ?: throw PlaylistImportException(Reason.NOT_FOUND)

    private fun matchingJobs(): List<JobService.Job> = jobService.jobsOf(JOB_KIND)
        .filter { it.info.status == JobStatus.PENDING || it.info.status == JobStatus.RUNNING }

    private fun enqueue(draft: PlaylistImport) {
        jobService.enqueue(
            kind = JOB_KIND,
            title = draft.name ?: draft.sourceUrl,
            user = draft.user,
            summary = draft.sourceUrl,
            payload = draft.id,
            onFinish = { status ->
                if (status != JobStatus.SUCCEEDED && !stopping) scope.launch {
                    fail(draft.id, draft.user, PlaylistImportFailure.ERROR)
                }
            },
        ) { match(draft.id, this) }
    }

    private suspend fun fail(id: UUID, user: UUID, reason: PlaylistImportFailure) {
        store.move(id, PlaylistImportStatus.MATCHING, PlaylistImportStatus.FAILED) { it[failure] = reason }
        changed(id, user)
    }

    private suspend fun match(id: UUID, context: JobContext) {
        val draft = readTracks(id) ?: return
        if (matcher.importSources().isEmpty()) store.setLibraryOnly(id)
        val open = draft.tracks.filter { it.state == PlaylistImportTrackState.PENDING }
        open.forEachIndexed { index, track ->
            store.saveMatch(track.id, matchWithin(track, draft.user))
            context.progress((draft.tracks.size - open.size + index + 1.0) / draft.tracks.size, null)
            changed(id, draft.user, progress = true)
        }
        store.move(id, PlaylistImportStatus.MATCHING, PlaylistImportStatus.REVIEW)
        changed(id, draft.user)
    }

    /**
     * A track whose lookup never returns must not stall the rest of the import: after [matchTimeout]
     * it is saved without candidates and with its sources marked as failed, so the review page lists
     * it under the lookups to repeat and "search again" matches it anew.
     */
    private suspend fun matchWithin(track: PlaylistImportTrack, user: UUID): PlaylistTrackMatch =
        withTimeoutOrNull(matchTimeout) { matcher.match(track.source, user) } ?: run {
            logger.warn("Matching \"${track.source.title}\" (${track.id}) took longer than $matchTimeout, leaving it unmatched")
            PlaylistTrackMatch(
                rating = PlaylistMatchRating.NONE,
                failedSources = matcher.importSources().ifEmpty { listOf(PlaylistMatchSource.LIBRARY) },
            )
        }

    private suspend fun readTracks(id: UUID): PlaylistImport? {
        val draft = store.load(id)?.takeIf { it.status == PlaylistImportStatus.MATCHING } ?: return null
        if (draft.tracks.isNotEmpty()) return draft
        val playlistId = reader.playlistId(draft.sourceUrl) ?: throw PlaylistImportException(Reason.INVALID_LINK)
        val failure = when (val result = reader.fetch(playlistId)) {
            is YoutubeMusicPlaylistResult.Found -> {
                store.saveSource(id, result.playlist)
                if (result.playlist.tracks.isEmpty()) PlaylistImportFailure.EMPTY else null
            }

            is YoutubeMusicPlaylistResult.NotFound -> PlaylistImportFailure.NOT_FOUND
            is YoutubeMusicPlaylistResult.Unavailable -> PlaylistImportFailure.UNAVAILABLE
        }
        if (failure != null) {
            fail(id, draft.user, failure)
            return null
        }
        changed(id, draft.user)
        return store.load(id)
    }

    companion object {
        const val JOB_KIND = "playlistImport"
        private const val PLAYLIST_URL = "https://music.youtube.com/playlist?list="
        private const val QUEUE_CHUNK_SIZE = 20
        private const val RECENT_LIMIT = 20
        private val RETENTION = 30.days
        private val UPDATE_INTERVAL = 1.seconds

        /**
         * Upper bound for matching one track. Each external source may legitimately back off for a
         * while (Tidal honours Retry-After up to 2 minutes per attempt, the HTTP queue retries a 429
         * twice more), so this only catches lookups that hang.
         */
        internal val MATCH_TIMEOUT = 10.minutes
    }
}
