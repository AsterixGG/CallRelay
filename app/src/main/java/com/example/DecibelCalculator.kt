package com.example

import android.os.SystemClock
import java.util.ArrayDeque
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Converts 16-bit PCM AudioRecord samples to calibrated decibel (dB SPL) loudness values,
 * tracks peak loudness across a rolling 2-second speech window, and maps decibels to
 * culturally relatable Nepali household and everyday sound comparisons.
 */
class DecibelCalculator(
    private val windowDurationMs: Long = DEFAULT_WINDOW_MS,
) {
    private val lock = Any()
    private val samplesWindow = ArrayDeque<Pair<Long, Int>>()

    @Volatile
    var latestDbSpl: Int = MIN_DB_SPL
        private set

    /**
     * Records a PCM chunk, updates [latestDbSpl], and returns the chunk's calibrated dB SPL.
     */
    fun recordPcmChunk(pcm: ShortArray, count: Int): Int {
        val db = calculateDbSpl(pcm, count)
        latestDbSpl = db
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            samplesWindow.addLast(now to db)
            pruneExpiredLocked(now)
        }
        return db
    }

    /**
     * Returns the peak dB SPL observed over the rolling 2-second window when the trigger fired.
     */
    fun getPeakDb(): Int {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            pruneExpiredLocked(now)
            if (samplesWindow.isEmpty()) return AlertPacket.DEFAULT_LOUDNESS_DB
            var peak = MIN_DB_SPL
            for (entry in samplesWindow) {
                if (entry.second > peak) peak = entry.second
            }
            return peak
        }
    }

    fun clear() {
        synchronized(lock) {
            samplesWindow.clear()
        }
        latestDbSpl = MIN_DB_SPL
    }

    private fun pruneExpiredLocked(nowElapsedMs: Long) {
        while (samplesWindow.isNotEmpty() && nowElapsedMs - samplesWindow.first.first > windowDurationMs) {
            samplesWindow.removeFirst()
        }
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 2_000L
        const val MIN_DB_SPL = 30
        const val MAX_DB_SPL = 110

        // Calibrates 16-bit PCM dBFS (-74 dBFS quiet ambient room to 0 dBFS peak) into ~30..104+ dB SPL
        private const val SPL_CALIBRATION_OFFSET = 104.0

        fun calculateDbSpl(pcm: ShortArray, count: Int): Int {
            if (count <= 0) return MIN_DB_SPL
            val safeCount = count.coerceAtMost(pcm.size)
            var sumSquares = 0.0
            for (i in 0 until safeCount) {
                val sample = pcm[i].toDouble()
                sumSquares += sample * sample
            }
            val rms = sqrt(sumSquares / safeCount.toDouble()).coerceAtLeast(1.0)
            val dbfs = 20.0 * log10(rms / 32768.0)
            return (dbfs + SPL_CALIBRATION_OFFSET).roundToInt().coerceIn(MIN_DB_SPL, MAX_DB_SPL)
        }

        /**
         * Maps peak voice loudness (dB SPL) to relatable Nepali household & everyday comparisons.
         */
        fun describeNepaliComparison(db: Int): String = when {
            db < 50 -> "a quiet whisper in the next room"
            db in 50..62 -> "normal family conversation over chiya"
            db in 63..74 -> "calling from the kitchen while cooking"
            db in 75..84 -> "a pressure cooker whistle"
            db in 85..94 -> "heavy traffic / a horn outside"
            else -> "a roaring train — drop your headphones now!"
        }

        fun formatLoudnessBody(db: Int): String = "$db dB — As loud as ${describeNepaliComparison(db)}"
    }
}
