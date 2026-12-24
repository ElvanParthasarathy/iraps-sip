package com.iraparthasarathy.sip

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure-Kotlin clean-room speech conditioning helper (zero GPLv2, zero native libs).
 *
 * - 1st-order DC-blocker / high-pass filter (~100 Hz at 8 kHz) to remove hum and thumps.
 * - Gentle soft noise-gate fallback used ONLY when hardware/OS NoiseSuppressor is unavailable
 *   (attenuates background noise smoothly, never hard-zeros mid-speech).
 * - Linear gain boost/cut with smooth saturation clamp for quiet/distant microphones or earpieces.
 * - Dual-tone ITU-T / RFC in-band DTMF sine synthesis for legacy exchanges without RFC 4733.
 */
class IraSoftwareDsp(private val sampleRate: Int = 8000) {
    private var prevIn = 0f
    private var prevOut = 0f
    private var gateGain = 1f
    private var envLevel = 0f

    fun reset() {
        prevIn = 0f
        prevOut = 0f
        gateGain = 1f
        envLevel = 0f
    }

    /**
     * Runs DC-block/high-pass (~100 Hz) + gentle noise gate (attenuates noise floor by ~10 dB).
     */
    fun processFallbackTx(pcm: ShortArray, count: Int) {
        val alpha = 0.925f
        for (i in 0 until count) {
            val x = pcm[i].toFloat()
            val y = alpha * (prevOut + x - prevIn)
            prevIn = x
            prevOut = y

            val mag = abs(y)
            val envCoeff = if (mag > envLevel) 0.12f else 0.008f
            envLevel += envCoeff * (mag - envLevel)

            // Smooth noise gate: only dips to 0.30x (~-10 dB) when sustained energy is very quiet.
            val targetGain = if (envLevel > 220f) 1.0f else 0.30f
            val gCoeff = if (targetGain > gateGain) 0.08f else 0.005f
            gateGain += gCoeff * (targetGain - gateGain)

            val out = (y * gateGain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[i] = out.toShort()
        }
    }

    companion object {
        fun applyGain(pcm: ShortArray, count: Int, gainPercent: Int) {
            if (gainPercent == 100) return
            val mult = gainPercent.coerceIn(50, 250) / 100f
            for (i in 0 until count) {
                val v = (pcm[i] * mult).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                pcm[i] = v.toShort()
            }
        }

        private fun dtmfFreqs(code: Int): Pair<Double, Double>? = when (code) {
            1 -> 697.0 to 1209.0
            2 -> 697.0 to 1336.0
            3 -> 697.0 to 1477.0
            12 -> 697.0 to 1633.0
            4 -> 770.0 to 1209.0
            5 -> 770.0 to 1336.0
            6 -> 770.0 to 1477.0
            13 -> 770.0 to 1633.0
            7 -> 852.0 to 1209.0
            8 -> 852.0 to 1336.0
            9 -> 852.0 to 1477.0
            14 -> 852.0 to 1633.0
            10 -> 941.0 to 1209.0 // *
            0 -> 941.0 to 1336.0
            11 -> 941.0 to 1477.0 // #
            15 -> 941.0 to 1633.0
            else -> null
        }

        fun fillInbandDtmf(out: ShortArray, count: Int, eventCode: Int, sampleOffset: Long, sampleRate: Int = 8000): Boolean {
            val pair = dtmfFreqs(eventCode) ?: return false
            val (f1, f2) = pair
            val w1 = 2.0 * PI * f1 / sampleRate
            val w2 = 2.0 * PI * f2 / sampleRate
            for (i in 0 until count) {
                val n = sampleOffset + i
                val s = (sin(w1 * n) + sin(w2 * n)) * 6200.0
                out[i] = s.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return true
        }
    }
}

/**
 * VoLTE-style incoming (RX-only) loudness leveler + soft-knee limiter.
 *
 * - Leaves outgoing (TX) microphone audio 100% untouched.
 * - Noise-floor guard prevents boosting landline hiss during silence/pauses.
 * - Gently lifts quiet speech up to +4.3 dB (1.65x max) with smooth attack/release.
 * - Soft-knee tanh limiter above 24000 (~-2.7 dBFS) stops loud shouts from hard-clipping.
 */
class IraRxLeveler {
    private var smoothedRms = 0f
    private var currentGain = 1.0f

    fun reset() {
        smoothedRms = 0f
        currentGain = 1.0f
    }

    fun processRx(pcm: ShortArray, count: Int) {
        if (count <= 0) return

        var sumSq = 0.0
        for (i in 0 until count) {
            val s = pcm[i].toDouble()
            sumSq += s * s
        }
        val rms = sqrt(sumSq / count).toFloat()

        val targetGain: Float
        if (rms < NOISE_FLOOR_RMS) {
            // Silence or faint line hiss: gently relax back to unity so noise never pumps.
            targetGain = 1.0f
        } else {
            val envCoeff = if (rms > smoothedRms) 0.35f else 0.12f
            smoothedRms = if (smoothedRms == 0f) rms else smoothedRms + envCoeff * (rms - smoothedRms)
            targetGain = (TARGET_RMS / smoothedRms).coerceIn(1.0f, MAX_GAIN)
        }

        // Fast attack when reducing gain (loud caller), smooth release when lifting quiet voice.
        val gCoeff = if (targetGain < currentGain) 0.25f else 0.06f
        currentGain += gCoeff * (targetGain - currentGain)

        for (i in 0 until count) {
            val x = pcm[i].toFloat() * currentGain
            val mag = abs(x)
            val limited = if (mag <= LIMIT_KNEE) {
                x
            } else {
                val sign = if (x >= 0f) 1f else -1f
                val headroom = LIMIT_CEIL - LIMIT_KNEE
                val compressed = LIMIT_KNEE + headroom * tanh(((mag - LIMIT_KNEE) / headroom).toDouble()).toFloat()
                sign * compressed
            }
            pcm[i] = limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private companion object {
        const val NOISE_FLOOR_RMS = 280f   // ~-41 dBFS — avoids lifting idle landline hiss
        const val TARGET_RMS = 4200f       // ~-18 dBFS — comfortable VoLTE speech level
        const val MAX_GAIN = 1.65f         // ~+4.3 dB max gentle lift
        const val LIMIT_KNEE = 24000f      // ~-2.7 dBFS — linear below this threshold
        const val LIMIT_CEIL = 31500f      // prevents digital hard clipping
    }
}
