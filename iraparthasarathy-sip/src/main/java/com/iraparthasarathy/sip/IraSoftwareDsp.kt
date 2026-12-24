package com.iraparthasarathy.sip

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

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
