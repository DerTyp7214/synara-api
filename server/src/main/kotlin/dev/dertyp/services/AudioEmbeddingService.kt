package dev.dertyp.services

import dev.dertyp.ApiClient
import dev.dertyp.PlatformUUID
import dev.dertyp.config.ServerConfig
import dev.dertyp.db.SongAudioEmbeddingTable
import dev.dertyp.db.SongAudioFeatureTable
import dev.dertyp.db.SongTable
import dev.dertyp.core.db.dbQuery
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.upsert
import org.koin.core.component.inject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

data class SongFileRef(val id: PlatformUUID, val path: String)

class AudioEmbeddingService : Service() {
    private val config by inject<ServerConfig>()

    private val url: String?
        get() = config.analysis.audioEmbedding.url

    fun isConfigured(): Boolean = url != null

    suspend fun currentModelVersion(): String {
        val endpoint = checkNotNull(url) { "audio-embed is not configured" }
        val response = ApiClient.instance.get("$endpoint/health")
        check(response.status == HttpStatusCode.OK) { "audio-embed /health returned ${response.status}" }
        return response.body<HealthResponse>().modelVersion
    }

    suspend fun getUnembeddedSongs(modelVersion: String): List<SongFileRef> = dbQuery {
        SongTable.join(
            SongAudioEmbeddingTable,
            JoinType.LEFT,
            onColumn = SongTable.id,
            otherColumn = SongAudioEmbeddingTable.songId
        )
            .select(SongTable.id, SongTable.filePath)
            .where { SongTable.filePath neq "" }
            .andWhere {
                SongAudioEmbeddingTable.songId.isNull() or (SongAudioEmbeddingTable.modelVersion neq modelVersion)
            }
            .map { SongFileRef(it[SongTable.id].value, it[SongTable.filePath]) }
    }

    suspend fun embedAndStore(batch: List<SongFileRef>): Int {
        val endpoint = url ?: return 0
        if (batch.isEmpty()) return 0

        val byPath = batch.associateBy { it.path }
        val response = ApiClient.instance.post("$endpoint/embed") {
            contentType(ContentType.Application.Json)
            timeout {
                requestTimeoutMillis = 15.minutes.inWholeMilliseconds
                connectTimeoutMillis = 10.seconds.inWholeMilliseconds
                socketTimeoutMillis = 15.minutes.inWholeMilliseconds
            }
            setBody(EmbedRequest(batch.map { it.path }))
        }

        if (response.status != HttpStatusCode.OK) {
            logger.error("audio-embed /embed returned ${response.status}")
            return 0
        }

        val body = response.body<EmbedResponse>()
        val now = System.currentTimeMillis()
        var stored = 0
        dbQuery {
            body.results.forEach { result ->
                val vector = result.vector ?: return@forEach
                val ref = byPath[result.path] ?: return@forEach
                SongAudioEmbeddingTable.upsert(SongAudioEmbeddingTable.songId) {
                    it[SongAudioEmbeddingTable.songId] = ref.id
                    it[SongAudioEmbeddingTable.vector] = packFloats(vector)
                    it[SongAudioEmbeddingTable.peakVector] = result.peakVector?.let(::packFloats)
                    it[SongAudioEmbeddingTable.peakStartMs] = result.peakStartMs
                    it[SongAudioEmbeddingTable.dim] = vector.size
                    it[SongAudioEmbeddingTable.modelVersion] = body.modelVersion
                    it[SongAudioEmbeddingTable.updatedAt] = now
                }
                val features = result.features
                if (features == null) {
                    SongAudioFeatureTable.deleteWhere { songId eq ref.id }
                } else {
                    SongAudioFeatureTable.upsert(SongAudioFeatureTable.songId) {
                        it[SongAudioFeatureTable.songId] = ref.id
                        it[SongAudioFeatureTable.introToPeakSubDelta] = features.introToPeakSubDelta
                        it[SongAudioFeatureTable.peakSubDominance] = features.peakSubDominance
                        it[SongAudioFeatureTable.hiHatOnsetDensity] = features.hiHatOnsetDensity
                        it[SongAudioFeatureTable.midrangeScoop] = features.midrangeScoop
                        it[SongAudioFeatureTable.modelVersion] = body.modelVersion
                        it[SongAudioFeatureTable.updatedAt] = now
                    }
                }
                stored++
            }
        }
        return stored
    }

    private fun packFloats(values: List<Float>): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buffer.putFloat(it) }
        return buffer.array()
    }
}

@Serializable
private data class HealthResponse(val modelVersion: String)

@Serializable
private data class EmbedRequest(val paths: List<String>)

@Serializable
private data class AudioFeatures(
    val introToPeakSubDelta: Double? = null,
    val peakSubDominance: Double? = null,
    val hiHatOnsetDensity: Double? = null,
    val midrangeScoop: Double? = null,
)

@Serializable
private data class EmbedResult(
    val path: String,
    val vector: List<Float>? = null,
    val peakVector: List<Float>? = null,
    val peakStartMs: Int? = null,
    val features: AudioFeatures? = null,
)

@Serializable
private data class EmbedResponse(
    val modelVersion: String,
    val results: List<EmbedResult>,
)
