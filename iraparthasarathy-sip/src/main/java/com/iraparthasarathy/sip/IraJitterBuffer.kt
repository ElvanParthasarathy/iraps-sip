package com.iraparthasarathy.sip

import kotlin.math.abs
import kotlin.math.ceil

/**
 * Clean-room pure-Kotlin adaptive jitter buffer modeled on standard VoIP principles
 * (sequence-ordered ring buffer, fast-attack/slow-decay burst estimation, progressive
 * excess-latency discarding, and seamless PLC handoff).
 *
 * Operates strictly on 20 ms narrowband frames (160 samples @ 8 kHz) with zero per-packet
 * heap allocations on the audio path.
 */
class IraJitterBuffer(
    private val frameSize: Int = FRAME_SIZE,
    private val maxCapacityFrames: Int = 16,
    @Volatile var minPrefetchFrames: Int = 2,
    @Volatile var maxPrefetchFrames: Int = 8,
    initPrefetchFrames: Int = 3
) {
    enum class Result {
        OK,
        ZERO_PREFETCH,
        MISSING,
        EMPTY
    }

    data class Stats(
        val depthFrames: Int = 0,
        val targetPrefetchFrames: Int = 0,
        val discardedFrames: Long = 0,
        val latePackets: Long = 0,
        val missingFrames: Long = 0,
        val prefetchEvents: Long = 0,
        val maxBurstSeen: Int = 0
    )

    private val lock = Any()
    private val slots = Array(maxCapacityFrames) { ShortArray(frameSize) }
    private val slotSeq = IntArray(maxCapacityFrames)
    private val slotPresent = BooleanArray(maxCapacityFrames)
    private val crossFadeTail = ShortArray(CROSSFADE_SAMPLES)
    private var hasCrossFadeTail = false

    private var initialized = false
    private var prefetching = true
    private var lastSsrc = 0
    private var expectedNextSeq = 0
    private var consecutivePuts = 0
    private var consecutiveMissing = 0
    private var ticksSinceDiscard = 0

    private var avgBurst = initPrefetchFrames.toDouble()
    private var effectivePrefetch = initPrefetchFrames.coerceIn(minPrefetchFrames, maxPrefetchFrames)

    private var discardedFrames = 0L
    private var latePackets = 0L
    private var missingFrames = 0L
    private var prefetchEvents = 0L
    private var maxBurstSeen = 0

    fun reset() {
        synchronized(lock) {
            slotPresent.fill(false)
            initialized = false
            prefetching = true
            lastSsrc = 0
            expectedNextSeq = 0
            consecutivePuts = 0
            consecutiveMissing = 0
            ticksSinceDiscard = 0
            hasCrossFadeTail = false
            avgBurst = minPrefetchFrames.coerceAtLeast(3).toDouble()
            effectivePrefetch = avgBurst.toInt().coerceIn(minPrefetchFrames, maxPrefetchFrames)
            discardedFrames = 0L
            latePackets = 0L
            missingFrames = 0L
            prefetchEvents = 0L
            maxBurstSeen = 0
        }
    }

    fun put(seqRaw: Int, ssrc: Int, pcm: ShortArray, sampleCount: Int) {
        val seq = seqRaw and 0xFFFF
        val count = sampleCount.coerceAtMost(frameSize)
        synchronized(lock) {
            if (!initialized || ssrc != lastSsrc) {
                slotPresent.fill(false)
                initialized = true
                prefetching = true
                lastSsrc = ssrc
                expectedNextSeq = seq
                consecutiveMissing = 0
                consecutivePuts = 0
                hasCrossFadeTail = false
                prefetchEvents++
            } else {
                val diff = seqDiff(seq, expectedNextSeq)
                if (abs(diff) > 50) {
                    // Large sequence jump (stream restart / hold-resume): resync cleanly.
                    slotPresent.fill(false)
                    prefetching = true
                    expectedNextSeq = seq
                    consecutiveMissing = 0
                    consecutivePuts = 0
                    hasCrossFadeTail = false
                    prefetchEvents++
                } else if (!prefetching && diff < 0) {
                    latePackets++
                    return
                } else if (diff >= maxCapacityFrames) {
                    val newExpected = (seq - maxCapacityFrames + 1) and 0xFFFF
                    evictBefore(newExpected)
                    expectedNextSeq = newExpected
                    discardedFrames++
                }
            }

            val idx = seq % maxCapacityFrames
            slotSeq[idx] = seq
            slotPresent[idx] = true
            pcm.copyInto(slots[idx], destinationOffset = 0, startIndex = 0, endIndex = count)
            if (count < frameSize) slots[idx].fill(0, count, frameSize)

            consecutivePuts++
            if (consecutivePuts > maxBurstSeen) maxBurstSeen = consecutivePuts

            if (prefetching) {
                val buffered = countValidLocked()
                if (buffered >= effectivePrefetch) {
                    expectedNextSeq = findEarliestSeqLocked()
                    prefetching = false
                    consecutiveMissing = 0
                }
            }
        }
    }

    fun get(outPcm: ShortArray): Result {
        synchronized(lock) {
            if (consecutivePuts > 0) {
                // Fast attack, slow decay burst filter so spikes cushion quickly and drain back smoothly.
                val burst = consecutivePuts.toDouble()
                avgBurst = if (burst > avgBurst) {
                    avgBurst * 0.4 + burst * 0.6
                } else {
                    avgBurst * 0.90 + burst * 0.10
                }
                consecutivePuts = 0
                val minP = minPrefetchFrames.coerceAtLeast(1)
                val maxP = maxPrefetchFrames.coerceAtLeast(minP)
                effectivePrefetch = (ceil(avgBurst).toInt() + 1).coerceIn(minP, maxP)
            }

            if (!initialized || prefetching) {
                val buffered = if (initialized) countValidLocked() else 0
                if (initialized && buffered >= effectivePrefetch) {
                    expectedNextSeq = findEarliestSeqLocked()
                    prefetching = false
                    consecutiveMissing = 0
                } else {
                    outPcm.fill(0)
                    return Result.ZERO_PREFETCH
                }
            }

            var depth = countValidLocked()
            if (depth == 0) {
                consecutiveMissing++
                if (consecutiveMissing >= EMPTY_RESET_FRAMES) {
                    prefetching = true
                    consecutiveMissing = 0
                    prefetchEvents++
                    outPcm.fill(0)
                    return Result.EMPTY
                }
                missingFrames++
                return Result.MISSING
            }

            // Progressive discard prevents burst-induced delay from staying permanently stuck.
            ticksSinceDiscard++
            val excess = depth - effectivePrefetch
            val dropInterval = when {
                excess >= 4 -> 2
                excess >= 2 -> 6
                else -> Int.MAX_VALUE
            }
            if (ticksSinceDiscard >= dropInterval && depth > 1) {
                ticksSinceDiscard = 0
                val dropSeq = findEarliestSeqLocked()
                val dropIdx = dropSeq % maxCapacityFrames
                if (slotPresent[dropIdx] && slotSeq[dropIdx] == dropSeq) {
                    val tailStart = frameSize - CROSSFADE_SAMPLES
                    slots[dropIdx].copyInto(crossFadeTail, 0, tailStart, frameSize)
                    hasCrossFadeTail = true
                    slotPresent[dropIdx] = false
                    discardedFrames++
                    expectedNextSeq = (dropSeq + 1) and 0xFFFF
                    depth--
                }
            }

            val idx = expectedNextSeq % maxCapacityFrames
            return if (slotPresent[idx] && slotSeq[idx] == expectedNextSeq) {
                slots[idx].copyInto(outPcm, 0, 0, frameSize)
                slotPresent[idx] = false
                if (hasCrossFadeTail) {
                    for (i in 0 until CROSSFADE_SAMPLES) {
                        val w = (i + 1).toFloat() / (CROSSFADE_SAMPLES + 1).toFloat()
                        outPcm[i] = (crossFadeTail[i] * (1f - w) + outPcm[i] * w).toInt().toShort()
                    }
                    hasCrossFadeTail = false
                }
                expectedNextSeq = (expectedNextSeq + 1) and 0xFFFF
                consecutiveMissing = 0
                Result.OK
            } else {
                // Sequence hole (lost or delayed packet): advance timeline and ask PLC to conceal.
                expectedNextSeq = (expectedNextSeq + 1) and 0xFFFF
                consecutiveMissing++
                missingFrames++
                Result.MISSING
            }
        }
    }

    fun stats(): Stats = synchronized(lock) {
        Stats(
            depthFrames = if (initialized) countValidLocked() else 0,
            targetPrefetchFrames = effectivePrefetch,
            discardedFrames = discardedFrames,
            latePackets = latePackets,
            missingFrames = missingFrames,
            prefetchEvents = prefetchEvents,
            maxBurstSeen = maxBurstSeen
        )
    }

    private fun countValidLocked(): Int {
        var count = 0
        for (i in 0 until maxCapacityFrames) {
            if (slotPresent[i] && seqDiff(slotSeq[i], expectedNextSeq) >= 0) {
                count++
            }
        }
        return count
    }

    private fun findEarliestSeqLocked(): Int {
        var best = -1
        for (i in 0 until maxCapacityFrames) {
            if (slotPresent[i]) {
                val s = slotSeq[i]
                if (best < 0 || seqDiff(s, best) < 0) best = s
            }
        }
        return if (best >= 0) best else expectedNextSeq
    }

    private fun evictBefore(minKeepSeq: Int) {
        for (i in 0 until maxCapacityFrames) {
            if (slotPresent[i] && seqDiff(slotSeq[i], minKeepSeq) < 0) {
                slotPresent[i] = false
                discardedFrames++
            }
        }
    }

    private fun seqDiff(a: Int, b: Int): Int = ((a - b) shl 16) shr 16

    companion object {
        const val FRAME_SIZE = 160
        private const val CROSSFADE_SAMPLES = 24
        private const val EMPTY_RESET_FRAMES = 6
    }
}
