package com.iraparthasarathy.sip

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.random.Random

/**
 * Full-duplex G.711 RTP/RTCP media engine tuned for BSNL FTTH voice VLAN.
 *
 * Uses direct AudioTrack writes (no Thread.sleep jitter loop) with configurable buffer sizing,
 * fresh random SSRC/seq/timestamp per call, RFC 4733 outbound DTMF (telephone-event),
 * external-only AudioDeviceCallback rebinding, and exact RTCP Receiver Report (RR) SSRC parsing
 * to detect silent one-way TX stalls.
 */
class IraRtpMediaEngine(
    context: Context,
    private val logFn: (String) -> Unit,
    private val onFastTxStall: (String) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val audioLock = Any()
    private val running = AtomicBoolean(false)
    private val audioRunning = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)
    @Volatile private var startedAtMs = 0L

    @Volatile var rtpPortStart: Int = 16000
    @Volatile var rtpPortEnd: Int = 16996
    @Volatile var fastRc0HealEnabled: Boolean = true
    @Volatile var txLossHealPct: Int = 50
    @Volatile var playBufferMultiplier: Int = 2
    @Volatile var enableAec: Boolean = true
    @Volatile var enableNoiseSuppressor: Boolean = true
    @Volatile var enableAgc: Boolean = true
    @Volatile var enableSoftwareDspFallback: Boolean = true
    @Volatile var micGainPercent: Int = 100
    @Volatile var speakerGainPercent: Int = 100
    @Volatile var useVoiceCommSource: Boolean = true
    @Volatile var urgentAudioPriority: Boolean = true
    @Volatile var enableJitterBuffer: Boolean = true
    @Volatile var enablePlc: Boolean = true
    @Volatile var debugRxCapture: Boolean = false
    @Volatile var inbandDtmfMode: Boolean = false
    @Volatile var onHold: Boolean = false
    @Volatile var autoRecordCalls: Boolean = false
    @Volatile var recordStereo: Boolean = true
    @Volatile var recordFormat: IraRecordFormat = IraRecordFormat.WAV
    @Volatile var recordingAutoDeleteDays: Int = 30
    @Volatile var recordingNumber: String = "Unknown"

    @Volatile var aecActive: Boolean = false
        private set
    @Volatile var nsActive: Boolean = false
        private set
    @Volatile var agcActive: Boolean = false
        private set
    @Volatile var dtmfNegotiated: Boolean = false
        private set

    private val callRecorder = IraCallRecorder(appContext, logFn)
    private val softwareDsp = IraSoftwareDsp(8000)
    private val rxLeveler = IraRxLeveler()

    private val jitterBuffer = IraJitterBuffer(
        frameSize = 160,
        maxCapacityFrames = 16,
        minPrefetchFrames = 2,
        maxPrefetchFrames = 8,
        initPrefetchFrames = 3
    )
    private val plc = IraG711Plc(frameSize = 160)

    private var wavOut: BufferedOutputStream? = null
    private var csvOut: BufferedWriter? = null
    private var captureWavFile: File? = null
    private var captureDataBytes = 0L
    private var captureFrames = 0
    private val captureLock = Any()

    @Volatile private var rtpSocket: DatagramSocket? = null
    @Volatile private var rtcpSocket: DatagramSocket? = null
    @Volatile var localRtpPort: Int = 0
        private set

    @Volatile private var remoteAddr: InetAddress? = null
    @Volatile private var remoteRtpPort: Int = 0
    @Volatile private var remoteRtcpPort: Int = 0
    @Volatile private var payloadType: Int = 8
    @Volatile private var dtmfPayloadType: Int = 101

    private val dtmfQueue = ConcurrentLinkedQueue<Int>()
    @Volatile private var activeDtmfHeld = false
    @Volatile private var inbandDtmfActiveCode = -1
    @Volatile private var inbandDtmfRemainingFrames = 0
    @Volatile private var inbandDtmfSampleOffset = 0L

    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    private var txThread: Thread? = null
    private var rxThread: Thread? = null
    private var playThread: Thread? = null
    private var rtcpRxThread: Thread? = null
    private var rtcpTxThread: Thread? = null

    @Volatile private var ssrc = Random.nextInt()
    private val seqNum = AtomicInteger(Random.nextInt(1, 30000))
    private val timestamp = AtomicInteger(Random.nextInt(1, 100000))

    private val txPackets = AtomicLong(0)
    private val rxPackets = AtomicLong(0)
    private val rxLost = AtomicLong(0)
    private val rxLastMs = AtomicLong(0)
    private val txRrCount = AtomicLong(0)
    private val txRrLastMs = AtomicLong(0)
    private val txPeerLost = AtomicInteger(-1)
    private val txPeerFracPct = AtomicInteger(-1)
    private val micPeak = AtomicInteger(0)
    private val spkPeak = AtomicInteger(0)
    private val rxGapCount = AtomicLong(0)
    private val rxMaxGapMs = AtomicLong(0)
    private val rxIgnoredPtPackets = AtomicLong(0)
    private val dtmfTxCount = AtomicLong(0)
    private val jbPlcFrames = AtomicLong(0)
    private val audioUnderruns = AtomicInteger(0)
    private val seenIgnoredPts = ConcurrentHashMap.newKeySet<Int>()
    private var lastRxSeq = -1
    private var lastRxSsrc = 0
    private var rxCycles = 0

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        private fun isExternal(devs: Array<out AudioDeviceInfo>): Boolean = devs.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }

        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!running.get() || System.currentTimeMillis() - startedAtMs < 2000L) return
            if (!isExternal(addedDevices)) return
            logFn("[AUDIO] External device added -> rebind audio")
            restartAudioStreams()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (!running.get() || System.currentTimeMillis() - startedAtMs < 2000L) return
            if (!isExternal(removedDevices)) return
            logFn("[AUDIO] External device removed -> rebind audio")
            restartAudioStreams()
        }
    }

    fun bindPortPair(preferredEvenPort: Int): Int {
        closeSockets()
        val start = if (rtpPortStart % 2 == 0) rtpPortStart else rtpPortStart + 1
        val end = if (rtpPortEnd > start + 2) rtpPortEnd else start + 200
        var port = if (preferredEvenPort % 2 == 0) preferredEvenPort else preferredEvenPort + 1
        if (port < start || port > end) port = start

        repeat(40) {
            var s1: DatagramSocket? = null
            var s2: DatagramSocket? = null
            try {
                s1 = DatagramSocket(port)
                s1.soTimeout = 500
                s1.receiveBufferSize = 65536
                s2 = DatagramSocket(port + 1)
                s2.soTimeout = 1000
                rtpSocket = s1
                rtcpSocket = s2
                localRtpPort = port
                logFn("[RTP] Bound local pair $port/${port + 1}")
                return port
            } catch (_: Exception) {
                s1?.close()
                s2?.close()
                port += 2
                if (port > end) port = start
            }
        }
        throw IllegalStateException("Could not bind any RTP port pair in $start..$end")
    }

    fun start(remoteIp: String, remotePort: Int, pt: Int, dtmfPt: Int = 101, dtmfNegotiatedRemote: Boolean = true) {
        dtmfNegotiated = dtmfNegotiatedRemote
        retarget(remoteIp, remotePort, pt, dtmfPt, dtmfNegotiatedRemote)
        if (running.compareAndSet(false, true)) {
            ssrc = Random.nextInt()
            seqNum.set(Random.nextInt(1, 30000))
            timestamp.set(Random.nextInt(1, 100000))
            txPackets.set(0)
            rxPackets.set(0)
            rxLost.set(0)
            rxLastMs.set(0)
            rxGapCount.set(0)
            rxMaxGapMs.set(0)
            rxIgnoredPtPackets.set(0)
            dtmfTxCount.set(0)
            jbPlcFrames.set(0)
            audioUnderruns.set(0)
            seenIgnoredPts.clear()
            dtmfQueue.clear()
            activeDtmfHeld = false
            inbandDtmfActiveCode = -1
            inbandDtmfRemainingFrames = 0
            inbandDtmfSampleOffset = 0L
            onHold = false
            softwareDsp.reset()
            rxLeveler.reset()
            jitterBuffer.reset()
            plc.reset()
            if (debugRxCapture) startDebugCapture()
            if (autoRecordCalls) callRecorder.start(recordingNumber, recordStereo, recordFormat)
            txRrCount.set(0)
            txRrLastMs.set(0)
            txPeerLost.set(-1)
            txPeerFracPct.set(-1)
            lastRxSeq = -1
            lastRxSsrc = 0
            rxCycles = 0
            startedAtMs = System.currentTimeMillis()
            applyAudioMode()
            startAudioStreams()
            startNetworkThreads()
            try {
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            } catch (_: Exception) {}
            logFn("[RTP] Started full-duplex PT=$pt DTMF=$dtmfPayloadType ssrc=0x${Integer.toHexString(ssrc)} ($localRtpPort <-> $remoteIp:$remotePort)")
        }
    }

    fun retarget(remoteIp: String, remotePort: Int, pt: Int, dtmfPt: Int = dtmfPayloadType, dtmfNegotiatedRemote: Boolean = dtmfNegotiated) {
        val addr = InetAddress.getByName(remoteIp)
        remoteAddr = addr
        remoteRtpPort = remotePort
        remoteRtcpPort = remotePort + 1
        payloadType = pt
        dtmfPayloadType = if (dtmfPt in 96..127) dtmfPt else 101
        dtmfNegotiated = dtmfNegotiatedRemote
        logFn("[RTP] Peer -> $remoteIp:$remotePort (RTCP ${remotePort + 1}) PT=$pt DTMF=$dtmfPayloadType neg=$dtmfNegotiatedRemote")
    }

    fun playDtmf(digit: Char, forceInband: Boolean = false) {
        val code = dtmfEventCode(digit)
        if (code < 0) {
            logFn("[DTMF] Ignored unsupported char '$digit'")
            return
        }
        if (forceInband || inbandDtmfMode) {
            inbandDtmfActiveCode = code
            inbandDtmfRemainingFrames = 8 // 160 ms
            inbandDtmfSampleOffset = 0L
            dtmfTxCount.incrementAndGet()
            logFn("[DTMF] Queued IN-BAND digit='$digit' event=$code")
            return
        }
        activeDtmfHeld = true
        dtmfQueue.offer(code)
        logFn("[DTMF] Queued digit='$digit' event=$code pt=$dtmfPayloadType")
    }

    fun stopDtmf() {
        activeDtmfHeld = false
    }

    fun isRecording(): Boolean = callRecorder.isRecording()

    fun startRecordingNow(): Boolean {
        if (!running.get() || callRecorder.isRecording()) return callRecorder.isRecording()
        callRecorder.start(recordingNumber, recordStereo, recordFormat)
        return callRecorder.isRecording()
    }

    fun stopRecordingNow() {
        if (callRecorder.isRecording()) {
            callRecorder.stop(recordingAutoDeleteDays)
        }
    }

    private fun dtmfEventCode(digit: Char): Int = when (digit.uppercaseChar()) {
        in '0'..'9' -> digit - '0'
        '*' -> 10
        '#' -> 11
        in 'A'..'D' -> 12 + (digit.uppercaseChar() - 'A')
        else -> -1
    }

    private fun dtmfCodeToChar(code: Int): Char = when (code) {
        in 0..9 -> ('0' + code)
        10 -> '*'
        11 -> '#'
        in 12..15 -> ('A' + (code - 12))
        else -> '?'
    }

    fun switchLocalPort(newEvenPort: Int): Int {
        val wasRunning = running.get()
        val oldRtp = rtpSocket
        val oldRtcp = rtcpSocket
        val bound = bindPortPair(newEvenPort)
        if (oldRtp != rtpSocket) oldRtp?.close()
        if (oldRtcp != rtcpSocket) oldRtcp?.close()
        txRrLastMs.set(0)
        txRrCount.set(0)
        if (wasRunning) {
            logFn("[RTP] Swapped local port -> $bound/${bound + 1}")
        }
        return bound
    }

    fun setMuted(value: Boolean) {
        muted.set(value)
    }

    fun isMuted(): Boolean = muted.get()

    fun setSpeaker(value: Boolean) {
        speakerOn.set(value)
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = value
        logFn("[AUDIO] Speakerphone=${if (value) "ON" else "OFF"}")
    }

    fun isSpeakerOn(): Boolean = speakerOn.get()

    fun stats(): IraMediaStats {
        val now = System.currentTimeMillis()
        val rxAge = rxLastMs.get().let { if (it > 0) now - it else -1L }
        val rrAge = txRrLastMs.get().let { if (it > 0) now - it else -1L }
        val peer = remoteAddr?.hostAddress?.let { "$it:$remoteRtpPort" } ?: "-"
        val jb = jitterBuffer.stats()
        return IraMediaStats(
            localRtpPort = localRtpPort,
            remotePeer = peer,
            payloadType = payloadType,
            txPackets = txPackets.get(),
            rxPackets = rxPackets.get(),
            rxLost = rxLost.get(),
            rxLastAgeMs = rxAge,
            txRrCount = txRrCount.get(),
            txRrLastAgeMs = rrAge,
            txPeerLost = txPeerLost.get(),
            txPeerFracPct = txPeerFracPct.get(),
            micPeak = micPeak.get(),
            spkPeak = spkPeak.get(),
            rxGapCount = rxGapCount.get(),
            rxMaxGapMs = rxMaxGapMs.get(),
            rxIgnoredPtPackets = rxIgnoredPtPackets.get(),
            dtmfTxCount = dtmfTxCount.get(),
            jbDepthMs = jb.depthFrames * 20,
            jbTargetMs = jb.targetPrefetchFrames * 20,
            jbDiscards = jb.discardedFrames,
            jbPlcFrames = jbPlcFrames.get(),
            audioUnderruns = audioUnderruns.get(),
            running = running.get()
        )
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        dtmfQueue.clear()
        activeDtmfHeld = false
        stopAudioStreams()
        closeSockets()
        val oldThreads = listOfNotNull(txThread, rxThread, playThread, rtcpRxThread, rtcpTxThread)
        oldThreads.forEach { it.interrupt() }
        oldThreads.forEach { try { it.join(250) } catch (_: Exception) {} }
        txThread = null
        rxThread = null
        playThread = null
        rtcpRxThread = null
        rtcpTxThread = null
        stopDebugCapture()
        callRecorder.stop(recordingAutoDeleteDays)
        if (wasRunning) {
            val jb = jitterBuffer.stats()
            try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) } catch (_: Exception) {}
            try {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
                audioManager.mode = AudioManager.MODE_NORMAL
            } catch (_: Exception) {}
            logFn("[RTP] Stopped (TX=${txPackets.get()} RX=${rxPackets.get()} lost=${rxLost.get()} gap=${rxGapCount.get()} maxGap=${rxMaxGapMs.get()}ms ignPT=${rxIgnoredPtPackets.get()} dtmf=${dtmfTxCount.get()} jbDrop=${jb.discardedFrames} jbLate=${jb.latePackets} jbMiss=${jb.missingFrames} jbBurst=${jb.maxBurstSeen} plc=${jbPlcFrames.get()} ur=${audioUnderruns.get()} RR=${txRrCount.get()})")
        }
    }

    private fun applyAudioMode() {
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = speakerOn.get()
        } catch (e: Exception) {
            logFn("[AUDIO] Mode warn: ${e.message}")
        }
    }

    private fun restartAudioStreams() {
        Thread({
            synchronized(audioLock) {
                stopAudioStreams()
                applyAudioMode()
                if (running.get()) startAudioStreams()
            }
        }, "IraAudioRebind").start()
    }

    private fun startAudioStreams() {
        synchronized(audioLock) {
            if (!audioRunning.compareAndSet(false, true)) return
            val sampleRate = 8000
            val minRec = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(160 * 2 * 4)
            val recBuf = (minRec * 2).coerceAtLeast(3200)

            var rec: AudioRecord? = null
            val srcOrder = if (useVoiceCommSource) {
                intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)
            } else {
                intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            }
            for (src in srcOrder) {
                try {
                    val r = AudioRecord(src, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, recBuf)
                    if (r.state == AudioRecord.STATE_INITIALIZED) {
                        rec = r
                        logFn("[AUDIO] AudioRecord opened (src=$src, buf=$recBuf)")
                        break
                    } else {
                        r.release()
                    }
                } catch (e: Exception) {
                    logFn("[AUDIO] AudioRecord src=$src fail: ${e.message}")
                }
            }
            if (rec != null) {
                var aecActual = false
                var nsActual = false
                var agcActual = false
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply {
                            enabled = enableAec
                            aecActual = enabled
                        }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(rec.audioSessionId)?.apply {
                            enabled = enableNoiseSuppressor
                            nsActual = enabled
                        }
                    }
                    if (AutomaticGainControl.isAvailable()) {
                        agc = AutomaticGainControl.create(rec.audioSessionId)?.apply {
                            enabled = enableAgc
                            agcActual = enabled
                        }
                    }
                } catch (_: Exception) {}
                aecActive = aecActual
                nsActive = nsActual
                agcActive = agcActual
                logFn("[AUDIO] DSP AEC=$aecActual (cfg=$enableAec) NS=$nsActual (cfg=$enableNoiseSuppressor) AGC=$agcActual (cfg=$enableAgc) swFb=$enableSoftwareDspFallback micGain=${micGainPercent}% spkGain=${speakerGainPercent}% voiceComm=$useVoiceCommSource")
                try {
                    rec.startRecording()
                } catch (e: Exception) {
                    logFn("[AUDIO] startRecording err: ${e.message}")
                }
                audioRecord = rec
            } else {
                logFn("[AUDIO] ERROR: No AudioRecord initialized (check RECORD_AUDIO permission)")
            }

            val minPlay = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(160 * 2 * 4)
            val mult = playBufferMultiplier.coerceIn(2, 4)
            val playBuf = if (enableJitterBuffer) {
                // With adaptive jitter buffer owning network delay, keep hardware AudioTrack DMA cushion small.
                if (mult <= 2) minPlay else (minPlay * 2).coerceAtLeast(2560)
            } else {
                val floorBytes = if (mult <= 2) 2560 else 4800
                (minPlay * mult).coerceAtLeast(floorBytes)
            }
            try {
                val trk = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(playBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                trk.play()
                audioTrack = trk
                logFn("[AUDIO] AudioTrack opened (buf=$playBuf mult=${mult}x jb=$enableJitterBuffer plc=$enablePlc, session=${trk.audioSessionId})")
            } catch (e: Exception) {
                logFn("[AUDIO] AudioTrack fail: ${e.message}")
            }
        }
    }

    private fun stopAudioStreams() {
        synchronized(audioLock) {
            audioRunning.set(false)
            try { aec?.release() } catch (_: Exception) {}
            try { ns?.release() } catch (_: Exception) {}
            try { agc?.release() } catch (_: Exception) {}
            aec = null; ns = null; agc = null
            aecActive = false; nsActive = false; agcActive = false
            audioRecord?.let {
                try { it.stop() } catch (_: Exception) {}
                try { it.release() } catch (_: Exception) {}
            }
            audioRecord = null
            audioTrack?.let {
                try { it.pause() } catch (_: Exception) {}
                try { it.flush() } catch (_: Exception) {}
                try { it.stop() } catch (_: Exception) {}
                try { it.release() } catch (_: Exception) {}
            }
            audioTrack = null
        }
    }

    private fun startNetworkThreads() {
        txThread = Thread({ runRtpTx() }, "IraRtpTx").apply { start() }
        rxThread = Thread({ runRtpRx() }, "IraRtpRx").apply { start() }
        if (enableJitterBuffer) {
            playThread = Thread({ runAudioPlay() }, "IraAudioPlay").apply { start() }
        }
        rtcpRxThread = Thread({ runRtcpRx() }, "IraRtcpRx").apply { start() }
        rtcpTxThread = Thread({ runRtcpTx() }, "IraRtcpTx").apply { start() }
    }

    private fun runRtpTx() {
        if (urgentAudioPriority) {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Exception) {}
        }
        val pcm = ShortArray(160)
        val pkt = ByteArray(12 + 160)
        val dtmfPkt = ByteArray(16)
        var activeEvent = -1
        var eventStartTs = 0
        var eventFrames = 0
        var eventPt = 101
        var interToneGapFrames = 0
        var nextNs = System.nanoTime()
        while (running.get()) {
            // Always drain AudioRecord even while sending DTMF/muted/held so capture buffer never lags afterward.
            val suppressMic = muted.get() || onHold
            val readCount = if (suppressMic) {
                val r = audioRecord
                if (r != null && r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    r.read(pcm, 0, 160, AudioRecord.READ_BLOCKING)
                }
                pcm.fill(0)
                160
            } else {
                val r = audioRecord
                if (r != null && r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    val n = r.read(pcm, 0, 160, AudioRecord.READ_BLOCKING)
                    if (n > 0) n else { pcm.fill(0); 160 }
                } else {
                    pcm.fill(0)
                    160
                }
            }

            if (!suppressMic && inbandDtmfRemainingFrames > 0) {
                val code = inbandDtmfActiveCode
                IraSoftwareDsp.fillInbandDtmf(pcm, readCount, code, inbandDtmfSampleOffset)
                inbandDtmfSampleOffset += readCount
                inbandDtmfRemainingFrames--
                if (inbandDtmfRemainingFrames == 0) inbandDtmfActiveCode = -1
            } else if (!suppressMic) {
                if (enableSoftwareDspFallback && !nsActive) {
                    softwareDsp.processFallbackTx(pcm, readCount)
                }
                if (micGainPercent != 100) {
                    IraSoftwareDsp.applyGain(pcm, readCount, micGainPercent)
                }
            }

            val ts = timestamp.getAndAdd(160)
            val sock = rtpSocket
            val addr = remoteAddr
            val port = remoteRtpPort

            if (activeEvent < 0 && interToneGapFrames == 0) {
                val nextEvent = dtmfQueue.poll()
                if (nextEvent != null) {
                    activeEvent = nextEvent
                    eventStartTs = ts
                    eventFrames = 0
                    eventPt = dtmfPayloadType
                }
            }

            if (activeEvent >= 0) {
                micPeak.set(0)
                if (callRecorder.isRecording()) callRecorder.pushTxFrame(ShortArray(160), 160)
                val durSamples = ((eventFrames + 1) * 160).coerceAtMost(65535)
                writeDtmfPacket(dtmfPkt, eventPt, eventStartTs, activeEvent, durSamples, marker = (eventFrames == 0), end = false)
                if (sock != null && !sock.isClosed && addr != null && port > 0) {
                    try {
                        sock.send(DatagramPacket(dtmfPkt, dtmfPkt.size, addr, port))
                        txPackets.incrementAndGet()
                    } catch (_: Exception) {}
                }
                eventFrames++
                val shouldEnd = eventFrames >= 8 && (!activeDtmfHeld || dtmfQueue.isNotEmpty() || eventFrames >= 50)
                if (shouldEnd) {
                    // RFC 4733 §2.5.1.4: repeat final E=1 packet 3x for UDP loss resilience.
                    val finalDur = (eventFrames * 160).coerceAtMost(65535)
                    repeat(3) {
                        writeDtmfPacket(dtmfPkt, eventPt, eventStartTs, activeEvent, finalDur, marker = false, end = true)
                        if (sock != null && !sock.isClosed && addr != null && port > 0) {
                            try {
                                sock.send(DatagramPacket(dtmfPkt, dtmfPkt.size, addr, port))
                                txPackets.incrementAndGet()
                            } catch (_: Exception) {}
                        }
                    }
                    dtmfTxCount.incrementAndGet()
                    logFn("[DTMF] TX RFC4733 digit='${dtmfCodeToChar(activeEvent)}' event=$activeEvent pt=$eventPt dur=$finalDur frames=$eventFrames")
                    activeEvent = -1
                    interToneGapFrames = 2
                }
            } else {
                if (interToneGapFrames > 0) interToneGapFrames--

                var peak = 0
                for (i in 0 until readCount) {
                    val v = abs(pcm[i].toInt())
                    if (v > peak) peak = v
                }
                micPeak.set(peak)
                // Do not record microphone audio while the call is placed on hold (matches MicroSIP).
                if (!onHold && callRecorder.isRecording()) callRecorder.pushTxFrame(pcm, readCount)

                val pt = payloadType
                pkt[0] = 0x80.toByte()
                pkt[1] = (pt and 0x7F).toByte()
                val seq = seqNum.getAndIncrement() and 0xFFFF
                pkt[2] = (seq shr 8).toByte()
                pkt[3] = (seq and 0xFF).toByte()
                pkt[4] = (ts shr 24).toByte()
                pkt[5] = (ts shr 16).toByte()
                pkt[6] = (ts shr 8).toByte()
                pkt[7] = (ts and 0xFF).toByte()
                pkt[8] = (ssrc shr 24).toByte()
                pkt[9] = (ssrc shr 16).toByte()
                pkt[10] = (ssrc shr 8).toByte()
                pkt[11] = (ssrc and 0xFF).toByte()

                for (i in 0 until 160) {
                    val s = if (i < readCount) pcm[i] else 0
                    pkt[12 + i] = if (pt == 0) G711.encodeULaw(s) else G711.encodeALaw(s)
                }

                if (sock != null && !sock.isClosed && addr != null && port > 0) {
                    try {
                        sock.send(DatagramPacket(pkt, pkt.size, addr, port))
                        txPackets.incrementAndGet()
                    } catch (_: Exception) {}
                }
            }

            nextNs += 20_000_000L
            val sleepNs = nextNs - System.nanoTime()
            if (sleepNs > 0) {
                try {
                    Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                } catch (_: InterruptedException) {
                    break
                }
            } else if (sleepNs < -100_000_000L) {
                nextNs = System.nanoTime()
            }
        }
    }

    private fun writeDtmfPacket(
        out: ByteArray,
        pt: Int,
        eventTs: Int,
        eventCode: Int,
        durationSamples: Int,
        marker: Boolean,
        end: Boolean
    ) {
        val seq = seqNum.getAndIncrement() and 0xFFFF
        out[0] = 0x80.toByte()
        out[1] = ((if (marker) 0x80 else 0) or (pt and 0x7F)).toByte()
        out[2] = (seq shr 8).toByte()
        out[3] = (seq and 0xFF).toByte()
        out[4] = (eventTs shr 24).toByte()
        out[5] = (eventTs shr 16).toByte()
        out[6] = (eventTs shr 8).toByte()
        out[7] = (eventTs and 0xFF).toByte()
        out[8] = (ssrc shr 24).toByte()
        out[9] = (ssrc shr 16).toByte()
        out[10] = (ssrc shr 8).toByte()
        out[11] = (ssrc and 0xFF).toByte()
        out[12] = (eventCode and 0xFF).toByte()
        out[13] = ((if (end) 0x80 else 0) or 10).toByte()
        out[14] = (durationSamples shr 8).toByte()
        out[15] = (durationSamples and 0xFF).toByte()
    }

    private fun runRtpRx() {
        if (urgentAudioPriority) {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Exception) {}
        }
        val buf = ByteArray(1500)
        val pcm = ShortArray(320)
        val dp = DatagramPacket(buf, buf.size)
        while (running.get()) {
            val sock = rtpSocket
            if (sock == null || sock.isClosed) {
                try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                continue
            }
            try {
                sock.receive(dp)
                val len = dp.length
                if (len <= 12) continue
                val version = (buf[0].toInt() shr 6) and 0x03
                if (version != 2) continue
                val cc = buf[0].toInt() and 0x0F
                val hasExt = (buf[0].toInt() and 0x10) != 0
                val pt = buf[1].toInt() and 0x7F
                val seq = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
                val rtpTs = ByteBuffer.wrap(buf, 4, 4).int
                val pktSsrc = ByteBuffer.wrap(buf, 8, 4).int
                var offset = 12 + cc * 4
                if (hasExt && len >= offset + 4) {
                    val extWords = ((buf[offset + 2].toInt() and 0xFF) shl 8) or (buf[offset + 3].toInt() and 0xFF)
                    offset += 4 + extWords * 4
                }
                if (offset >= len) continue
                if (pt != 0 && pt != 8) {
                    rxIgnoredPtPackets.incrementAndGet()
                    if (seenIgnoredPts.add(pt)) {
                        logFn("[RTP-RX] Ignored non-G711 PT=$pt len=${len - offset}")
                    }
                    continue
                }

                if (lastRxSeq != -1 && pktSsrc == lastRxSsrc) {
                    val diff = (seq - lastRxSeq) and 0xFFFF
                    if (diff in 2..1000) {
                        rxLost.addAndGet((diff - 1).toLong())
                    }
                    if (seq < lastRxSeq && lastRxSeq - seq > 32768) rxCycles++
                }
                lastRxSeq = seq
                lastRxSsrc = pktSsrc
                rxPackets.incrementAndGet()
                val nowMs = System.currentTimeMillis()
                val prevMs = rxLastMs.getAndSet(nowMs)
                val gap = if (prevMs > 0L) nowMs - prevMs else 0L
                if (gap > 120L) {
                    rxGapCount.incrementAndGet()
                    var curMax = rxMaxGapMs.get()
                    while (gap > curMax && !rxMaxGapMs.compareAndSet(curMax, gap)) {
                        curMax = rxMaxGapMs.get()
                    }
                }

                val samples = (len - offset).coerceAtMost(pcm.size)
                var peak = 0
                for (i in 0 until samples) {
                    val s = if (pt == 0) G711.decodeULaw(buf[offset + i]) else G711.decodeALaw(buf[offset + i])
                    pcm[i] = s
                    val v = abs(s.toInt())
                    if (v > peak) peak = v
                }

                if (debugRxCapture) {
                    recordDebugRx(nowMs, seq, rtpTs, pt, pcm, samples, gap, peak)
                }

                if (enableJitterBuffer && samples <= IraJitterBuffer.FRAME_SIZE) {
                    jitterBuffer.put(seq, pktSsrc, pcm, samples)
                    if (rxPackets.get() == 1L) {
                        logFn("[AUDIO] RX routed into adaptive jitter buffer (PLC=$enablePlc)")
                    }
                } else {
                    rxLeveler.processRx(pcm, samples)
                    if (callRecorder.isRecording()) callRecorder.pushRxFrame(pcm, samples)
                    spkPeak.set(peak)
                    val trk = audioTrack
                    val wr = trk?.write(pcm, 0, samples) ?: -99
                    if (trk != null) audioUnderruns.set(trk.underrunCount)
                    if (rxPackets.get() == 1L || wr < 0) {
                        logFn("[AUDIO] AudioTrack write=$wr samples=$samples (direct)")
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
            } catch (e: Exception) {
                if (running.get() && sock === rtpSocket) {
                    Log.w("IraSip", "RTP RX err: ${e.message}")
                }
            }
        }
    }

    /**
     * Hardware-clocked playback thread (NO Thread.sleep pacing!).
     * Blocking AudioTrack.write(WRITE_BLOCKING) paces every 20 ms frame cleanly to the audio HAL clock.
     */
    private fun runAudioPlay() {
        if (urgentAudioPriority) {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Exception) {}
        }
        val playPcm = ShortArray(IraJitterBuffer.FRAME_SIZE)
        var loggedFirst = false
        while (running.get()) {
            val trk = audioTrack
            if (trk == null || trk.playState != AudioTrack.PLAYSTATE_PLAYING) {
                try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                continue
            }
            when (jitterBuffer.get(playPcm)) {
                IraJitterBuffer.Result.OK -> {
                    if (enablePlc) plc.addGoodFrame(playPcm)
                }
                IraJitterBuffer.Result.MISSING -> {
                    if (enablePlc) {
                        plc.concealMissingFrame(playPcm)
                        jbPlcFrames.incrementAndGet()
                    } else {
                        playPcm.fill(0)
                    }
                }
                IraJitterBuffer.Result.ZERO_PREFETCH, IraJitterBuffer.Result.EMPTY -> {
                    playPcm.fill(0)
                }
            }

            rxLeveler.processRx(playPcm, IraJitterBuffer.FRAME_SIZE)

            if (speakerGainPercent != 100) {
                IraSoftwareDsp.applyGain(playPcm, IraJitterBuffer.FRAME_SIZE, speakerGainPercent)
            }

            var peak = 0
            for (i in 0 until IraJitterBuffer.FRAME_SIZE) {
                val v = abs(playPcm[i].toInt())
                if (v > peak) peak = v
            }
            spkPeak.set(peak)
            if (callRecorder.isRecording()) callRecorder.pushRxFrame(playPcm, IraJitterBuffer.FRAME_SIZE)

            val wr = try {
                trk.write(playPcm, 0, IraJitterBuffer.FRAME_SIZE, AudioTrack.WRITE_BLOCKING)
            } catch (_: Exception) {
                break
            }
            audioUnderruns.set(try { trk.underrunCount } catch (_: Exception) { 0 })
            if (!loggedFirst || wr < 0) {
                loggedFirst = true
                logFn("[AUDIO] IraAudioPlay write=$wr (hardware-clocked JB, ur=${audioUnderruns.get()})")
            }
            if (wr < 0) break
        }
    }

    private fun startDebugCapture() {
        synchronized(captureLock) {
            stopDebugCapture()
            try {
                val dir = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "debug_rx")
                dir.mkdirs()
                val wav = File(dir, "rx_decoded.wav")
                val csv = File(dir, "rx_packets.csv")
                val ws = BufferedOutputStream(FileOutputStream(wav, false), 8192)
                ws.write(ByteArray(44)) // Placeholder WAV header updated on stop.
                val cs = BufferedWriter(FileWriter(csv, false), 8192)
                cs.write("ts_ms,seq,rtp_ts,pt,samples,gap_ms,underruns,jb_depth,spk_peak,mic_peak\n")
                wavOut = ws
                csvOut = cs
                captureWavFile = wav
                captureDataBytes = 0L
                captureFrames = 0
                logFn("[DEBUG-RX] Capturing up to 60s -> ${dir.absolutePath}")
            } catch (e: Exception) {
                logFn("[DEBUG-RX] Open fail: ${e.message}")
            }
        }
    }

    private fun recordDebugRx(
        nowMs: Long,
        seq: Int,
        rtpTs: Int,
        pt: Int,
        pcm: ShortArray,
        samples: Int,
        gapMs: Long,
        peak: Int
    ) {
        synchronized(captureLock) {
            val ws = wavOut ?: return
            val cs = csvOut ?: return
            if (captureFrames >= 3000) return // Auto-cap at 60 s (3000 * 20 ms).
            try {
                val pcmBytes = ByteArray(samples * 2)
                for (i in 0 until samples) {
                    val v = pcm[i].toInt()
                    pcmBytes[i * 2] = (v and 0xFF).toByte()
                    pcmBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                ws.write(pcmBytes)
                captureDataBytes += pcmBytes.size
                captureFrames++
                val jbDepth = jitterBuffer.stats().depthFrames
                cs.write("$nowMs,$seq,$rtpTs,$pt,$samples,$gapMs,${audioUnderruns.get()},$jbDepth,$peak,${micPeak.get()}\n")
            } catch (_: Exception) {}
        }
    }

    private fun stopDebugCapture() {
        synchronized(captureLock) {
            val ws = wavOut
            val cs = csvOut
            val wav = captureWavFile
            wavOut = null
            csvOut = null
            captureWavFile = null
            try { cs?.flush(); cs?.close() } catch (_: Exception) {}
            try { ws?.flush(); ws?.close() } catch (_: Exception) {}
            if (wav != null && wav.exists() && captureDataBytes > 0L) {
                try {
                    RandomAccessFile(wav, "rw").use { raf ->
                        writeWavHeader(raf, captureDataBytes, 8000, 1, 16)
                    }
                    logFn("[DEBUG-RX] Saved ${wav.name} ($captureDataBytes B, $captureFrames frames)")
                } catch (e: Exception) {
                    logFn("[DEBUG-RX] Header write err: ${e.message}")
                }
            }
        }
    }

    private fun writeWavHeader(raf: RandomAccessFile, dataLen: Long, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val hdr = ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt((36L + dataLen).toInt())
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1) // PCM
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(byteRate)
        hdr.putShort(blockAlign.toShort())
        hdr.putShort(bitsPerSample.toShort())
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(dataLen.toInt())
        raf.seek(0)
        raf.write(hdr.array())
    }

    private fun runRtcpRx() {
        val buf = ByteArray(1500)
        val dp = DatagramPacket(buf, buf.size)
        var loggedSrNoRr = false
        while (running.get()) {
            val sock = rtcpSocket
            if (sock == null || sock.isClosed) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                continue
            }
            try {
                sock.receive(dp)
                val totalLen = dp.length
                var off = 0
                while (off + 4 <= totalLen) {
                    val v = (buf[off].toInt() shr 6) and 0x03
                    if (v != 2) break
                    val rc = buf[off].toInt() and 0x1F
                    val pt = buf[off + 1].toInt() and 0xFF
                    val lenWords = ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)
                    val pktBytes = (lenWords + 1) * 4
                    if (off + pktBytes > totalLen) break

                    if (pt == 200 || pt == 201) {
                        val rbStart = off + (if (pt == 200) 28 else 8)
                        var matched = false
                        for (i in 0 until rc) {
                            val bOff = rbStart + i * 24
                            if (bOff + 24 > off + pktBytes) break
                            val srcSsrc = ByteBuffer.wrap(buf, bOff, 4).int
                            if (srcSsrc == ssrc) {
                                matched = true
                                val frac = buf[bOff + 4].toInt() and 0xFF
                                val fracPct = (frac * 100) / 256
                                var lost24 = ((buf[bOff + 5].toInt() and 0xFF) shl 16) or
                                    ((buf[bOff + 6].toInt() and 0xFF) shl 8) or
                                    (buf[bOff + 7].toInt() and 0xFF)
                                if ((lost24 and 0x800000) != 0) lost24 -= 0x1000000
                                val hiSeq = ByteBuffer.wrap(buf, bOff + 8, 4).int
                                txPeerFracPct.set(fracPct)
                                txPeerLost.set(lost24)
                                val cnt = txRrCount.incrementAndGet()
                                txRrLastMs.set(System.currentTimeMillis())
                                if (cnt == 1L || cnt % 3L == 0L || fracPct >= txLossHealPct) {
                                    logFn("[RTCP-RR] BSNL CONFIRMS TX! frac=${fracPct}% lost=$lost24 hiSeq=$hiSeq (from ${dp.address.hostAddress}:${dp.port})")
                                }
                                if (fracPct >= txLossHealPct && txPackets.get() >= 150L) {
                                    onFastTxStall("fast-high-tx-loss-${fracPct}pct")
                                }
                            }
                        }
                        if (!matched && fastRc0HealEnabled && txPackets.get() >= 100L && txRrCount.get() == 0L) {
                            if (!loggedSrNoRr) {
                                loggedSrNoRr = true
                                logFn("[RTCP] Got PT=$pt RC=$rc after ${txPackets.get()} TX -> FAST HEAL!")
                            }
                            onFastTxStall("fast-rc0")
                        }
                    }
                    off += pktBytes
                }
            } catch (_: java.net.SocketTimeoutException) {
            } catch (_: Exception) {}
        }
    }

    private fun runRtcpTx() {
        while (running.get()) {
            try { Thread.sleep(5000) } catch (_: InterruptedException) { break }
            val sock = rtcpSocket ?: continue
            val addr = remoteAddr ?: continue
            val port = remoteRtcpPort
            if (sock.isClosed || port <= 0) continue
            try {
                val sr = ByteBuffer.allocate(28)
                sr.put(0x80.toByte())
                sr.put(200.toByte())
                sr.putShort(6)
                sr.putInt(ssrc)
                val nowMs = System.currentTimeMillis()
                val ntpSec = (nowMs / 1000L) + 2208988800L
                val ntpFrac = ((nowMs % 1000L) * 0x100000000L) / 1000L
                sr.putInt(ntpSec.toInt())
                sr.putInt(ntpFrac.toInt())
                sr.putInt(timestamp.get())
                val pkts = txPackets.get().toInt()
                sr.putInt(pkts)
                sr.putInt(pkts * 160)
                val bytes = sr.array()
                sock.send(DatagramPacket(bytes, bytes.size, addr, port))
            } catch (_: Exception) {}
        }
    }

    private fun closeSockets() {
        try { rtpSocket?.close() } catch (_: Exception) {}
        try { rtcpSocket?.close() } catch (_: Exception) {}
        rtpSocket = null
        rtcpSocket = null
    }
}
