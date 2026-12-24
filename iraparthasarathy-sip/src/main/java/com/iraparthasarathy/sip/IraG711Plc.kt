package com.iraparthasarathy.sip

import kotlin.math.sqrt

/**
 * Clean-room pure-Kotlin implementation of ITU-T G.711 Appendix I Packet Loss Concealment (PLC)
 * for 8 kHz narrowband speech (20 ms = 160 samples per frame).
 *
 * - Finds the dominant pitch period (40..120 samples, ~66..200 Hz) via normalized autocorrelation.
 * - Repeats the pitch cycle with 1/4-pitch overlap-add (OLA) smoothing to prevent clicks.
 * - Progressively attenuates extended erasures (fades to zero past ~60 ms).
 * - Cross-fades cleanly back into the first good incoming frame after a loss.
 */
class IraG711Plc(
    private val frameSize: Int = 160
) {
    private val history = ShortArray(HISTORY_LEN)
    private val pitchBuf = ShortArray(MAX_PITCH)
    private val lastSynthTail = ShortArray(MAX_OLA)

    private var pitchLen = 80
    private var pitchIdx = 0
    private var erasureFrames = 0
    private var recoveryOlaLen = 0

    fun reset() {
        history.fill(0)
        pitchBuf.fill(0)
        lastSynthTail.fill(0)
        pitchLen = 80
        pitchIdx = 0
        erasureFrames = 0
        recoveryOlaLen = 0
    }

    fun addGoodFrame(pcm: ShortArray) {
        if (erasureFrames > 0 && recoveryOlaLen > 0) {
            val ola = recoveryOlaLen.coerceAtMost(frameSize)
            for (i in 0 until ola) {
                val w = (i + 1).toFloat() / (ola + 1).toFloat()
                pcm[i] = (lastSynthTail[i] * (1f - w) + pcm[i] * w).toInt().toShort()
            }
        }
        erasureFrames = 0
        recoveryOlaLen = 0

        // Shift history left by frameSize and append good samples.
        history.copyInto(history, destinationOffset = 0, startIndex = frameSize, endIndex = HISTORY_LEN)
        pcm.copyInto(history, destinationOffset = HISTORY_LEN - frameSize, startIndex = 0, endIndex = frameSize)
    }

    fun concealMissingFrame(out: ShortArray) {
        if (erasureFrames == 0) {
            pitchLen = estimatePitchPeriod()
            val start = HISTORY_LEN - pitchLen
            for (i in 0 until pitchLen) {
                pitchBuf[i] = history[start + i]
            }
            pitchIdx = 0
        }

        // ITU-T G.711 Appendix I attenuation schedule: 100% first ~10ms, linear fade to 0 by ~60ms.
        val ola = (pitchLen / 4).coerceIn(10, MAX_OLA)
        val pLen = pitchLen
        for (i in 0 until frameSize) {
            val elapsedMs = erasureFrames * 20f + (i / 8f)
            val gain = when {
                elapsedMs <= 10f -> 1.0f
                elapsedMs >= 60f -> 0.0f
                else -> 1.0f - ((elapsedMs - 10f) / 50f)
            }
            var sample = pitchBuf[pitchIdx].toFloat()
            if (erasureFrames == 0 && i < ola) {
                // Blend start of concealment smoothly with trailing real sample energy.
                val prev = history[HISTORY_LEN - ola + i].toFloat()
                val w = (i + 1).toFloat() / (ola + 1).toFloat()
                sample = prev * (1f - w) + sample * w
            }
            out[i] = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            pitchIdx++
            if (pitchIdx >= pLen) pitchIdx = 0
        }

        // Prepare tail for seamless OLA cross-fade when the next valid frame arrives.
        val nextOla = (ola + erasureFrames * 8).coerceIn(10, MAX_OLA)
        for (i in 0 until nextOla) {
            val s = pitchBuf[(pitchIdx + i) % pLen].toFloat()
            val endMs = (erasureFrames + 1) * 20f + (i / 8f)
            val g = if (endMs <= 10f) 1f else if (endMs >= 60f) 0f else 1f - ((endMs - 10f) / 50f)
            lastSynthTail[i] = (s * g).toInt().toShort()
        }
        recoveryOlaLen = nextOla
        erasureFrames++

        // Feed synthesized frame into history tail so consecutive erasures stay continuous.
        history.copyInto(history, destinationOffset = 0, startIndex = frameSize, endIndex = HISTORY_LEN)
        out.copyInto(history, destinationOffset = HISTORY_LEN - frameSize, startIndex = 0, endIndex = frameSize)
    }

    private fun estimatePitchPeriod(): Int {
        val window = 120
        val tailStart = HISTORY_LEN - window
        var tailEnergy = 0.0
        for (i in 0 until window) {
            val s = history[tailStart + i].toDouble()
            tailEnergy += s * s
        }
        if (tailEnergy < 1e4) return 80

        var bestLag = 80
        var bestScore = -1.0

        // Coarse step-2 search across 40..120 samples (66..200 Hz).
        for (lag in MIN_PITCH..MAX_PITCH step 2) {
            val score = corrScore(tailStart, window, lag, tailEnergy)
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        // Fine ±1 refinement.
        for (lag in (bestLag - 1).coerceAtLeast(MIN_PITCH)..(bestLag + 1).coerceAtMost(MAX_PITCH)) {
            val score = corrScore(tailStart, window, lag, tailEnergy)
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        return bestLag
    }

    private fun corrScore(tailStart: Int, window: Int, lag: Int, tailEnergy: Double): Double {
        var dot = 0.0
        var refEnergy = 0.0
        val refStart = tailStart - lag
        var i = 0
        while (i < window) {
            val a = history[tailStart + i].toDouble()
            val b = history[refStart + i].toDouble()
            dot += a * b
            refEnergy += b * b
            i += 2
        }
        val denom = sqrt((tailEnergy * 0.5) * refEnergy) + 1.0
        return dot / denom
    }

    companion object {
        private const val HISTORY_LEN = 480 // 60 ms @ 8 kHz
        private const val MIN_PITCH = 40    // 200 Hz
        private const val MAX_PITCH = 120   // ~66 Hz
        private const val MAX_OLA = 40      // 5 ms max overlap-add window
    }
}
