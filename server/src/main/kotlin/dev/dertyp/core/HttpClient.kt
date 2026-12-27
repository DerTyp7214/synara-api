package dev.dertyp.core

import dev.dertyp.ApiClient
import dev.dertyp.services.Service
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.fromHttpToGmtDate
import io.ktor.http.isSuccess
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

enum class HttpClientPriority {
    HIGH, NORMAL, LOW
}

suspend inline fun <reified T> HttpClient.safeGet(url: String): T? = try {
    val response = get(url)
    if (response.status.isSuccess()) response.body<T>() else null
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

suspend fun HttpClient.safeGetImage(url: String): ByteArray? =
    safeGet<ByteArray>(url)?.takeIf { it.isImage() }

suspend inline fun <reified T> HttpClientQueueService.queuedGet(
    urlString: String,
    priority: HttpClientPriority = HttpClientPriority.NORMAL,
    noinline block: suspend HttpRequestBuilder.() -> Unit = {}
): T = enqueue(urlString, priority, block).body<T>()

suspend inline fun <reified T> HttpClientQueueService.safeQueuedGet(
    urlString: String,
    priority: HttpClientPriority = HttpClientPriority.NORMAL,
    noinline block: suspend HttpRequestBuilder.() -> Unit = {}
): T? = try {
    val response = enqueue(urlString, priority, block)
    if (response.status.isSuccess()) response.body<T>() else null
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

suspend inline fun <reified T> HttpClientQueueService.queuedPost(
    urlString: String,
    priority: HttpClientPriority = HttpClientPriority.NORMAL,
    noinline block: suspend HttpRequestBuilder.() -> Unit = {}
): T = enqueueRequest(urlString, priority, HttpMethod.Post, block = block).body<T>()

suspend inline fun <reified T> HttpClientQueueService.safeQueuedPost(
    urlString: String,
    priority: HttpClientPriority = HttpClientPriority.NORMAL,
    noinline block: suspend HttpRequestBuilder.() -> Unit = {}
): T? = try {
    val response = enqueueRequest(urlString, priority, HttpMethod.Post, block = block)
    if (response.status.isSuccess()) response.body<T>() else null
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

suspend fun HttpClientQueueService.safeQueuedGetImage(
    urlString: String,
    priority: HttpClientPriority = HttpClientPriority.NORMAL,
    block: suspend HttpRequestBuilder.() -> Unit = {}
): ByteArray? = safeQueuedGet<ByteArray>(urlString, priority, block)?.takeIf { it.isImage() }

@OptIn(ExperimentalAtomicApi::class, ExperimentalTime::class)
class HttpClientQueueService : Service() {
    /**
     * Requests of one host, served one at a time by the host's worker in priority order.
     * Callers only add their request and await its result, so a cancelled caller can never
     * leave another caller's request half done or unpolled.
     */
    private class HostQueue {
        val requests = PriorityBlockingQueue<QueuedRequest>()
        val wakeUp = Channel<Unit>(Channel.CONFLATED)
    }

    private val hostQueues = ConcurrentHashMap<String, HostQueue>()
    private val hostLastRequest = ConcurrentHashMap<String, Instant>()
    private val hostMinIntervals = ConcurrentHashMap<String, Duration>()

    fun setMinInterval(host: String, interval: Duration) {
        hostMinIntervals[host] = interval
    }

    /**
     * Host-wide pause after a 503/429 response: the response's Retry-After if it has one,
     * otherwise [initial] doubling per consecutive such response up to [max]. Resets on the
     * first other response.
     */
    private class BackoffState(val failures: Int, val pause: Duration, val until: Instant)

    private val hostBackoffs = ConcurrentHashMap<String, BackoffState>()

    @Volatile
    private var backoffInitial = DEFAULT_BACKOFF_INITIAL

    @Volatile
    private var backoffMax = DEFAULT_BACKOFF_MAX

    fun setBackoff(initial: Duration, max: Duration) {
        require(initial.isPositive() && max >= initial) { "invalid backoff range" }
        backoffInitial = initial
        backoffMax = max
    }

    /** Updates the host's backoff from the final [response] of a paced request. */
    private fun updateBackoff(host: String, response: HttpResponse) {
        val status = response.status.value
        if (status != 503 && status != 429) {
            if (hostBackoffs.remove(host) != null) logger.info("Host $host recovered (HTTP $status), backoff cleared")
            return
        }
        val previous = hostBackoffs[host]
        val retryAfter = retryAfter(response)
        // An explicit Retry-After is the host's own answer and is used as is (only capped at the
        // maximum); the exponential backoff covers 503/429 without one.
        val failures = if (retryAfter != null) previous?.failures ?: 0 else (previous?.failures ?: 0) + 1
        val pause = retryAfter?.let { minOf(it, backoffMax) }
            ?: minOf(backoffMax, backoffInitial * (1L shl (failures - 1).coerceAtMost(30)).toDouble())
        hostBackoffs[host] = BackoffState(failures, pause, Clock.System.now() + pause)
        if (previous == null) logger.warn("Host $host answered HTTP $status, backing off for $pause")
        else logger.debug("Host $host still answers HTTP $status, backing off for $pause")
    }

    private data class RateLimitState(
        val limit: Int,
        val remaining: Int,
        val resetIn: Int,
        val updatedAt: Instant
    )

    private val hostRateLimits = ConcurrentHashMap<String, RateLimitState>()

    private val stopped = AtomicBoolean(false)

    // Own scope instead of Service.scope: that one cannot be used again after stopService,
    // while the queue is started again after a stop (and is used in tests without startService).
    @Volatile
    private var workers = newWorkerScope()

    private fun newWorkerScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
        logger.error("HTTP queue worker failed", e)
    })

    @Volatile
    private var noRedirectClient: Pair<HttpClient, HttpClient>? = null

    private fun clientFor(followRedirects: Boolean): HttpClient {
        val base = ApiClient.instance
        if (followRedirects) return base
        noRedirectClient?.takeIf { it.first === base }?.let { return it.second }
        return base.config { this.followRedirects = false }.also { noRedirectClient = base to it }
    }

    private fun updateRateLimit(host: String, response: HttpResponse) {
        val limit = response.headers["X-RateLimit-Limit"]?.toIntOrNull()
            ?: response.headers["X-Rate-Limit-Limit"]?.toIntOrNull()
            ?: response.headers["RateLimit-Limit"]?.toIntOrNull()

        val remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull()
            ?: response.headers["X-Rate-Limit-Remaining"]?.toIntOrNull()
            ?: response.headers["RateLimit-Remaining"]?.toIntOrNull()

        val resetIn = response.headers["X-RateLimit-Reset-In"]?.toIntOrNull()
            ?: response.headers["X-Rate-Limit-Reset"]?.toIntOrNull()
            ?: response.headers["RateLimit-Reset"]?.toIntOrNull()

        if (limit != null && remaining != null && resetIn != null) {
            hostRateLimits[host] = RateLimitState(limit, remaining, resetIn, Clock.System.now())
        } else if (response.status.value == 429) {
            val retryAfter = retryAfter(response)
            if (retryAfter != null) {
                hostRateLimits[host] = RateLimitState(limit ?: 0, 0, retryAfter.inWholeSeconds.toInt(), Clock.System.now())
            }
        }
    }

    private fun retryAfter(response: HttpResponse): Duration? {
        val value = (response.headers["Retry-After"] ?: response.headers["X-Retry-After"])?.trim() ?: return null
        value.toLongOrNull()?.let { return it.coerceAtLeast(0).seconds }
        val at = runCatching { value.fromHttpToGmtDate().timestamp }.getOrNull() ?: return null
        return (at - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(0).milliseconds
    }

    private data class QueuedRequest(
        val priority: HttpClientPriority,
        val queuedAt: Instant,
        val urlString: String,
        val method: HttpMethod,
        val followRedirects: Boolean,
        val block: suspend HttpRequestBuilder.() -> Unit,
        val deferred: CompletableDeferred<HttpResponse>
    ) : Comparable<QueuedRequest> {
        override fun compareTo(other: QueuedRequest): Int {
            if (priority != other.priority) return priority.ordinal.compareTo(other.priority.ordinal)
            return queuedAt.compareTo(other.queuedAt)
        }
    }

    override suspend fun startService() {
        if (!workers.isActive) workers = newWorkerScope()
        stopped.store(false)
        logger.info("Starting service")
    }

    override suspend fun stopService() {
        stopped.store(true)
        logger.info("Stopping service")
        // Cancelling the workers fails their running request in execute's finally block.
        workers.cancel()
        val queues = hostQueues.values.toList()
        hostQueues.clear()
        queues.forEach { queue ->
            generateSequence { queue.requests.poll() }.forEach { it.deferred.completeExceptionally(stoppedError()) }
        }
        super.stopService()
    }

    suspend fun enqueue(
        urlString: String,
        priority: HttpClientPriority = HttpClientPriority.NORMAL,
        block: suspend HttpRequestBuilder.() -> Unit = {}
    ): HttpResponse = enqueueRequest(urlString, priority, HttpMethod.Get, true, block)

    suspend fun enqueueRequest(
        urlString: String,
        priority: HttpClientPriority = HttpClientPriority.NORMAL,
        method: HttpMethod = HttpMethod.Get,
        followRedirects: Boolean = true,
        block: suspend HttpRequestBuilder.() -> Unit = {}
    ): HttpResponse {
        if (stopped.load()) throw stoppedError()

        val host = try {
            Url(urlString).host
        } catch (_: Exception) {
            urlString
        }

        val deferred = CompletableDeferred<HttpResponse>()
        val request = QueuedRequest(priority, Clock.System.now(), urlString, method, followRedirects, block, deferred)

        val queue = hostQueue(host)
        queue.requests.put(request)
        // stopService sets the flag before it drains the queues: a request added before that
        // point is failed by the drain, one added after it is taken back here.
        if (stopped.load()) {
            queue.requests.remove(request)
            throw stoppedError()
        }
        queue.wakeUp.trySend(Unit)

        try {
            return deferred.await()
        } catch (e: CancellationException) {
            // The caller is gone: drop the request if it is still waiting, and let the worker
            // abort it if it is already running (see execute).
            queue.requests.remove(request)
            deferred.cancel(e)
            throw e
        }
    }

    private fun hostQueue(host: String): HostQueue = hostQueues.computeIfAbsent(host) { _ ->
        HostQueue().also { queue -> workers.launch { work(host, queue) } }
    }

    private suspend fun work(host: String, queue: HostQueue) {
        while (true) {
            val next = queue.requests.poll()
            if (next == null) {
                queue.wakeUp.receive()
                continue
            }
            // Its caller was cancelled before the request's turn.
            if (next.deferred.isCompleted) continue
            execute(host, next)
        }
    }

    /** Runs [next] and always completes its deferred, whatever happens to the worker. */
    private suspend fun execute(host: String, next: QueuedRequest) {
        try {
            val waitTime = Clock.System.now() - next.queuedAt
            if (waitTime > 2.seconds)
                logger.info("Request (${next.urlString}) was $waitTime in queue")

            val response = coroutineScope {
                val call = async { pacedRequest(host, next) }
                // The caller cancelled its await: stop waiting for a response nobody reads,
                // so the requests behind it are not held up (e.g. by a 429 back-off).
                val abandoned = next.deferred.invokeOnCompletion { if (it != null) call.cancel() }
                try {
                    call.await()
                } finally {
                    abandoned.dispose()
                }
            }
            next.deferred.complete(response)
        } catch (e: CancellationException) {
            // The queue is stopping: the finally block fails the request with the stopped error.
            currentCoroutineContext().ensureActive()
            // Otherwise the caller abandoned the request (its deferred is already cancelled),
            // or the client itself cancelled the call.
            next.deferred.completeExceptionally(IllegalStateException("Queued request for $host was aborted", e))
        } catch (e: HttpRequestTimeoutException) {
            logger.warn("Queued request for $host timed out: ${e.message}")
            next.deferred.completeExceptionally(e)
        } catch (e: Exception) {
            logger.error("Error executing queued request for $host", e)
            next.deferred.completeExceptionally(e)
        } finally {
            if (!next.deferred.isCompleted) next.deferred.completeExceptionally(stoppedError())
        }
    }

    private suspend fun pacedRequest(host: String, next: QueuedRequest): HttpResponse {
        val last = hostLastRequest[host]
        val now = Clock.System.now()

        var delayTime = hostMinIntervals[host] ?: when {
            LYRICS_PROVIDER_HOSTS.any { host == it || host.endsWith(".$it") } -> 2.seconds
            host.contains("musicbrainz.org") -> 1100.milliseconds
            host.contains("theaudiodb.com") -> 500.milliseconds
            host.contains("googleapis.com") || host.contains("youtube.com") -> 1.seconds
            host.contains("listenbrainz.org") -> 10.milliseconds
            host.contains("deezer.com") -> 100.milliseconds
            host.contains("spotify.com") -> 100.milliseconds
            host.contains("apple.com") -> 100.milliseconds
            host.contains("api.acoustid.org") -> 340.milliseconds
            else -> 250.milliseconds
        }

        hostRateLimits[host]?.let { rl ->
            val passed = Clock.System.now() - rl.updatedAt
            if (rl.remaining <= 0) {
                val wait = rl.resetIn.seconds - passed
                if (wait > 0.seconds) {
                    delayTime = maxOf(delayTime, wait)
                }
            } else {
                val pace = (rl.resetIn.toDouble() / rl.remaining).seconds
                delayTime = maxOf(delayTime, pace)
            }
        }

        var wait = if (last != null) delayTime - (now - last) else Duration.ZERO
        hostBackoffs[host]?.let { wait = maxOf(wait, it.until - now) }
        if (wait.isPositive()) delay(wait)

        try {
            val client = clientFor(next.followRedirects)
            var response = client.request(next.urlString) {
                this.method = next.method
                next.block(this)
            }
            updateRateLimit(host, response)

            var attempts = 1
            while (response.status.value == 429 && attempts < 3) {
                val retryAfter = retryAfter(response) ?: (MISSING_RETRY_AFTER_BACKOFF * attempts)
                logger.warn("Rate limit exceeded for $host (attempt $attempts), waiting $retryAfter before retry")
                delay(retryAfter)
                response = client.request(next.urlString) {
                    this.method = next.method
                    next.block(this)
                }
                updateRateLimit(host, response)
                attempts++
            }
            updateBackoff(host, response)
            return response
        } finally {
            hostLastRequest[host] = Clock.System.now()
        }
    }

    private fun stoppedError() = IllegalStateException(STOPPED_MESSAGE)

    companion object {
        private const val STOPPED_MESSAGE = "HTTP queue stopped"
        private val MISSING_RETRY_AFTER_BACKOFF = 5.seconds
        private val DEFAULT_BACKOFF_INITIAL = 5.seconds
        private val DEFAULT_BACKOFF_MAX = 5.minutes
        private val LYRICS_PROVIDER_HOSTS = setOf(
            "lyrics-api.boidu.dev",
            "unison.betterlyrics.org",
            "lyricsplus.binimum.org",
            "mobilecdn.kugou.com",
            "krcs.kugou.com",
            "lyrics.kugou.com",
            "music.youtube.com",
        )
    }
}
