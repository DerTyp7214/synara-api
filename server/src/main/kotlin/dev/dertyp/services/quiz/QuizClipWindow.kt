package dev.dertyp.services.quiz

import dev.dertyp.data.SongAudioTimeline

object QuizClipWindow {
    const val FALLBACK_POSITION = 0.3
    private const val SILENCE_DB = -120.0

    fun startMs(timeline: SongAudioTimeline?, songDurationMs: Long, clipMs: Long): Long {
        val maxStart = (songDurationMs - clipMs).coerceAtLeast(0)
        val start = timeline?.let { loudestStartMs(it.envelopeDb, it.envelopeHz, clipMs) }
            ?: (songDurationMs * FALLBACK_POSITION).toLong()
        return start.coerceIn(0, maxStart)
    }

    fun loudestStartMs(envelopeDb: List<Float>, envelopeHz: Int, clipMs: Long): Long? {
        if (envelopeHz <= 0 || clipMs <= 0) return null
        val window = (clipMs * envelopeHz / 1000).toInt()
        if (window <= 0 || envelopeDb.size < window) return null
        val values = envelopeDb.map { if (it.isFinite()) maxOf(it.toDouble(), SILENCE_DB) else SILENCE_DB }
        var sum = 0.0
        for (i in 0 until window) sum += values[i]
        var best = sum
        var bestIndex = 0
        for (i in window until values.size) {
            sum += values[i] - values[i - window]
            if (sum > best) {
                best = sum
                bestIndex = i - window + 1
            }
        }
        return bestIndex * 1000L / envelopeHz
    }
}
