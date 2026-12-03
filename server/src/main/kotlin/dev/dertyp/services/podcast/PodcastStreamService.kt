package dev.dertyp.services.podcast

import dev.dertyp.StreamInfo
import dev.dertyp.core.chunkFlow
import dev.dertyp.core.contentTypeFor
import dev.dertyp.core.podcastContentTypes
import dev.dertyp.core.runCatchingCancellable
import dev.dertyp.services.Service
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.UUID

class PodcastStreamService(
    private val podcastService: PodcastService,
    private val http: PodcastHttp
) : Service() {
    suspend fun resolveFile(episodeId: UUID): StreamInfo? {
        val episode = podcastService.episodeById(episodeId) ?: return null
        val path = episode.filePath ?: return null
        val file = File(path)

        if (!file.exists()) {
            podcastService.clearImport(episodeId)
            return null
        }

        return StreamInfo(file, contentTypeFor(file, podcastContentTypes), file.length(), file.name)
    }

    fun streamEpisode(episodeId: UUID, offset: Long, chunkSize: Int = 4096): Flow<ByteArray>? {
        val episode = runBlocking { podcastService.episodeById(episodeId) } ?: return null
        val stored = episode.filePath?.let(::File)
        val file = stored?.takeIf { it.exists() }

        if (stored != null && file == null) {
            runBlocking { podcastService.clearImport(episodeId) }
        }

        val url = episode.enclosureUrl
        if (file == null && url == null) return null

        return flow {
            if (file != null) {
                emitAll(file.chunkFlow(offset, chunkSize))
                return@flow
            }

            val target = url ?: return@flow
            http.requirePublicHttpUrl(target)

            http.mediaClient.prepareGet(target) {
                header(HttpHeaders.Range, "bytes=$offset-")
            }.execute { response ->
                require(response.status.isSuccess()) {
                    "The episode could not be streamed from its origin: ${response.status}"
                }

                var remaining = if (response.status == HttpStatusCode.PartialContent) 0L else offset
                val channel = response.bodyAsChannel()
                val bodyLength = response.contentLength() ?: MAX_REMOTE_CHUNK.toLong()
                val buffer = ByteArray(
                    minOf(chunkSize.toLong(), bodyLength, MAX_REMOTE_CHUNK.toLong()).coerceAtLeast(1).toInt()
                )

                while (true) {
                    val read = channel.readAvailable(buffer, 0, buffer.size)
                    if (read < 0) break
                    if (read == 0) continue

                    var start = 0
                    if (remaining > 0) {
                        val skipped = minOf(remaining, read.toLong()).toInt()
                        remaining -= skipped
                        start = skipped
                    }

                    if (start < read) emit(buffer.copyOfRange(start, read))
                }
            }
        }.flowOn(Dispatchers.IO)
    }

    suspend fun getStreamSize(episodeId: UUID): Long {
        val episode = podcastService.episodeById(episodeId) ?: return 0
        val file = episode.filePath?.let(::File)
        if (file != null && file.exists()) return file.length()

        val known = episode.fileSize ?: episode.enclosureLength
        if (known != null && known > 0) return known

        val url = episode.enclosureUrl ?: return 0
        val remote = runCatchingCancellable { remoteSize(url) }.getOrNull() ?: 0
        if (remote <= 0) return 0

        podcastService.updateEnclosureLength(episodeId, remote)
        return remote
    }

    private suspend fun remoteSize(url: String): Long {
        http.requirePublicHttpUrl(url)

        val probe = runCatchingCancellable { http.mediaClient.head(url) }.getOrNull()
        if (probe != null && probe.status.isSuccess()) {
            val length = probe.contentLength()
            if (length != null && length > 0) return length
        }

        return http.mediaClient.prepareGet(url) {
            header(HttpHeaders.Range, "bytes=0-0")
        }.execute { response ->
            if (!response.status.isSuccess()) {
                0L
            } else {
                val total = response.headers[HttpHeaders.ContentRange]
                    ?.substringAfterLast('/', "")
                    ?.trim()
                    ?.toLongOrNull()

                total ?: response.contentLength() ?: 0L
            }
        }
    }

    companion object {
        private const val MAX_REMOTE_CHUNK = 8 * 1024 * 1024
    }
}
