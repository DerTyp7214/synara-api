package dev.dertyp.services.quiz

import dev.dertyp.audio.FfmpegProbe
import dev.dertyp.audio.Transcoder
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.KeyedMutex
import dev.dertyp.core.db.dbQuery
import dev.dertyp.data.*
import dev.dertyp.db.QuizResultTable
import dev.dertyp.db.QuizTable
import dev.dertyp.db.SongArtistTable
import dev.dertyp.db.SongTable
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.AudioAnalysisService
import dev.dertyp.services.ImageService
import dev.dertyp.services.ListeningStatsService
import dev.dertyp.services.ReverseProxyService
import dev.dertyp.services.Service
import dev.dertyp.services.settings.QuizSettings
import dev.dertyp.services.settings.ServerSettingsService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.koin.core.component.inject
import java.io.File
import java.time.DateTimeException
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class QuizService(private val config: ServerConfig) : Service() {
    private val settings by inject<ServerSettingsService>()
    private val reverseProxyService by inject<ReverseProxyService>()
    private val listeningStatsService by inject<ListeningStatsService>()
    private val audioAnalysisService by inject<AudioAnalysisService>()
    private val imageService by inject<ImageService>()
    private val transcoder by inject<Transcoder>()

    private val sessions = QuizSessions()
    private val limiter = QuizRequestLimiter()
    private val userLocks = KeyedMutex<UUID>()
    private val resultLocks = KeyedMutex<UUID>()

    private val questionsSerializer = ListSerializer(StoredQuizQuestion.serializer())
    private val answersSerializer = ListSerializer(QuizAnswer.serializer())
    private val requestJson = Json { ignoreUnknownKeys = true }

    val directory: File get() = File(config.library.quizzes)

    private class SongFile(val file: File, val durationMs: Long)

    private class QuizRow(
        val id: UUID,
        val title: String,
        val displayName: String,
        val createdAt: Long,
        val expiresAt: Long,
        val endedAt: Long?,
        val questionCount: Int,
        val clipSeconds: Int,
        val bundleSize: Long?,
        val keyBytes: ByteArray,
        val questions: String,
        val period: String,
    )

    suspend fun availability(userId: UUID, nowMs: Long = System.currentTimeMillis()): QuizAvailability {
        val maxActive = settings.get(QuizSettings.MAX_ACTIVE_PER_USER)
        val active = activeCount(userId, nowMs)
        val status = when {
            !settings.get(QuizSettings.ENABLED) -> QuizAvailabilityStatus.DISABLED
            linkTarget() == null -> QuizAvailabilityStatus.NO_PROXY
            !reverseProxyService.proxySsl -> QuizAvailabilityStatus.PROXY_NOT_TLS
            active >= maxActive -> QuizAvailabilityStatus.LIMIT_REACHED
            else -> QuizAvailabilityStatus.AVAILABLE
        }
        return QuizAvailability(status, active, maxActive)
    }

    suspend fun estimateQuiz(questionTypes: List<QuizQuestionType>, clipSeconds: Int): QuizEstimate {
        require(clipSeconds in CLIP_SECONDS) { "clipSeconds must be one of $CLIP_SECONDS" }
        val types = QuizQuestionGenerator.ORDER.filter { it in questionTypes }
        if (types.isEmpty()) return QuizEstimate(0, 0)
        val variantCount = settings.get(QuizSettings.VARIANTS_PER_QUESTION)
        val text = "x".repeat(QuizBundle.ESTIMATE_TEXT_LENGTH)
        val clipBytes = clipSeconds * Transcoder.CLIP_KBPS * 1000L / 8 + Transcoder.CLIP_CONTAINER_BYTES
        val clips = mutableListOf<QuizManifestAsset>()
        val covers = mutableListOf<QuizManifestAsset>()
        val questions = types.flatMap { type ->
            val shape = QuizQuestionGenerator.shape(type)
            List(shape.maxQuestions) {
                val variants = List(if (shape.variants) variantCount else 1) {
                    val clip = if (shape.clip) {
                        QuizManifestAsset("clip${clips.size}", 0, clipBytes, QuizBundle.MIME_CLIP).also(clips::add)
                    } else {
                        null
                    }
                    val options = List(shape.options) {
                        val cover = if (shape.covers) {
                            QuizManifestAsset("cover${covers.size}", 0, QuizBundle.COVER_ESTIMATE_BYTES, QuizBundle.MIME_COVER)
                                .also(covers::add)
                        } else {
                            null
                        }
                        QuizManifestOption(text, text, cover?.ref)
                    }
                    QuizManifestVariant(clip?.ref, options, shape.options - 1)
                }
                QuizManifestQuestion(type, text, variants)
            }
        }
        val bytes = QuizBundle.encryptedSize(
            title = "x".repeat(MAX_TITLE),
            displayName = "x".repeat(MAX_DISPLAY_NAME),
            expiresAt = System.currentTimeMillis() + EXPIRY_DAYS.max().days.inWholeMilliseconds,
            clipSeconds = clipSeconds,
            questions = questions,
            assets = clips + covers,
        )
        return QuizEstimate(questions.size, bytes)
    }

    fun createQuiz(userId: UUID, request: CreateQuizRequest): Flow<QuizBuildProgress> = channelFlow {
        val title = request.title.trim()
        val displayName = request.displayName.trim()
        require(title.length in 1..MAX_TITLE) { "title must be 1 to $MAX_TITLE characters" }
        require(displayName.length in 1..MAX_DISPLAY_NAME) { "displayName must be 1 to $MAX_DISPLAY_NAME characters" }
        require(request.clipSeconds in CLIP_SECONDS) { "clipSeconds must be one of $CLIP_SECONDS" }
        require(request.expiryDays in EXPIRY_DAYS) { "expiryDays must be one of $EXPIRY_DAYS" }
        require(request.questionTypes.isNotEmpty()) { "questionTypes must not be empty" }

        requireAvailable(userId)
        send(QuizBuildProgress(QuizBuildStep.PICKING_QUESTIONS))

        val stats = listeningStatsService.statsForPeriod(userId, request.period, request.timezone, STATS_TOP_LIMIT)
        val zone = zoneOf(stats.timezone)
        val songFiles = songFiles((stats.topSongs + stats.discoveries.songs).mapNotNull { it.songId }.distinct())
        val drafts = QuizQuestionGenerator.generate(
            QuizQuestionInput(
                stats = stats,
                types = request.questionTypes.toSet(),
                period = request.period,
                zone = zone,
                playableSongs = songFiles.keys,
                songArtists = songArtists(songFiles.keys),
            ),
            settings.get(QuizSettings.VARIANTS_PER_QUESTION),
        )
        if (drafts.size < QuizQuestionGenerator.MIN_QUESTIONS) throw IllegalStateException(NOT_ENOUGH_LISTENING)

        val clipMs = request.clipSeconds * 1000L
        val clipSongs = drafts.flatMap { it.variants }.mapNotNull { it.clipSongId }.distinct()
        send(QuizBuildProgress(QuizBuildStep.CUTTING_CLIPS, 0, clipSongs.size))
        val clips = LinkedHashMap<UUID, QuizAsset>()
        clipSongs.forEachIndexed { index, songId ->
            cutClip(songId, songFiles.getValue(songId), clipMs)?.let { bytes ->
                clips[songId] = QuizAsset("clip${clips.size}", QuizBundle.MIME_CLIP, bytes)
            }
            send(QuizBuildProgress(QuizBuildStep.CUTTING_CLIPS, index + 1, clipSongs.size))
        }
        val questions = drafts.mapNotNull { question ->
            question.copy(variants = question.variants.filter { !it.clipRequired || it.clipSongId in clips })
                .takeIf { it.variants.isNotEmpty() }
        }
        if (questions.size < QuizQuestionGenerator.MIN_QUESTIONS) throw IllegalStateException(NOT_ENOUGH_LISTENING)
        val covers = loadCovers(
            questions.flatMap { it.variants }.flatMap { variant -> variant.options.mapNotNull { it.coverId } }.distinct()
        )

        send(QuizBuildProgress(QuizBuildStep.ENCRYPTING))
        val createdAt = System.currentTimeMillis()
        val expiresAt = createdAt + request.expiryDays.days.inWholeMilliseconds
        val manifestQuestions = questions.map { question ->
            QuizManifestQuestion(
                type = question.type,
                prompt = question.prompt,
                variants = question.variants.map { variant ->
                    QuizManifestVariant(
                        clip = variant.clipSongId?.let { clips[it]?.ref },
                        options = variant.options.map { option ->
                            QuizManifestOption(option.title, option.artist, option.coverId?.let { covers[it]?.ref })
                        },
                        correct = variant.correct,
                    )
                },
            )
        }
        val plaintext = QuizBundle.plaintext(
            title, displayName, expiresAt, request.clipSeconds, manifestQuestions, clips.values + covers.values
        )
        val stored = questions.map { question ->
            StoredQuizQuestion(
                question.type,
                question.prompt,
                question.variants.map { StoredQuizVariant(it.options.map(::optionLabel), it.correct) },
            )
        }
        val quizId = QuizCrypto.newId()
        val key = QuizCrypto.randomBytes(QuizCrypto.KEY_BYTES)
        val hexId = QuizCrypto.idToHex(quizId)

        val link = userLocks.withLock(userId) {
            requireAvailable(userId)
            val target = linkTarget() ?: throw IllegalStateException(QuizAvailabilityStatus.NO_PROXY.name)
            val size = withContext(Dispatchers.IO) { QuizBundle.write(directory, hexId, plaintext, key) }
            try {
                dbQuery {
                    QuizTable.insert {
                        it[id] = quizId
                        it[user] = userId
                        it[QuizTable.title] = title
                        it[QuizTable.displayName] = displayName
                        it[QuizTable.createdAt] = createdAt
                        it[QuizTable.expiresAt] = expiresAt
                        it[questionCount] = stored.size
                        it[clipSeconds] = request.clipSeconds
                        it[bundleSize] = size
                        it[keyBytes] = key
                        it[QuizTable.questions] = AppJson.encodeToString(questionsSerializer, stored)
                        it[period] = AppJson.encodeToString(StatsPeriod.serializer(), request.period)
                    }
                }
            } catch (e: Throwable) {
                deleteBundle(quizId)
                throw e
            }
            QuizLinks.link(target, quizId, key)
        }
        send(QuizBuildProgress(QuizBuildStep.SAVED, link = link))
    }

    suspend fun listQuizzes(userId: UUID, nowMs: Long = System.currentTimeMillis()): List<QuizSummary> {
        val rows = dbQuery {
            QuizTable.selectAll()
                .where { QuizTable.user eq userId }
                .orderBy(QuizTable.createdAt, SortOrder.DESC)
                .map(::quizRow)
        }
        if (rows.isEmpty()) return emptyList()
        val results = resultLines(rows.map { it.id })
        return rows.map { summary(it, results[it.id].orEmpty(), nowMs) }
    }

    suspend fun getQuizLink(userId: UUID, hexId: String, nowMs: Long = System.currentTimeMillis()): QuizLink? {
        val row = ownedQuiz(userId, hexId) ?: return null
        if (status(row, nowMs) != QuizStatus.ACTIVE) return null
        val target = linkTarget() ?: return null
        return QuizLinks.link(target, row.id, row.keyBytes)
    }

    suspend fun getQuiz(userId: UUID, hexId: String, nowMs: Long = System.currentTimeMillis()): QuizDetails? {
        val row = ownedQuiz(userId, hexId) ?: return null
        val results = dbQuery {
            QuizResultTable.selectAll()
                .where { QuizResultTable.quiz eq row.id }
                .orderBy(QuizResultTable.createdAt, SortOrder.DESC)
                .map { result ->
                    QuizResult(
                        id = result[QuizResultTable.id].value,
                        name = result[QuizResultTable.name],
                        score = result[QuizResultTable.score],
                        rightCount = result[QuizResultTable.rightCount],
                        playedAt = result[QuizResultTable.createdAt],
                        seen = result[QuizResultTable.seen],
                        answers = AppJson.decodeFromString(answersSerializer, result[QuizResultTable.answers]),
                    )
                }
        }
        val lines = results.map { ResultLine(it.name, it.score, it.playedAt, it.seen) }
        return QuizDetails(
            summary = summary(row, lines, nowMs),
            period = AppJson.decodeFromString(StatsPeriod.serializer(), row.period),
            questions = storedQuestions(row).map { question ->
                QuizQuestion(question.type, question.prompt, question.variants.map { QuizQuestionVariant(it.options, it.correct) })
            },
            results = results,
        )
    }

    suspend fun markResultsSeen(userId: UUID, hexId: String): Boolean {
        val row = ownedQuiz(userId, hexId) ?: return false
        dbQuery {
            QuizResultTable.update({ QuizResultTable.quiz eq row.id }) { it[seen] = true }
        }
        return true
    }

    suspend fun endQuiz(userId: UUID, hexId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val row = ownedQuiz(userId, hexId) ?: return false
        if (row.endedAt == null && row.expiresAt > nowMs) {
            dbQuery {
                QuizTable.update({ (QuizTable.id eq row.id) and QuizTable.endedAt.isNull() }) { it[endedAt] = nowMs }
            }
        }
        deleteBundle(row.id)
        clearBundleSizes(listOf(row.id))
        return true
    }

    suspend fun deleteQuiz(userId: UUID, hexId: String): Boolean {
        val row = ownedQuiz(userId, hexId) ?: return false
        dbQuery {
            QuizResultTable.deleteWhere { quiz eq row.id }
            QuizTable.deleteWhere { (id eq row.id) and (user eq userId) }
        }
        deleteBundle(row.id)
        return true
    }

    fun throttle(kind: QuizRequestLimiter.Kind, clientAddress: String): Duration? =
        limiter.tryAcquire(kind, clientAddress)

    suspend fun playableQuiz(hexId: String?, token: String?, nowMs: Long = System.currentTimeMillis()): QuizPlayable? {
        val quizId = QuizCrypto.idFromHex(hexId) ?: return null
        if (token.isNullOrEmpty()) return null
        if (!settings.get(QuizSettings.ENABLED)) return null
        val row = dbQuery {
            QuizTable.selectAll().where { QuizTable.id eq quizId }.singleOrNull()?.let(::quizRow)
        } ?: return null
        if (status(row, nowMs) != QuizStatus.ACTIVE) return null
        if (!QuizCrypto.tokenMatches(row.keyBytes, token)) return null
        return QuizPlayable(row.id, row.clipSeconds, storedQuestions(row))
    }

    suspend fun openBundle(hexId: String?, token: String?, nowMs: Long = System.currentTimeMillis()): QuizBundleAccess? {
        val quiz = playableQuiz(hexId, token, nowMs) ?: return null
        val file = QuizBundle.file(directory, QuizCrypto.idToHex(quiz.id))
        if (!file.isFile) return null
        return QuizBundleAccess(file, sessions.start(quiz.id, nowMs))
    }

    suspend fun submitResult(
        quiz: QuizPlayable,
        sessionId: String?,
        body: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
    ): QuizSubmitOutcome {
        val request = try {
            requestJson.decodeFromString(QuizResultRequest.serializer(), body.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            return QuizSubmitOutcome.Malformed
        }
        val name = request.name.trim()
        val clipMs = quiz.clipSeconds * 1000
        val valid = name.length in 1..MAX_PLAYER_NAME &&
            request.answers.size == quiz.questions.size &&
            request.answers.withIndex().all { (index, answer) ->
                val variants = quiz.questions[index].variants
                answer.variant in variants.indices &&
                    answer.option in -1 until variants[answer.variant].options.size &&
                    answer.ms in 0..clipMs
            }
        if (!valid) return QuizSubmitOutcome.Malformed

        return resultLocks.withLock(quiz.id) {
            val stored = dbQuery { QuizResultTable.selectAll().where { QuizResultTable.quiz eq quiz.id }.count() }
            if (stored >= MAX_RESULTS) return@withLock QuizSubmitOutcome.Full

            val session = sessions.consume(sessionId, quiz.id, nowMs) ?: return@withLock QuizSubmitOutcome.SessionInvalid
            val totalMs = request.answers.sumOf { it.ms.toLong() }
            if (nowMs - session.startedAtMs + TIMING_TOLERANCE_MS < totalMs) return@withLock QuizSubmitOutcome.TooFast

            val rights = request.answers.mapIndexed { index, answer ->
                answer.option >= 0 && answer.option == quiz.questions[index].variants[answer.variant].correct
            }
            val answers = request.answers.mapIndexed { index, answer ->
                QuizAnswer(answer.variant, answer.option, answer.ms.toLong(), QuizBundle.points(rights[index], answer.ms, quiz.clipSeconds))
            }
            val rightCount = rights.count { it }
            val score = answers.sumOf { it.points }
            dbQuery {
                QuizResultTable.insert {
                    it[QuizResultTable.quiz] = quiz.id
                    it[QuizResultTable.name] = name
                    it[QuizResultTable.score] = score
                    it[QuizResultTable.rightCount] = rightCount
                    it[QuizResultTable.answers] = AppJson.encodeToString(answersSerializer, answers)
                    it[createdAt] = nowMs
                    it[seen] = false
                }
            }
            QuizSubmitOutcome.Accepted(QuizResultResponse(score, rightCount, answers.map { it.points }))
        }
    }

    suspend fun removeExpiredBundles(nowMs: Long = System.currentTimeMillis()): Int {
        val ids = dbQuery {
            QuizTable.select(QuizTable.id)
                .where { (QuizTable.expiresAt lessEq nowMs) or QuizTable.endedAt.isNotNull() }
                .map { it[QuizTable.id].value }
        }
        val removed = ids.count { deleteBundle(it) }
        clearBundleSizes(ids)
        return removed
    }

    suspend fun removeOrphanBundles(nowMs: Long = System.currentTimeMillis()): Int {
        val files = directory.listFiles().orEmpty().filter { it.isFile }
        if (files.isEmpty()) return 0
        val known = dbQuery { QuizTable.select(QuizTable.id).map { QuizCrypto.idToHex(it[QuizTable.id].value) }.toSet() }
        val settled = nowMs - ORPHAN_GRACE.inWholeMilliseconds
        return files.count { file ->
            val orphan = when (file.extension) {
                QuizBundle.FILE_EXTENSION -> file.nameWithoutExtension !in known
                TEMP_EXTENSION -> true
                else -> false
            }
            orphan && file.lastModified() < settled && file.delete()
        }
    }

    private suspend fun requireAvailable(userId: UUID) {
        val availability = availability(userId)
        if (availability.status != QuizAvailabilityStatus.AVAILABLE) throw IllegalStateException(availability.status.name)
    }

    private fun linkTarget(): QuizLinkTarget? {
        if (!reverseProxyService.isConnected) return null
        val host = reverseProxyService.proxyHost?.takeIf { it.isNotBlank() } ?: return null
        val port = reverseProxyService.controlPort ?: return null
        val instanceId = reverseProxyService.proxyId?.takeIf { it.isNotBlank() } ?: return null
        return QuizLinkTarget(host, port, reverseProxyService.proxySsl, instanceId)
    }

    private suspend fun activeCount(userId: UUID, nowMs: Long): Int = dbQuery {
        QuizTable.selectAll()
            .where { QuizTable.user eq userId }
            .andWhere { QuizTable.endedAt.isNull() }
            .andWhere { QuizTable.expiresAt greater nowMs }
            .count()
            .toInt()
    }

    private suspend fun ownedQuiz(userId: UUID, hexId: String): QuizRow? {
        val quizId = QuizCrypto.idFromHex(hexId) ?: return null
        return dbQuery {
            QuizTable.selectAll()
                .where { QuizTable.id eq quizId }
                .andWhere { QuizTable.user eq userId }
                .singleOrNull()
                ?.let(::quizRow)
        }
    }

    private fun quizRow(row: ResultRow) = QuizRow(
        id = row[QuizTable.id].value,
        title = row[QuizTable.title],
        displayName = row[QuizTable.displayName],
        createdAt = row[QuizTable.createdAt],
        expiresAt = row[QuizTable.expiresAt],
        endedAt = row[QuizTable.endedAt],
        questionCount = row[QuizTable.questionCount],
        clipSeconds = row[QuizTable.clipSeconds],
        bundleSize = row[QuizTable.bundleSize],
        keyBytes = row[QuizTable.keyBytes],
        questions = row[QuizTable.questions],
        period = row[QuizTable.period],
    )

    private fun storedQuestions(row: QuizRow): List<StoredQuizQuestion> =
        AppJson.decodeFromString(questionsSerializer, row.questions)

    private fun status(row: QuizRow, nowMs: Long): QuizStatus = when {
        row.endedAt != null -> QuizStatus.ENDED
        row.expiresAt <= nowMs -> QuizStatus.EXPIRED
        else -> QuizStatus.ACTIVE
    }

    private class ResultLine(val name: String, val score: Int, val playedAt: Long, val seen: Boolean)

    private suspend fun resultLines(ids: List<UUID>): Map<UUID, List<ResultLine>> = dbQuery {
        QuizResultTable.select(
            QuizResultTable.quiz, QuizResultTable.name, QuizResultTable.score, QuizResultTable.createdAt, QuizResultTable.seen
        )
            .where { QuizResultTable.quiz inList ids }
            .orderBy(QuizResultTable.createdAt, SortOrder.DESC)
            .groupBy(
                { it[QuizResultTable.quiz].value },
                {
                    ResultLine(
                        it[QuizResultTable.name], it[QuizResultTable.score], it[QuizResultTable.createdAt], it[QuizResultTable.seen]
                    )
                },
            )
    }

    private fun summary(row: QuizRow, results: List<ResultLine>, nowMs: Long): QuizSummary {
        val top = results.maxWithOrNull(compareBy<ResultLine> { it.score }.thenByDescending { it.playedAt })
        return QuizSummary(
            id = QuizCrypto.idToHex(row.id),
            title = row.title,
            displayName = row.displayName,
            createdAt = row.createdAt,
            expiresAt = row.expiresAt,
            endedAt = row.endedAt,
            status = status(row, nowMs),
            questionCount = row.questionCount,
            clipSeconds = row.clipSeconds,
            playedCount = results.size,
            topScore = top?.score,
            unseenCount = results.count { !it.seen },
            topScorer = top?.name,
            recentPlayers = results.take(RECENT_PLAYERS).map { it.name },
            latestResult = results.firstOrNull()?.let { QuizResultPreview(it.name, it.score, it.playedAt) },
            bundleSize = row.bundleSize ?: 0,
        )
    }

    private suspend fun clearBundleSizes(ids: List<UUID>) {
        val removed = ids.filterNot { QuizBundle.file(directory, QuizCrypto.idToHex(it)).exists() }
        if (removed.isEmpty()) return
        dbQuery {
            QuizTable.update({ (QuizTable.id inList removed) and QuizTable.bundleSize.isNotNull() }) { it[bundleSize] = null }
        }
    }

    private suspend fun songFiles(songIds: List<UUID>): Map<UUID, SongFile> {
        if (songIds.isEmpty()) return emptyMap()
        val rows = dbQuery {
            SongTable.select(SongTable.id, SongTable.filePath, SongTable.duration)
                .where { SongTable.id inList songIds }
                .associate { it[SongTable.id].value to SongFile(File(it[SongTable.filePath]), it[SongTable.duration]) }
        }
        return withContext(Dispatchers.IO) {
            rows.filterValues { it.file.isFile && it.file.canRead() }
        }
    }

    private suspend fun songArtists(songIds: Set<UUID>): Map<UUID, Set<UUID>> {
        if (songIds.isEmpty()) return emptyMap()
        return dbQuery {
            SongArtistTable.select(SongArtistTable.songId, SongArtistTable.artistId)
                .where { SongArtistTable.songId inList songIds }
                .groupBy({ it[SongArtistTable.songId].value }, { it[SongArtistTable.artistId].value })
                .mapValues { it.value.toSet() }
        }
    }

    private suspend fun cutClip(songId: UUID, song: SongFile, clipMs: Long): ByteArray? = try {
        val durationMs = song.durationMs.takeIf { it > 0 }
            ?: withContext(Dispatchers.IO) { FfmpegProbe.duration(song.file).inWholeMilliseconds }
        val start = QuizClipWindow.startMs(audioAnalysisService.getAudioTimeline(songId), durationMs, clipMs)
        transcoder.transcodeClip(song.file, start, clipMs)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("Could not cut a quiz clip from song $songId: ${e.message}")
        null
    }

    private suspend fun loadCovers(imageIds: List<UUID>): Map<UUID, QuizAsset> {
        val covers = LinkedHashMap<UUID, QuizAsset>()
        imageIds.forEach { imageId ->
            val bytes = try {
                imageService.getImageData(imageId, -1)?.let { imageService.resizeImageBytes(it, COVER_SIZE) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Could not load quiz cover $imageId: ${e.message}")
                null
            }
            if (bytes != null && isJpeg(bytes)) covers[imageId] = QuizAsset("cover${covers.size}", QuizBundle.MIME_COVER, bytes)
        }
        return covers
    }

    private fun deleteBundle(quizId: UUID): Boolean = QuizBundle.file(directory, QuizCrypto.idToHex(quizId)).delete()

    private fun optionLabel(option: QuizDraftOption): String =
        option.artist?.takeIf { it.isNotBlank() }?.let { "${option.title} – $it" } ?: option.title

    private fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

    private fun zoneOf(id: String): ZoneId = try {
        ZoneId.of(id)
    } catch (_: DateTimeException) {
        ZoneOffset.UTC
    }

    companion object {
        const val NOT_ENOUGH_LISTENING = "NOT_ENOUGH_LISTENING"
        const val MAX_TITLE = 100
        const val MAX_DISPLAY_NAME = 50
        const val MAX_PLAYER_NAME = 24
        const val MAX_RESULTS = 200L
        const val STATS_TOP_LIMIT = 50
        const val COVER_SIZE = 300
        const val RECENT_PLAYERS = 3
        const val TIMING_TOLERANCE_MS = 2000L
        const val TEMP_EXTENSION = "tmp"
        val CLIP_SECONDS = setOf(8, 12, 15)
        val EXPIRY_DAYS = setOf(7, 30, 90)
        val ORPHAN_GRACE = 1.hours
    }
}
