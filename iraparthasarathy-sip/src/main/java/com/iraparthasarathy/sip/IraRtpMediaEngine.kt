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
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.random.Random

/**
 * Full-duplex G.711 RTP/RTCP media engine tuned for BSNL FTTH voice VLAN.
 *
 * Uses direct AudioTrack writes (no Thread.sleep jitter loop) with 4x buffer sizing,
 * fresh random SSRC/seq/timestamp per call, external-only AudioDeviceCallback rebinding,
 * and exact RTCP Receiver Report (RR) SSRC parsing to detect silent one-way TX stalls.
 */
class IraRtpMediaEngine(
    context: Context,
    private val logFn: (String) -> Unit,
    private val onFastTxStall: (String) -> Unit = {}
) {
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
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

    @Volatile private var rtpSocket: DatagramSocket? = null
    @Volatile private var rtcpSocket: DatagramSocket? = null
    @Volatile var localRtpPort: Int = 0
        private set

    @Volatile private var remoteAddr: InetAddress? = null
    @Volatile private var remoteRtpPort: Int = 0
    @Volatile private var remoteRtcpPort: Int = 0
    @Volatile private var payloadType: Int = 8

    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    private var txThread: Thread? = null
    private var rxThread: Thread? = null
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

    fun start(remoteIp: String, remotePort: Int, pt: Int) {
        retarget(remoteIp, remotePort, pt)
        if (running.compareAndSet(false, true)) {
            ssrc = Random.nextInt()
            seqNum.set(Random.nextInt(1, 30000))
            timestamp.set(Random.nextInt(1, 100000))
            txPackets.set(0)
            rxPackets.set(0)
            rxLost.set(0)
            rxLastMs.set(0)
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
            logFn("[RTP] Started full-duplex PT=$pt ssrc=0x${Integer.toHexString(ssrc)} ($localRtpPort <-> $remoteIp:$remotePort)")
        }
    }

    fun retarget(remoteIp: String, remotePort: Int, pt: Int) {
        val addr = InetAddress.getByName(remoteIp)
        remoteAddr = addr
        remoteRtpPort = remotePort
        remoteRtcpPort = remotePort + 1
        payloadType = pt
        logFn("[RTP] Peer -> $remoteIp:$remotePort (RTCP ${remotePort + 1}) PT=$pt")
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
            running = running.get()
        )
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        stopAudioStreams()
        closeSockets()
        val oldThreads = listOfNotNull(txThread, rxThread, rtcpRxThread, rtcpTxThread)
        oldThreads.forEach { it.interrupt() }
        oldThreads.forEach { try { it.join(250) } catch (_: Exception) {} }
        txThread = null
        rxThread = null
        rtcpRxThread = null
        rtcpTxThread = null
        if (wasRunning) {
            try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) } catch (_: Exception) {}
            try {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
                audioManager.mode = AudioManager.MODE_NORMAL
            } catch (_: Exception) {}
            logFn("[RTP] Stopped (TX=${txPackets.get()} RX=${rxPackets.get()} lost=${rxLost.get()} RR=${txRrCount.get()})")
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
            for (src in intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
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
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                    }
                } catch (_: Exception) {}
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
            val playBuf = (minPlay * 4).coerceAtLeast(4800)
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
                logFn("[AUDIO] AudioTrack opened (buf=$playBuf, session=${trk.audioSessionId})")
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
            aec = null; ns = null
            audioRecord?.let {
                try { it.stop() } catch (_: Exception) {}
                try { it.release() } catch (_: Exception) {}
            }
            audioRecord = null
            audioTrack?.let {
                try { it.stop() } catch (_: Exception) {}
                try { it.release() } catch (_: Exception) {}
            }
            audioTrack = null
        }
    }

    private fun startNetworkThreads() {
        txThread = Thread({ runRtpTx() }, "IraRtpTx").apply { start() }
        rxThread = Thread({ runRtpRx() }, "IraRtpRx").apply { start() }
        rtcpRxThread = Thread({ runRtcpRx() }, "IraRtcpRx").apply { start() }
        rtcpTxThread = Thread({ runRtcpTx() }, "IraRtcpTx").apply { start() }
    }

    private fun runRtpTx() {
        val pcm = ShortArray(160)
        val pkt = ByteArray(12 + 160)
        var nextNs = System.nanoTime()
        while (running.get()) {
            val readCount = if (muted.get()) {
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

            var peak = 0
            for (i in 0 until readCount) {
                val v = abs(pcm[i].toInt())
                if (v > peak) peak = v
            }
            micPeak.set(peak)

            val pt = payloadType
            pkt[0] = 0x80.toByte()
            pkt[1] = (pt and 0x7F).toByte()
            val seq = seqNum.getAndIncrement() and 0xFFFF
            pkt[2] = (seq shr 8).toByte()
            pkt[3] = (seq and 0xFF).toByte()
            val ts = timestamp.getAndAdd(160)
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

            val sock = rtpSocket
            val addr = remoteAddr
            val port = remoteRtpPort
            if (sock != null && !sock.isClosed && addr != null && port > 0) {
                try {
                    sock.send(DatagramPacket(pkt, pkt.size, addr, port))
                    txPackets.incrementAndGet()
                } catch (_: Exception) {}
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

    private fun runRtpRx() {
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
                val pktSsrc = ByteBuffer.wrap(buf, 8, 4).int
                var offset = 12 + cc * 4
                if (hasExt && len >= offset + 4) {
                    val extWords = ((buf[offset + 2].toInt() and 0xFF) shl 8) or (buf[offset + 3].toInt() and 0xFF)
                    offset += 4 + extWords * 4
                }
                if (offset >= len) continue
                if (pt != 0 && pt != 8) continue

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
                rxLastMs.set(System.currentTimeMillis())

                val samples = (len - offset).coerceAtMost(pcm.size)
                var peak = 0
                for (i in 0 until samples) {
                    val s = if (pt == 0) G711.decodeULaw(buf[offset + i]) else G711.decodeALaw(buf[offset + i])
                    pcm[i] = s
                    val v = abs(s.toInt())
                    if (v > peak) peak = v
                }
                spkPeak.set(peak)
                val trk = audioTrack
                val wr = trk?.write(pcm, 0, samples) ?: -99
                if (rxPackets.get() == 1L || wr < 0) {
                    logFn("[AUDIO] AudioTrack write=$wr samples=$samples (direct)")
                }
            } catch (_: java.net.SocketTimeoutException) {
            } catch (e: Exception) {
                if (running.get() && sock === rtpSocket) {
                    Log.w("IraSip", "RTP RX err: ${e.message}")
                }
            }
        }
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
