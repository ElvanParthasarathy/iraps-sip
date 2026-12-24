package com.iraparthasarathy.sip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * IraParthasarathy SIP Engine — pluggable, pure-Kotlin self-healing SIP/RTP engine
 * built specifically for BSNL FTTH private voice VLAN calling on Android.
 *
 * Key guarantees:
 * - Automatic Via / Contact / SDP c=IN IP4 rewrite from server Via received=/rport=
 * - Fresh ephemeral SIP port + REGISTER on Wi-Fi drop/reconnect/IP change
 * - Rolling RTP port pool + fresh random SSRC/seq/timestamp per call
 * - Exact RTCP-RR SSRC verification + automatic mid-call re-INVITE self-healing (RC=0 / high loss)
 * - Exact CANCEL branch= matching + stray late 200 OK cleanup (ACK + BYE)
 * - Foreground Service (microphone) so Android 15/16 never silences capture on screen-off
 */
class IraSipEngine(context: Context) {

    private val appContext = context.applicationContext
    private val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val listeners = CopyOnWriteArraySet<IraSipListener>()

    @Volatile private var config: IraSipConfig = IraSipConfig()

    val media = IraRtpMediaEngine(
        appContext,
        ::log,
        onFastTxStall = { reason ->
            if (config.autoHealEnabled && callState == IraCallState.CONNECTED && healCount < config.maxAutoHeals) {
                healNow("watchdog-$reason")
            }
        }
    )

    @Volatile private var sipSocket: DatagramSocket? = null
    private var rxThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)

    @Volatile private var localIp = "0.0.0.0"
    @Volatile private var wifiGateway = ""
    @Volatile private var localSipPort = 0
    @Volatile private var natIp = ""
    @Volatile private var natPort = 0
    @Volatile private var regState = IraRegState.IDLE
    @Volatile private var regMessage = "IDLE"
    @Volatile private var regCallId = newId()
    @Volatile private var regFromTag = newTag()
    @Volatile private var regCseq = 1
    @Volatile private var regLastOkMs = 0L
    @Volatile private var regSendMs = 0L
    @Volatile private var lastRegRttMs = -1L
    @Volatile private var regDownSinceMs = 0L
    @Volatile private var regAuthRetries = 0
    @Volatile private var lastRegisterExpires = 300
    @Volatile private var lastRegisterPacket: ByteArray? = null
    @Volatile private var lastRegisterSeqTag = 0
    @Volatile private var regRetryCount = 0
    @Volatile private var networkDirty = false
    @Volatile private var wifiStatus = "WAIT"
    @Volatile private var pendingDtmfSequence: String = ""
    @Volatile private var onHoldState: Boolean = false

    private val nextRtpPort = AtomicInteger(16000)

    // Active dialog state
    @Volatile private var callState = IraCallState.IDLE
    @Volatile private var callNumber = ""
    @Volatile private var callId = ""
    @Volatile private var lastCancelledCallId = ""
    @Volatile private var localTag = ""
    @Volatile private var remoteTag = ""
    @Volatile private var remoteContactUri = ""
    @Volatile private var remoteTargetIp = ""
    @Volatile private var remoteTargetPort = 5060
    @Volatile private var callCseq = 1
    @Volatile private var lastInviteBranch = ""
    @Volatile private var callAnsweredMs = 0L
    @Volatile private var healCount = 0
    @Volatile private var lastHealMs = 0L
    @Volatile private var pendingDialAfterRegister: String? = null

    // Incoming dialog cache
    @Volatile private var incomingInviteMsg: SipMsg? = null
    @Volatile private var incomingPeerIp = ""
    @Volatile private var incomingPeerPort = 5060

    private var lastInvChallenge: AuthChallenge? = null
    private var authNc = 1

    private var keepAliveTask: ScheduledFuture<*>? = null
    private var watchdogTask: ScheduledFuture<*>? = null
    private var regRetryTask: ScheduledFuture<*>? = null
    private var rebindTask: Runnable? = null
    @Volatile private var lastNetworkHandle: Long = -1L

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wifiStatus = "WIFI UP"
            if (paused.get() || !config.autoRotateSipPortOnWifiChange) {
                publishState()
                return
            }
            val handle = network.networkHandle
            if (handle == lastNetworkHandle && !networkDirty && (regState == IraRegState.REGISTERED || regState == IraRegState.REGISTERING)) return
            lastNetworkHandle = handle
            log("[NET] Network available -> scheduling fresh SIP socket + REGISTER")
            scheduleAutoReset("wifi-available", 2000)
        }

        override fun onLost(network: Network) {
            if (network.networkHandle == lastNetworkHandle || lastNetworkHandle == -1L) {
                lastNetworkHandle = -1L
                wifiStatus = "WIFI LOST"
                localIp = "0.0.0.0"
                regState = IraRegState.NO_WIFI
                regMessage = "NO WIFI"
                networkDirty = true
                log("[NET] Network lost -> waiting for Wi-Fi")
                publishState()
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (paused.get() || !config.autoRotateSipPortOnWifiChange) return
            val newIp = linkProperties.linkAddresses
                .map { it.address }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress ?: return
            if (newIp != localIp && localIp != "0.0.0.0") {
                log("[NET] Local IP changed $localIp -> $newIp -> scheduling fresh SIP socket")
                scheduleAutoReset("ip-change", 1200)
            }
        }
    }

    fun addListener(listener: IraSipListener) {
        listeners.add(listener)
        mainHandler.post { listener.onStateChanged(snapshot()) }
    }

    fun removeListener(listener: IraSipListener) {
        listeners.remove(listener)
    }

    fun getConfig(): IraSipConfig = config

    fun configure(newConfig: IraSipConfig, reregisterIfRunning: Boolean = false) {
        config = newConfig
        media.rtpPortStart = newConfig.rtpPortStart
        media.rtpPortEnd = newConfig.rtpPortEnd
        media.fastRc0HealEnabled = newConfig.fastRc0HealEnabled
        media.txLossHealPct = newConfig.txLossHealPct
        media.playBufferMultiplier = newConfig.playBufferMultiplier
        media.enableAec = newConfig.enableAec
        media.enableNoiseSuppressor = newConfig.enableNoiseSuppressor
        media.enableAgc = newConfig.enableAgc
        media.enableSoftwareDspFallback = newConfig.enableSoftwareDspFallback
        media.micGainPercent = newConfig.micGainPercent.coerceIn(50, 200)
        media.speakerGainPercent = newConfig.speakerGainPercent.coerceIn(50, 200)
        media.useVoiceCommSource = newConfig.useVoiceCommSource
        media.urgentAudioPriority = newConfig.urgentAudioPriority
        media.enableJitterBuffer = newConfig.enableJitterBuffer
        media.enablePlc = newConfig.enablePlc
        media.debugRxCapture = newConfig.debugRxCapture
        media.inbandDtmfMode = (newConfig.dtmfMode == IraDtmfMode.INBAND)
        media.autoRecordCalls = newConfig.autoRecordCalls
        media.recordStereo = newConfig.recordStereo
        media.recordFormat = newConfig.recordFormat
        media.recordingAutoDeleteDays = newConfig.recordingAutoDeleteDays
        nextRtpPort.compareAndSet(16000, alignEven(newConfig.rtpPortStart))
        if (reregisterIfRunning && running.get() && newConfig.isConfigured && callState == IraCallState.IDLE) {
            register("config-updated")
        }
    }

    fun start(initialConfig: IraSipConfig? = null) {
        if (initialConfig != null) configure(initialConfig, reregisterIfRunning = false)
        if (!running.compareAndSet(false, true)) return

        localIp = findLocalIpv4()
        wifiGateway = findGatewayIpv4()
        wifiStatus = if (localIp != "0.0.0.0") "WIFI OK" else "NO IP"
        IraCallForegroundService.onToggleHold = { setHold(!onHoldState) }
        IraCallForegroundService.onToggleRecord = { toggleRecording() }
        lastNetworkHandle = try { cm.activeNetwork?.networkHandle ?: -1L } catch (_: Exception) { -1L }
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, networkCallback)
        } catch (e: Exception) {
            log("[NET] Callback warn: ${e.message}")
        }

        val kaSec = config.keepAliveSeconds.coerceIn(5, 120).toLong()
        var lastQuietRetryMs = 0L
        keepAliveTask = exec.scheduleAtFixedRate({
            try {
                if (!paused.get() && regState == IraRegState.REGISTERED) {
                    sendRaw("\r\n".toByteArray(), config.effectiveProxyHost, config.effectiveProxyPort)
                    val refreshMs = (config.registerExpirySeconds * 900L).coerceAtLeast(30_000L)
                    if (System.currentTimeMillis() - regLastOkMs > refreshMs) {
                        log("[REG] Refresh timer -> sending re-REGISTER")
                        sendRegister(withAuth = null, expires = config.registerExpirySeconds)
                    }
                } else if (!paused.get() && config.isConfigured && regState == IraRegState.ERROR &&
                    regMessage == "REG TIMEOUT" && wifiStatus != "WIFI LOST" && callState == IraCallState.IDLE
                ) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastQuietRetryMs >= 180_000L) {
                        lastQuietRetryMs = nowMs
                        log("[REG] Quiet backoff retry (every 3m until BSNL voice VLAN replies)")
                        register("quiet-backoff")
                    }
                }
            } catch (_: Exception) {}
        }, kaSec, kaSec, TimeUnit.SECONDS)

        watchdogTask = exec.scheduleAtFixedRate({
            try {
                runMediaWatchdog()
                publishState()
            } catch (_: Exception) {}
        }, 1, 1, TimeUnit.SECONDS)

        log("[ENGINE] ${IraBsnlPreset.ENGINE_CODENAME} v${IraBsnlPreset.ENGINE_VERSION} started")
        publishState()
    }

    fun shutdown() {
        if (!running.compareAndSet(true, false)) return
        try { cm.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}
        keepAliveTask?.cancel(true)
        watchdogTask?.cancel(true)
        regRetryTask?.cancel(true)
        try { IraCallForegroundService.stop(appContext) } catch (_: Exception) {}
        media.stop()
        closeSipSocket()
        exec.shutdownNow()
    }

    fun register(reason: String = "manual") {
        if (!config.isConfigured) {
            log("[REG] Engine not configured (missing server/username/password)")
            regState = IraRegState.ERROR
            regMessage = "MISSING CREDS"
            publishState()
            return
        }
        paused.set(false)
        rebindTask?.let { mainHandler.removeCallbacks(it) }
        rebindTask = null
        exec.execute {
            localIp = findLocalIpv4()
            wifiGateway = findGatewayIpv4()
            if (localIp == "0.0.0.0") {
                networkDirty = true
                regState = IraRegState.NO_WIFI
                regMessage = "NO WIFI"
                if (regDownSinceMs == 0L) regDownSinceMs = System.currentTimeMillis()
                log("[REG] Skip ($reason): no IPv4 yet -> waiting for Wi-Fi")
                publishState()
                return@execute
            }
            if (config.homeWifiOnly && config.homeWifiGateway.isNotBlank() && wifiGateway.isNotBlank() && wifiGateway != config.homeWifiGateway.trim()) {
                networkDirty = true
                regState = IraRegState.IDLE
                regMessage = "AWAY WIFI"
                log("[REG] Paused ($reason): current gateway $wifiGateway != home ${config.homeWifiGateway}")
                publishState()
                return@execute
            }
            natIp = ""
            natPort = 0
            regCallId = newId()
            regFromTag = newTag()
            regCseq = 1
            regAuthRetries = 0
            networkDirty = false
            openFreshSipSocket()
            log("[REG] Fresh port $localSipPort ($reason), local=$localIp, user=${config.username}")
            regState = IraRegState.REGISTERING
            regMessage = "REGISTERING..."
            publishState()
            sendRegister(withAuth = null, expires = config.registerExpirySeconds)
        }
    }

    fun unregister() {
        paused.set(true)
        regRetryTask?.cancel(false)
        lastRegisterPacket = null
        rebindTask?.let { mainHandler.removeCallbacks(it) }
        rebindTask = null
        exec.execute {
            if (callState != IraCallState.IDLE) {
                media.stop()
                callState = IraCallState.IDLE
            }
            if (regState == IraRegState.REGISTERED && sipSocket != null) {
                regCseq++
                regAuthRetries = 0
                lastRegisterExpires = 0
                sendRegister(withAuth = null, expires = 0)
                log("[REG] Sent unregister (Expires: 0)")
                try { Thread.sleep(350) } catch (_: Exception) {}
            }
            closeSipSocket()
            localSipPort = 0
            natIp = ""
            natPort = 0
            regState = IraRegState.IDLE
            regMessage = "OFF (SAFE)"
            regLastOkMs = 0L
            pendingDialAfterRegister = null
            networkDirty = true
            if (config.useForegroundService) {
                try { IraCallForegroundService.stop(appContext) } catch (_: Exception) {}
                try { IraCallForegroundService.dismissReady(appContext) } catch (_: Exception) {}
            }
            log("[ENGINE] Turned OFF cleanly (safe to use another phone)")
            publishState()
        }
    }

    fun isPaused(): Boolean = paused.get()

    fun call(rawNumber: String) {
        val trimmed = rawNumber.trim()
        val commaIdx = trimmed.indexOf(',')
        val dialPart = if (commaIdx >= 0) trimmed.substring(0, commaIdx) else trimmed
        val dtmfAfter = if (commaIdx >= 0) trimmed.substring(commaIdx) else ""
        val number = if (config.normalizeIndianNumbers) {
            IraBsnlDialPlan.normalize(dialPart)
        } else {
            dialPart.trim()
        }
        if (number.isEmpty()) return
        exec.execute {
            if (paused.get()) {
                log("[CALL] Engine is OFF — turn ON before calling")
                return@execute
            }
            if (!config.isConfigured) {
                log("[CALL] Configure SIP credentials first")
                return@execute
            }
            if (callState != IraCallState.IDLE) {
                log("[CALL] Call already active ($callState)")
                return@execute
            }
            pendingDtmfSequence = dtmfAfter
            if (dtmfAfter.isNotEmpty()) {
                log("[DTMF] Armed post-connect sequence (${dtmfAfter.length} chars)")
            }
            val regAge = if (regLastOkMs > 0) System.currentTimeMillis() - regLastOkMs else Long.MAX_VALUE
            val maxRegAge = (config.registerExpirySeconds * 860L).coerceAtLeast(30_000L)
            if (!networkDirty && regState == IraRegState.REGISTERING && sipSocket != null) {
                log("[CALL] Waiting for in-flight REGISTER before dialing $number")
                pendingDialAfterRegister = number
                return@execute
            }
            if (networkDirty || regState != IraRegState.REGISTERED || regAge > maxRegAge || sipSocket == null) {
                log("[CALL] Pre-call freshness check failed (dirty=$networkDirty reg=$regState) -> rotating port first")
                pendingDialAfterRegister = number
                register("pre-call-heal")
                return@execute
            }
            sendInitialInvite(number)
        }
    }

    fun answer() {
        exec.execute {
            val inv = incomingInviteMsg ?: return@execute
            val sdpIp = parseSdpIp(inv.body)
            val sdpPort = parseSdpPort(inv.body)
            val pt = pickPayloadType(inv.body)
            val (dtmfPt, dtmfNeg) = pickDtmfPayloadType(inv.body)
            if (sdpIp == null || sdpPort <= 0) {
                log("[CALL] Incoming INVITE missing SDP")
                return@execute
            }
            val rtpPort = media.bindPortPair(allocateRtpPort())
            val advertisedIp = effectiveIp()
            val sdp = buildSdp(advertisedIp, rtpPort)
            val toWithTag = appendTag(inv.header("To"), localTag)
            val resp = buildString {
                append("SIP/2.0 200 OK\r\n")
                inv.headers("Via").forEach { append("Via: $it\r\n") }
                append("From: ${inv.header("From")}\r\n")
                append("To: $toWithTag\r\n")
                append("Call-ID: ${inv.header("Call-ID")}\r\n")
                append("CSeq: ${inv.header("CSeq")}\r\n")
                append("Contact: <sip:${config.username}@$advertisedIp:${effectivePort()};ob>\r\n")
                append("Content-Type: application/sdp\r\n")
                append("Content-Length: ${sdp.toByteArray().size}\r\n\r\n")
                append(sdp)
            }
            sendRaw(resp.toByteArray(), incomingPeerIp, incomingPeerPort)
            media.recordingNumber = callNumber
            media.start(sdpIp, sdpPort, pt, dtmfPt, dtmfNeg)
            callState = IraCallState.CONNECTED
            onHoldState = false
            callAnsweredMs = System.currentTimeMillis()
            startForegroundIfEnabled("Connected: $callNumber", connected = true)
            incomingInviteMsg = null
            log("[CALL] Answered incoming -> $sdpIp:$sdpPort PT=$pt localRtp=$rtpPort")
            publishState()
        }
    }

    fun reject() {
        if (callState == IraCallState.RINGING_IN) hangup()
    }

    fun hangup() {
        exec.execute {
            val st = callState
            if (st == IraCallState.IDLE) return@execute
            val cfg = config
            when (st) {
                IraCallState.RINGING_IN -> {
                    val inv = incomingInviteMsg
                    if (inv != null) {
                        val resp = buildString {
                            append("SIP/2.0 486 Busy Here\r\n")
                            inv.headers("Via").forEach { append("Via: $it\r\n") }
                            append("From: ${inv.header("From")}\r\n")
                            append("To: ${appendTag(inv.header("To"), localTag)}\r\n")
                            append("Call-ID: ${inv.header("Call-ID")}\r\n")
                            append("CSeq: ${inv.header("CSeq")}\r\n")
                            append("Content-Length: 0\r\n\r\n")
                        }
                        sendRaw(resp.toByteArray(), incomingPeerIp, incomingPeerPort)
                    }
                }
                IraCallState.DIALING, IraCallState.TRYING, IraCallState.EARLY_MEDIA, IraCallState.RINGING_OUT -> {
                    val branch = lastInviteBranch.ifBlank { "z9hG4bK${newId().take(16)}" }
                    val msg = buildString {
                        append("CANCEL sip:$callNumber@${cfg.effectiveDomain} SIP/2.0\r\n")
                        append("Via: SIP/2.0/UDP ${effectiveIp()}:${effectivePort()};rport;branch=$branch\r\n")
                        append("From: <sip:${cfg.username}@${cfg.effectiveDomain}>;tag=$localTag\r\n")
                        append("To: <sip:$callNumber@${cfg.effectiveDomain}>\r\n")
                        append("Call-ID: $callId\r\n")
                        append("CSeq: $callCseq CANCEL\r\n")
                        append("Max-Forwards: 70\r\n")
                        append("Content-Length: 0\r\n\r\n")
                    }
                    sendRaw(msg.toByteArray(), cfg.effectiveProxyHost, cfg.effectiveProxyPort)
                    lastCancelledCallId = callId
                    log("[SIP] TX CANCEL (branch=$branch)")
                }
                IraCallState.CONNECTED -> sendBye()
                IraCallState.IDLE -> {}
            }
            resetCallState("hangup")
        }
    }

    fun setMuted(muted: Boolean) {
        media.setMuted(muted)
        publishState()
    }

    fun setSpeaker(enabled: Boolean) {
        media.setSpeaker(enabled)
        publishState()
    }

    fun playDtmf(digit: Char) {
        val mode = config.dtmfMode
        val useSipInfo = (mode == IraDtmfMode.SIP_INFO) || (mode == IraDtmfMode.AUTO && !media.dtmfNegotiated)
        val useInband = (mode == IraDtmfMode.INBAND)
        when {
            useSipInfo -> sendDtmfSipInfo(digit)
            useInband -> media.playDtmf(digit, forceInband = true)
            else -> media.playDtmf(digit, forceInband = false)
        }
    }

    fun stopDtmf() {
        media.stopDtmf()
    }

    fun setHold(hold: Boolean) {
        exec.execute {
            if (callState != IraCallState.CONNECTED || onHoldState == hold) return@execute
            onHoldState = hold
            media.onHold = hold
            val cfg = config
            val advIp = effectiveIp()
            val dir = if (hold) "sendonly" else "sendrecv"
            val sdp = buildSdp(advIp, media.localRtpPort, direction = dir)
            val targetUri = remoteContactUri.ifBlank { "sip:${cfg.effectiveProxyHost}:${cfg.effectiveProxyPort}" }
            callCseq++
            val branch = "z9hG4bK${newId().take(16)}"
            val msg = buildString {
                append("INVITE $targetUri SIP/2.0\r\n")
                append("Via: SIP/2.0/UDP $advIp:${effectivePort()};rport;branch=$branch\r\n")
                append("Max-Forwards: 70\r\n")
                append("From: <sip:${cfg.username}@${cfg.effectiveDomain}>;tag=$localTag\r\n")
                append("To: <sip:$callNumber@${cfg.effectiveDomain}>;tag=$remoteTag\r\n")
                append("Call-ID: $callId\r\n")
                append("CSeq: $callCseq INVITE\r\n")
                append("User-Agent: ${cfg.userAgent}\r\n")
                append("Contact: <sip:${cfg.username}@$advIp:${effectivePort()};ob>\r\n")
                append("Content-Type: application/sdp\r\n")
                append("Content-Length: ${sdp.toByteArray().size}\r\n\r\n")
                append(sdp)
            }
            sendRaw(msg.toByteArray(), remoteTargetIp.ifBlank { cfg.effectiveProxyHost }, remoteTargetPort)
            log("[CALL] ${if (hold) "HOLD" else "UNHOLD"} (TX re-INVITE a=$dir)")
            startForegroundIfEnabled(if (hold) "On hold: $callNumber" else "Connected: $callNumber", connected = true)
            publishState()
        }
    }

    fun toggleRecording(): Boolean {
        val nowRec = if (media.isRecording()) {
            media.stopRecordingNow()
            false
        } else {
            media.startRecordingNow()
        }
        if (callState == IraCallState.CONNECTED) {
            startForegroundIfEnabled(if (onHoldState) "On hold: $callNumber" else "Connected: $callNumber", connected = true)
        }
        publishState()
        return nowRec
    }

    fun runLineDiagnostics(): IraLineDiagnostics {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val micOk = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return IraLineDiagnostics(
            wifiIp = findLocalIpv4(),
            wifiGateway = findGatewayIpv4(),
            registered = regState == IraRegState.REGISTERED,
            regMessage = regMessage,
            regRttMs = lastRegRttMs,
            serverConfigured = config.isConfigured,
            micPermissionGranted = micOk,
            aecAvailable = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false),
            nsAvailable = runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false),
            agcAvailable = runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false),
            dtmfNegotiated = media.dtmfNegotiated,
            ignoringBatteryOptimizations = runCatching { pm.isIgnoringBatteryOptimizations(appContext.packageName) }.getOrDefault(false)
        )
    }

    private fun sendDtmfSipInfo(digit: Char) {
        exec.execute {
            if (callState != IraCallState.CONNECTED) return@execute
            val cfg = config
            val targetUri = remoteContactUri.ifBlank { "sip:$callNumber@${cfg.effectiveDomain}" }
            callCseq++
            val body = "Signal=$digit\r\nDuration=160\r\n"
            val branch = "z9hG4bK${newId().take(16)}"
            val msg = buildString {
                append("INFO $targetUri SIP/2.0\r\n")
                append("Via: SIP/2.0/UDP ${effectiveIp()}:${effectivePort()};rport;branch=$branch\r\n")
                append("Max-Forwards: 70\r\n")
                append("From: <sip:${cfg.username}@${cfg.effectiveDomain}>;tag=$localTag\r\n")
                append("To: <sip:$callNumber@${cfg.effectiveDomain}>;tag=$remoteTag\r\n")
                append("Call-ID: $callId\r\n")
                append("CSeq: $callCseq INFO\r\n")
                append("Content-Type: application/dtmf-relay\r\n")
                append("Content-Length: ${body.toByteArray().size}\r\n\r\n")
                append(body)
            }
            sendRaw(msg.toByteArray(), remoteTargetIp.ifBlank { cfg.effectiveProxyHost }, remoteTargetPort)
            log("[DTMF] TX SIP INFO digit='$digit'")
        }
    }

    private fun schedulePendingDtmfSequence() {
        val seq = pendingDtmfSequence
        if (seq.isEmpty()) return
        pendingDtmfSequence = ""
        var delayMs = 0L
        for (ch in seq) {
            when (ch) {
                ',' -> delayMs += 2000L
                '0','1','2','3','4','5','6','7','8','9','*','#','A','B','C','D','a','b','c','d' -> {
                    val d = ch.uppercaseChar()
                    val atMs = delayMs
                    exec.schedule({
                        if (callState == IraCallState.CONNECTED) {
                            log("[DTMF] Auto-dial pause digit='$d'")
                            playDtmf(d)
                            exec.schedule({ stopDtmf() }, 200L, TimeUnit.MILLISECONDS)
                        }
                    }, atMs, TimeUnit.MILLISECONDS)
                    delayMs += 380L
                }
            }
        }
    }

    fun healNow(reason: String = "manual") {
        exec.execute {
            if (callState != IraCallState.CONNECTED && callState != IraCallState.EARLY_MEDIA) return@execute
            if (remoteTag.isBlank()) {
                log("[HEAL] Skipping ($reason): no remote tag yet")
                return@execute
            }
            val now = System.currentTimeMillis()
            if (reason.startsWith("watchdog") && now - lastHealMs < config.autoHealCooldownMs) return@execute
            lastHealMs = now
            healCount++
            val cfg = config
            val newPort = media.switchLocalPort(allocateRtpPort())
            val advIp = effectiveIp()
            val sdp = buildSdp(advIp, newPort)
            val targetUri = remoteContactUri.ifBlank { "sip:${cfg.effectiveProxyHost}:${cfg.effectiveProxyPort}" }
            callCseq++
            val branch = "z9hG4bK${newId().take(16)}"
            val msg = buildString {
                append("INVITE $targetUri SIP/2.0\r\n")
                append("Via: SIP/2.0/UDP $advIp:${effectivePort()};rport;branch=$branch\r\n")
                append("Max-Forwards: 70\r\n")
                append("From: <sip:${cfg.username}@${cfg.effectiveDomain}>;tag=$localTag\r\n")
                append("To: <sip:$callNumber@${cfg.effectiveDomain}>;tag=$remoteTag\r\n")
                append("Call-ID: $callId\r\n")
                append("CSeq: $callCseq INVITE\r\n")
                append("User-Agent: ${cfg.userAgent}\r\n")
                append("Contact: <sip:${cfg.username}@$advIp:${effectivePort()};ob>\r\n")
                append("Content-Type: application/sdp\r\n")
                append("Content-Length: ${sdp.toByteArray().size}\r\n\r\n")
                append(sdp)
            }
            sendRaw(msg.toByteArray(), remoteTargetIp.ifBlank { cfg.effectiveProxyHost }, remoteTargetPort)
            log("[HEAL #$healCount] ($reason) TX re-INVITE -> local RTP $newPort, c=$advIp")
            publishState()
        }
    }

    fun snapshot(): IraSipSnapshot = IraSipSnapshot(
        regState = regState,
        regMessage = regMessage,
        localIp = localIp,
        natIp = effectiveIp(),
        localSipPort = localSipPort,
        wifiStatus = wifiStatus,
        wifiGateway = wifiGateway,
        callState = callState,
        activeNumber = callNumber,
        healCount = healCount,
        muted = media.isMuted(),
        speakerOn = media.isSpeakerOn(),
        onHold = onHoldState,
        recording = media.isRecording(),
        dtmfNegotiated = media.dtmfNegotiated,
        lastRegRttMs = lastRegRttMs,
        regDownSinceMs = regDownSinceMs,
        aecActive = media.aecActive,
        nsActive = media.nsActive,
        agcActive = media.agcActive,
        media = media.stats()
    )

    private fun scheduleAutoReset(reason: String, delayMs: Long) {
        networkDirty = true
        rebindTask?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (!running.get() || paused.get()) return@Runnable
            if (config.isConfigured && callState == IraCallState.IDLE) {
                if (reason == "wifi-available" && !networkDirty && regState == IraRegState.REGISTERED) return@Runnable
                register(reason)
            } else if (callState != IraCallState.IDLE && config.autoHealEnabled) {
                log("[NET] $reason during active call -> triggering re-INVITE heal")
                healNow("net-$reason")
            } else {
                localIp = findLocalIpv4()
                publishState()
            }
        }
        rebindTask = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun runMediaWatchdog() {
        val cfg = config
        if (!cfg.autoHealEnabled) return
        if (callState != IraCallState.CONNECTED) return
        if (healCount >= cfg.maxAutoHeals) return
        val now = System.currentTimeMillis()
        if (now - lastHealMs < cfg.autoHealCooldownMs) return
        val answeredAge = now - callAnsweredMs
        if (answeredAge < minOf(cfg.noRxHealAfterMs, cfg.noRrHealAfterMs)) return
        val st = media.stats()
        if (st.rxPackets == 0L && answeredAge >= cfg.noRxHealAfterMs) {
            log("[WATCHDOG] RX=0 after ${answeredAge}ms -> auto re-INVITE")
            healNow("watchdog-no-rx")
        } else if (st.txRrCount > 0L && st.txRrLastAgeMs > cfg.staleRrHealAfterMs) {
            log("[WATCHDOG] TX RTCP RR stale ${st.txRrLastAgeMs}ms -> auto re-INVITE")
            healNow("watchdog-tx-stale")
        } else if (st.txRrCount == 0L && answeredAge >= cfg.noRrHealAfterMs) {
            log("[WATCHDOG] No RTCP RR after ${answeredAge}ms -> auto re-INVITE")
            healNow("watchdog-no-rr")
        }
    }

    private fun allocateRtpPort(): Int {
        val start = alignEven(config.rtpPortStart)
        val end = if (config.rtpPortEnd > start + 6) config.rtpPortEnd else start + 200
        val p = nextRtpPort.getAndAdd(2)
        if (p < start || p > end - 6) {
            nextRtpPort.set(start + 2)
            return start
        }
        return p
    }

    private fun alignEven(port: Int): Int = if (port % 2 == 0) port else port + 1

    private fun openFreshSipSocket() {
        closeSipSocket()
        val sock = DatagramSocket(0)
        sock.soTimeout = 1000
        sipSocket = sock
        localSipPort = sock.localPort
        rxThread = Thread({ runSipRx(sock) }, "IraSipRx-$localSipPort").apply { start() }
    }

    private fun closeSipSocket() {
        val s = sipSocket
        sipSocket = null
        try { s?.close() } catch (_: Exception) {}
        rxThread?.interrupt()
        rxThread = null
    }

    private fun runSipRx(sock: DatagramSocket) {
        val buf = ByteArray(4096)
        val dp = DatagramPacket(buf, buf.size)
        while (running.get() && sipSocket === sock && !sock.isClosed) {
            try {
                sock.receive(dp)
                val raw = String(buf, 0, dp.length, Charsets.UTF_8)
                if (raw.trim().isEmpty()) continue
                val msg = parseSipMessage(raw) ?: continue
                val srcIp = dp.address.hostAddress ?: config.effectiveProxyHost
                val srcPort = dp.port
                exec.execute { handleSipMessage(msg, srcIp, srcPort) }
            } catch (_: java.net.SocketTimeoutException) {
            } catch (e: Exception) {
                if (running.get() && sipSocket === sock) {
                    log("[SIP] RX err: ${e.message}")
                }
                break
            }
        }
    }

    private fun sendRegister(withAuth: AuthChallenge?, expires: Int) {
        lastRegisterExpires = expires
        val cfg = config
        val advIp = effectiveIp()
        val advPort = effectivePort()
        val branch = "z9hG4bK${newId().take(16)}"
        val uri = "sip:${cfg.effectiveDomain}"
        val authLine = if (withAuth != null) {
            "Authorization: ${buildAuthHeader("REGISTER", uri, withAuth)}\r\n"
        } else ""
        val msg = buildString {
            append("REGISTER $uri SIP/2.0\r\n")
            append("Via: SIP/2.0/UDP $advIp:$advPort;rport;branch=$branch\r\n")
            append("Route: <sip:${cfg.effectiveProxyHost};lr>\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: <sip:${cfg.username}@${cfg.effectiveDomain}>;tag=$regFromTag\r\n")
            append("To: <sip:${cfg.username}@${cfg.effectiveDomain}>\r\n")
            append("Call-ID: $regCallId\r\n")
            append("CSeq: $regCseq REGISTER\r\n")
            append("User-Agent: ${cfg.userAgent}\r\n")
            append("Contact: <sip:${cfg.username}@$advIp:$advPort;ob>\r\n")
            append("Expires: $expires\r\n")
            append("Allow: PRACK, INVITE, ACK, BYE, CANCEL, UPDATE, INFO, OPTIONS\r\n")
            append(authLine)
            append("Content-Length: 0\r\n\r\n")
        }
        val bytes = msg.toByteArray()
        lastRegisterPacket = bytes
        lastRegisterSeqTag = regCseq
        regRetryCount = 0
        regSendMs = System.currentTimeMillis()
        sendRaw(bytes, cfg.effectiveProxyHost, cfg.effectiveProxyPort)
        log("[SIP] TX REGISTER #$regCseq (via=$advIp:$advPort exp=$expires${if (withAuth != null) " +auth" else ""})")
        if (expires > 0) scheduleRegisterRetry(regCseq, 600L)
    }

    private fun scheduleRegisterRetry(expectedCseq: Int, delayMs: Long) {
        regRetryTask?.cancel(false)
        regRetryTask = exec.schedule({
            if (!running.get() || paused.get()) return@schedule
            if (regState == IraRegState.REGISTERED || lastRegisterSeqTag != expectedCseq) return@schedule
            val bytes = lastRegisterPacket ?: return@schedule
            val attempt = ++regRetryCount
            if (attempt > 4) {
                if (regState == IraRegState.REGISTERING) {
                    regState = IraRegState.ERROR
                    regMessage = "REG TIMEOUT"
                    log("[REG] Timeout after $attempt retries — tap SAVE & REG or toggle ON")
                    publishState()
                }
                return@schedule
            }
            sendRaw(bytes, config.effectiveProxyHost, config.effectiveProxyPort)
            log("[SIP] RETRY REGISTER #$expectedCseq (attempt $attempt)")
            val nextDelay = when (attempt) {
                1 -> 1200L
                2 -> 2400L
                else -> 4000L
            }
            scheduleRegisterRetry(expectedCseq, nextDelay)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun sendInitialInvite(number: String, withAuth: AuthChallenge? = null, isProxyAuth: Boolean = false) {
        val cfg = config
        if (withAuth == null) {
            callId = newId()
            localTag = newTag()
            remoteTag = ""
            remoteContactUri = ""
            callCseq = 1
            callNumber = number
            healCount = 0
            lastHealMs = 0L
            callAnsweredMs = 0L
            val rtpPort = media.bindPortPair(allocateRtpPort())
            log("[CALL] Dialing $number (local RTP=$rtpPort, c=${effectiveIp()})")
        }
        val advIp = effectiveIp()
        val advPort = effectivePort()
        val sdp = buildSdp(advIp, media.localRtpPort)
        val uri = "sip:$number@${cfg.effectiveDomain}"
        val branch = "z9hG4bK${newId().take(16)}"
        lastInviteBranch = branch
        val authHdr = if (withAuth != null) {
            val hName = if (isProxyAuth) "Proxy-Authorization" else "Authorization"
            "$hName: ${buildAuthHeader("INVITE", uri, withAuth)}\r\n"
        } else ""
        val fromDisplay = if (cfg.displayName.isNotBlank()) "\"${cfg.displayName}\" " else ""
        val msg = buildString {
            append("INVITE $uri SIP/2.0\r\n")
            append("Via: SIP/2.0/UDP $advIp:$advPort;rport;branch=$branch\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: $fromDisplay<sip:${cfg.username}@${cfg.effectiveDomain}>;tag=$localTag\r\n")
            append("To: <sip:$number@${cfg.effectiveDomain}>\r\n")
            append("Call-ID: $callId\r\n")
            append("CSeq: $callCseq INVITE\r\n")
            append("User-Agent: ${cfg.userAgent}\r\n")
            append("Contact: <sip:${cfg.username}@$advIp:$advPort;ob>\r\n")
            append("Allow: PRACK, INVITE, ACK, BYE, CANCEL, UPDATE, INFO, OPTIONS\r\n")
            append(authHdr)
            append("Content-Type: application/sdp\r\n")
            append("Content-Length: ${sdp.toByteArray().size}\r\n\r\n")
            append(sdp)
        }
        sendRaw(msg.toByteArray(), cfg.effectiveProxyHost, cfg.effectiveProxyPort)
        callState = IraCallState.DIALING
        startForegroundIfEnabled("Dialing $number...")
        publishState()
        log("[SIP] TX INVITE $number (cseq=$callCseq, c=$advIp, m=audio ${media.localRtpPort})")
    }

    private fun sendAck(msg: SipMsg, isErrorAck: Boolean = false) {
        val cfg = config
        val targetUri = if (!isErrorAck && remoteContactUri.isNotBlank()) remoteContactUri else "sip:$callNumber@${cfg.effectiveDomain}"
        val branch = if (isErrorAck) {
            Regex("branch=([^;\\s]+)").find(msg.header("Via"))?.groupValues?.get(1) ?: "z9hG4bK${newId().take(16)}"
        } else {
            "z9hG4bK${newId().take(16)}"
        }
        val toHdr = msg.header("To")
        val cseqNum = msg.header("CSeq").split(" ").firstOrNull() ?: callCseq.toString()
        val ack = buildString {
            append("ACK $targetUri SIP/2.0\r\n")
            append("Via: SIP/2.0/UDP ${effectiveIp()}:${effectivePort()};rport;branch=$branch\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: ${msg.header("From")}\r\n")
            append("To: $toHdr\r\n")
            append("Call-ID: ${msg.header("Call-ID")}\r\n")
            append("CSeq: $cseqNum ACK\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        val destIp = if (!isErrorAck && remoteTargetIp.isNotBlank()) remoteTargetIp else cfg.effectiveProxyHost
        val destPort = if (!isErrorAck) remoteTargetPort else cfg.effectiveProxyPort
        sendRaw(ack.toByteArray(), destIp, destPort)
    }

    private fun sendBye() {
        val cfg = config
        val targetUri = remoteContactUri.ifBlank { "sip:$callNumber@${cfg.effectiveDomain}" }
        callCseq++
        val branch = "z9hG4bK${newId().take(16)}"
        val bye = buildString {
            append("BYE $targetUri SIP/2.0\r\n")
            append("Via: SIP/2.0/UDP ${effectiveIp()}:${effectivePort()};rport;branch=$branch\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: <sip:${cfg.username}@${cfg.effectiveDomain}>;tag=$localTag\r\n")
            append("To: <sip:$callNumber@${cfg.effectiveDomain}>${if (remoteTag.isNotBlank()) ";tag=$remoteTag" else ""}\r\n")
            append("Call-ID: $callId\r\n")
            append("CSeq: $callCseq BYE\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        sendRaw(bye.toByteArray(), remoteTargetIp.ifBlank { cfg.effectiveProxyHost }, remoteTargetPort)
        log("[SIP] TX BYE")
    }

    private fun handleSipMessage(msg: SipMsg, srcIp: String, srcPort: Int) {
        if (config.allowIpRewrite && msg.isResponse) {
            val via = msg.header("Via")
            Regex("received=([^;\\s]+)").find(via)?.groupValues?.get(1)?.let { recv ->
                if (recv != natIp) {
                    log("[NAT] Rewriting public IP -> $recv (from Via received=)")
                    natIp = recv
                }
            }
            Regex("rport=(\\d+)").find(via)?.groupValues?.get(1)?.toIntOrNull()?.let { rp ->
                if (rp > 0) natPort = rp
            }
        }

        if (!msg.isResponse) {
            handleIncomingRequest(msg, srcIp, srcPort)
            return
        }

        val code = msg.statusCode
        val cseqMethod = msg.header("CSeq").trim().split(Regex("\\s+")).getOrNull(1) ?: ""
        log("[SIP] RX $code ${msg.reason} ($cseqMethod)")

        when (cseqMethod) {
            "REGISTER" -> handleRegisterResponse(msg, code)
            "INVITE" -> handleInviteResponse(msg, code, srcIp, srcPort)
            "BYE", "CANCEL" -> {}
        }
    }

    private fun handleRegisterResponse(msg: SipMsg, code: Int) {
        val respCseq = msg.header("CSeq").trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull() ?: -1
        if (respCseq != regCseq) {
            log("[SIP] Ignoring stale REGISTER $code (cseq=$respCseq, current=$regCseq)")
            return
        }
        regRetryTask?.cancel(false)
        lastRegisterPacket = null
        when (code) {
            401, 407 -> {
                if (paused.get() && lastRegisterExpires != 0) return
                val hdr = if (code == 401) msg.header("WWW-Authenticate") else msg.header("Proxy-Authenticate")
                val ch = parseAuthChallenge(hdr)
                if (ch != null && regAuthRetries < 2) {
                    regAuthRetries++
                    regCseq++
                    log("[AUTH] Challenge realm=${ch.realm} qop=${ch.qop ?: "none"} alg=${ch.algorithm ?: "default"} (attempt $regAuthRetries)")
                    sendRegister(ch, expires = lastRegisterExpires)
                } else {
                    if (paused.get()) return
                    regState = IraRegState.AUTH_FAILED
                    regMessage = "401 BAD AUTH"
                    pendingDialAfterRegister = null
                    log("[REG] Auth stopped after $regAuthRetries tries (check username/password)")
                    publishState()
                }
            }
            200 -> {
                if (paused.get() || lastRegisterExpires == 0) {
                    log("[REG] Unregister confirmed (200 OK)")
                    return
                }
                regState = IraRegState.REGISTERED
                regMessage = "200 OK"
                regAuthRetries = 0
                val nowOk = System.currentTimeMillis()
                lastRegRttMs = if (regSendMs > 0L) (nowOk - regSendMs).coerceAtLeast(0L) else -1L
                regDownSinceMs = 0L
                regLastOkMs = nowOk
                networkDirty = false
                log("[REG] OK! RTT=${lastRegRttMs}ms NAT=${effectiveIp()}:${effectivePort()} (local=$localIp:$localSipPort)")
                if (config.useForegroundService && callState == IraCallState.IDLE) {
                    IraCallForegroundService.notifyReady(
                        appContext,
                        config.notificationTitle,
                        "Ready for BSNL calls",
                        config.hostActivityClassName,
                        config.notificationSmallIconResId
                    )
                }
                publishState()
                val dial = pendingDialAfterRegister
                if (dial != null) {
                    pendingDialAfterRegister = null
                    sendInitialInvite(dial)
                }
            }
            else -> {
                if (code >= 300) {
                    regState = IraRegState.ERROR
                    regMessage = "ERR $code ${msg.reason}"
                    pendingDialAfterRegister = null
                    publishState()
                }
            }
        }
    }

    private fun handleInviteResponse(msg: SipMsg, code: Int, srcIp: String, srcPort: Int) {
        val respCallId = msg.header("Call-ID")
        if (respCallId != callId) {
            if (code >= 300 && respCallId == lastCancelledCallId && respCallId.isNotBlank()) {
                val branch = Regex("branch=([^;\\s]+)").find(msg.header("Via"))?.groupValues?.get(1) ?: "z9hG4bK${newId().take(16)}"
                val cseqNum = msg.header("CSeq").split(" ").firstOrNull() ?: "1"
                val ack = buildString {
                    append("ACK sip:${config.effectiveProxyHost} SIP/2.0\r\n")
                    append("Via: SIP/2.0/UDP ${effectiveIp()}:${effectivePort()};rport;branch=$branch\r\n")
                    append("Max-Forwards: 70\r\n")
                    append("From: ${msg.header("From")}\r\n")
                    append("To: ${msg.header("To")}\r\n")
                    append("Call-ID: $respCallId\r\n")
                    append("CSeq: $cseqNum ACK\r\n")
                    append("Content-Length: 0\r\n\r\n")
                }
                sendRaw(ack.toByteArray(), srcIp, srcPort)
                log("[SIP] TX ACK for $code on cancelled call")
                return
            }
            if (code == 200) {
                val contact = extractContactUri(msg.header("Contact")) ?: "sip:$srcIp:$srcPort"
                val destIp = Regex("sip:(?:[^@]+@)?([^:;>]+)").find(contact)?.groupValues?.get(1) ?: srcIp
                val destPort = Regex("sip:(?:[^@]+@)?[^:;>]+:(\\d+)").find(contact)?.groupValues?.get(1)?.toIntOrNull() ?: srcPort
                val cseqNum = msg.header("CSeq").split(" ").firstOrNull()?.toIntOrNull() ?: 1
                val ack = buildString {
                    append("ACK $contact SIP/2.0\r\n")
                    append("Via: SIP/2.0/UDP ${effectiveIp()}:${effectivePort()};rport;branch=z9hG4bK${newId().take(16)}\r\n")
                    append("Max-Forwards: 70\r\n")
                    append("From: ${msg.header("From")}\r\n")
                    append("To: ${msg.header("To")}\r\n")
                    append("Call-ID: ${msg.header("Call-ID")}\r\n")
                    append("CSeq: $cseqNum ACK\r\n")
                    append("Content-Length: 0\r\n\r\n")
                }
                val bye = buildString {
                    append("BYE $contact SIP/2.0\r\n")
                    append("Via: SIP/2.0/UDP ${effectiveIp()}:${effectivePort()};rport;branch=z9hG4bK${newId().take(16)}\r\n")
                    append("Max-Forwards: 70\r\n")
                    append("From: ${msg.header("From")}\r\n")
                    append("To: ${msg.header("To")}\r\n")
                    append("Call-ID: ${msg.header("Call-ID")}\r\n")
                    append("CSeq: ${cseqNum + 1} BYE\r\n")
                    append("Content-Length: 0\r\n\r\n")
                }
                sendRaw(ack.toByteArray(), destIp, destPort)
                sendRaw(bye.toByteArray(), destIp, destPort)
                log("[SIP] Cleaned stray 200 OK (sent ACK+BYE)")
            }
            return
        }
        extractRemoteTag(msg.header("To"))?.let { remoteTag = it }
        extractContactUri(msg.header("Contact"))?.let { uri ->
            remoteContactUri = uri
            Regex("sip:(?:[^@]+@)?([^:;>]+)(?::(\\d+))?").find(uri)?.let { m ->
                remoteTargetIp = m.groupValues[1]
                remoteTargetPort = m.groupValues[2].toIntOrNull() ?: 5060
            }
        }

        when {
            code == 100 -> callState = IraCallState.TRYING
            code == 180 -> if (callState != IraCallState.CONNECTED) callState = IraCallState.RINGING_OUT
            code == 183 -> {
                if (callState != IraCallState.CONNECTED) callState = IraCallState.EARLY_MEDIA
                applyRemoteSdp(msg.body)
            }
            code == 200 -> {
                sendAck(msg, isErrorAck = false)
                applyRemoteSdp(msg.body)
                if (callState != IraCallState.CONNECTED) {
                    callState = IraCallState.CONNECTED
                    callAnsweredMs = System.currentTimeMillis()
                    startForegroundIfEnabled("Connected: $callNumber", connected = true)
                    schedulePendingDtmfSequence()
                }
                log("[CALL] 200 OK CONNECTED!")
            }
            code == 401 || code == 407 -> {
                sendAck(msg, isErrorAck = true)
                val hdr = if (code == 401) msg.header("WWW-Authenticate") else msg.header("Proxy-Authenticate")
                val ch = parseAuthChallenge(hdr)
                if (ch != null && lastInvChallenge?.nonce != ch.nonce) {
                    lastInvChallenge = ch
                    callCseq++
                    sendInitialInvite(callNumber, ch, isProxyAuth = (code == 407))
                } else {
                    log("[CALL] Auth rejected ($code)")
                    resetCallState("auth-fail-$code")
                }
            }
            code >= 300 -> {
                sendAck(msg, isErrorAck = true)
                val warn = msg.header("Warning")
                val reasonHdr = msg.header("Reason")
                val detail = listOf(warn, reasonHdr).filter { it.isNotBlank() }.joinToString(" | ")
                log("[CALL] Failed: $code ${msg.reason}${if (detail.isNotEmpty()) " ($detail)" else ""}")
                resetCallState("fail-$code")
            }
        }
        publishState()
    }

    private fun handleIncomingRequest(msg: SipMsg, srcIp: String, srcPort: Int) {
        log("[SIP] RX ${msg.method} from $srcIp:$srcPort")
        when (msg.method) {
            "OPTIONS" -> {
                val resp = buildString {
                    append("SIP/2.0 200 OK\r\n")
                    msg.headers("Via").forEach { append("Via: $it\r\n") }
                    append("From: ${msg.header("From")}\r\n")
                    append("To: ${appendTag(msg.header("To"), newTag())}\r\n")
                    append("Call-ID: ${msg.header("Call-ID")}\r\n")
                    append("CSeq: ${msg.header("CSeq")}\r\n")
                    append("Content-Length: 0\r\n\r\n")
                }
                sendRaw(resp.toByteArray(), srcIp, srcPort)
            }
            "BYE" -> {
                val resp = buildString {
                    append("SIP/2.0 200 OK\r\n")
                    msg.headers("Via").forEach { append("Via: $it\r\n") }
                    append("From: ${msg.header("From")}\r\n")
                    append("To: ${msg.header("To")}\r\n")
                    append("Call-ID: ${msg.header("Call-ID")}\r\n")
                    append("CSeq: ${msg.header("CSeq")}\r\n")
                    append("Content-Length: 0\r\n\r\n")
                }
                sendRaw(resp.toByteArray(), srcIp, srcPort)
                if (msg.header("Call-ID") == callId) {
                    resetCallState("remote-bye")
                }
            }
            "INVITE" -> {
                val cid = msg.header("Call-ID")
                if (callState != IraCallState.IDLE && cid != callId) {
                    val busy = buildString {
                        append("SIP/2.0 486 Busy Here\r\n")
                        msg.headers("Via").forEach { append("Via: $it\r\n") }
                        append("From: ${msg.header("From")}\r\n")
                        append("To: ${appendTag(msg.header("To"), newTag())}\r\n")
                        append("Call-ID: $cid\r\n")
                        append("CSeq: ${msg.header("CSeq")}\r\n")
                        append("Content-Length: 0\r\n\r\n")
                    }
                    sendRaw(busy.toByteArray(), srcIp, srcPort)
                    log("[CALL] Busy-rejected 2nd incoming call (call waiting protection)")
                    return
                }
                if (callState == IraCallState.IDLE) {
                    val callerNum = Regex("sip:([^@;>]+)").find(msg.header("From"))?.groupValues?.get(1) ?: "Unknown"
                    if (isNumberBlocked(callerNum)) {
                        val rej = buildString {
                            append("SIP/2.0 486 Busy Here\r\n")
                            msg.headers("Via").forEach { append("Via: $it\r\n") }
                            append("From: ${msg.header("From")}\r\n")
                            append("To: ${appendTag(msg.header("To"), newTag())}\r\n")
                            append("Call-ID: $cid\r\n")
                            append("CSeq: ${msg.header("CSeq")}\r\n")
                            append("Content-Length: 0\r\n\r\n")
                        }
                        sendRaw(rej.toByteArray(), srcIp, srcPort)
                        log("[CALL] Blocked incoming call from $callerNum")
                        return
                    }
                    callId = cid
                    localTag = newTag()
                    remoteTag = extractRemoteTag(msg.header("From")) ?: ""
                    callNumber = callerNum
                    incomingInviteMsg = msg
                    incomingPeerIp = srcIp
                    incomingPeerPort = srcPort
                    remoteTargetIp = srcIp
                    remoteTargetPort = srcPort
                    remoteContactUri = extractContactUri(msg.header("Contact")) ?: "sip:$srcIp:$srcPort"
                    callState = IraCallState.RINGING_IN
                    val ringing = buildString {
                        append("SIP/2.0 180 Ringing\r\n")
                        msg.headers("Via").forEach { append("Via: $it\r\n") }
                        append("From: ${msg.header("From")}\r\n")
                        append("To: ${appendTag(msg.header("To"), localTag)}\r\n")
                        append("Call-ID: $cid\r\n")
                        append("CSeq: ${msg.header("CSeq")}\r\n")
                        append("Contact: <sip:${config.username}@${effectiveIp()}:${effectivePort()};ob>\r\n")
                        append("Content-Length: 0\r\n\r\n")
                    }
                    sendRaw(ringing.toByteArray(), srcIp, srcPort)
                    mainHandler.post { listeners.forEach { it.onIncomingCall(callerNum) } }
                    if (config.autoAnswerIncoming) {
                        log("[CALL] Auto-answer enabled -> answering in 600ms")
                        exec.schedule({
                            if (callState == IraCallState.RINGING_IN) answer()
                        }, 600L, TimeUnit.MILLISECONDS)
                    }
                    publishState()
                }
            }
        }
    }

    private fun applyRemoteSdp(body: String) {
        val ip = parseSdpIp(body) ?: return
        val rtpPort = parseSdpPort(body)
        if (rtpPort <= 0) return
        val pt = pickPayloadType(body)
        val (dtmfPt, dtmfNeg) = pickDtmfPayloadType(body)
        if (!media.stats().running) {
            media.recordingNumber = callNumber
            media.start(ip, rtpPort, pt, dtmfPt, dtmfNeg)
        } else {
            media.retarget(ip, rtpPort, pt, dtmfPt, dtmfNeg)
        }
    }

    private fun resetCallState(reason: String) {
        media.stop()
        callState = IraCallState.IDLE
        onHoldState = false
        pendingDtmfSequence = ""
        callNumber = ""
        callId = ""
        remoteTag = ""
        remoteContactUri = ""
        incomingInviteMsg = null
        lastInvChallenge = null
        callAnsweredMs = 0L
        if (config.useForegroundService) {
            try { IraCallForegroundService.stop(appContext) } catch (_: Exception) {}
            if (regState == IraRegState.REGISTERED) {
                IraCallForegroundService.notifyReady(
                    appContext,
                    config.notificationTitle,
                    "Ready for BSNL calls",
                    config.hostActivityClassName,
                    config.notificationSmallIconResId
                )
            } else {
                IraCallForegroundService.dismissReady(appContext)
            }
        }
        log("[CALL] Ended ($reason)")
        mainHandler.post { listeners.forEach { it.onCallEnded(reason) } }
        publishState()
    }

    private fun startForegroundIfEnabled(text: String, connected: Boolean = false) {
        if (!config.useForegroundService) return
        try {
            IraCallForegroundService.start(
                appContext,
                config.notificationTitle,
                text,
                config.hostActivityClassName,
                smallIconResId = config.notificationSmallIconResId,
                connected = connected,
                onHold = onHoldState,
                recording = media.isRecording()
            )
        } catch (_: Exception) {}
    }

    private fun effectiveIp(): String = if (config.allowIpRewrite) natIp.ifBlank { localIp } else localIp
    private fun effectivePort(): Int = if (config.allowIpRewrite && natPort > 0) natPort else localSipPort

    private fun buildSdp(ip: String, rtpPort: Int, direction: String = "sendrecv"): String {
        val sid = System.currentTimeMillis() / 1000L
        val codecs = if (config.preferPcma) "8 0 101" else "0 8 101"
        return buildString {
            append("v=0\r\n")
            append("o=- $sid $sid IN IP4 $ip\r\n")
            append("s=IraPsSIP\r\n")
            append("c=IN IP4 $ip\r\n")
            append("t=0 0\r\n")
            append("m=audio $rtpPort RTP/AVP $codecs\r\n")
            append("a=$direction\r\n")
            if (config.preferPcma) {
                append("a=rtpmap:8 PCMA/8000\r\n")
                append("a=rtpmap:0 PCMU/8000\r\n")
            } else {
                append("a=rtpmap:0 PCMU/8000\r\n")
                append("a=rtpmap:8 PCMA/8000\r\n")
            }
            append("a=rtpmap:101 telephone-event/8000\r\n")
            append("a=fmtp:101 0-16\r\n")
        }
    }

    private fun sendRaw(bytes: ByteArray, destIp: String, destPort: Int) {
        val sock = sipSocket ?: return
        if (sock.isClosed) return
        try {
            val addr = InetAddress.getByName(destIp)
            sock.send(DatagramPacket(bytes, bytes.size, addr, destPort))
        } catch (e: Exception) {
            log("[SIP] TX err -> $destIp:$destPort: ${e.message}")
        }
    }

    private fun buildAuthHeader(method: String, uri: String, ch: AuthChallenge): String {
        val authUser = config.effectiveAuthUser
        val ha1 = md5("$authUser:${ch.realm}:${config.password}")
        val ha2 = md5("$method:$uri")
        val hasQop = ch.qop?.split(",")?.map { it.trim() }?.contains("auth") == true
        val ncHex = "%08x".format(authNc++)
        val cnonce = newId().take(8)
        val resp = if (hasQop) {
            md5("$ha1:${ch.nonce}:$ncHex:$cnonce:auth:$ha2")
        } else {
            md5("$ha1:${ch.nonce}:$ha2")
        }
        return buildString {
            append("Digest username=\"$authUser\", realm=\"${ch.realm}\", nonce=\"${ch.nonce}\", uri=\"$uri\", response=\"$resp\"")
            if (!ch.algorithm.isNullOrBlank()) append(", algorithm=${ch.algorithm}")
            if (!ch.opaque.isNullOrBlank()) append(", opaque=\"${ch.opaque}\"")
            if (hasQop) append(", qop=auth, nc=$ncHex, cnonce=\"$cnonce\"")
        }
    }

    private fun parseAuthChallenge(hdr: String): AuthChallenge? {
        if (hdr.isBlank()) return null
        fun param(k: String): String? =
            Regex("""$k=(?:"([^"]*)"|([^,\s]+))""", RegexOption.IGNORE_CASE).find(hdr)?.let {
                it.groupValues[1].ifEmpty { it.groupValues[2] }
            }
        val realm = param("realm") ?: return null
        val nonce = param("nonce") ?: return null
        return AuthChallenge(realm, nonce, param("qop"), param("opaque"), param("algorithm"))
    }

    private fun parseSdpIp(body: String): String? =
        Regex("""c=IN\s+IP4\s+(\d+\.\d+\.\d+\.\d+)""").find(body)?.groupValues?.get(1)

    private fun parseSdpPort(body: String): Int =
        Regex("""m=audio\s+(\d+)\s+RTP/AVP""").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun pickPayloadType(body: String): Int {
        val line = Regex("""m=audio\s+\d+\s+RTP/AVP\s+([^\r\n]+)""").find(body)?.groupValues?.get(1)
            ?: return if (config.preferPcma) 8 else 0
        val pts = line.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
        return if (config.preferPcma) {
            when { 8 in pts -> 8; 0 in pts -> 0; else -> 8 }
        } else {
            when { 0 in pts -> 0; 8 in pts -> 8; else -> 0 }
        }
    }

    private fun pickDtmfPayloadType(body: String): Pair<Int, Boolean> {
        val m = Regex("""a=rtpmap:(\d+)\s+telephone-event/8000""", RegexOption.IGNORE_CASE).find(body)
        val pt = m?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 96..127 }
        return if (pt != null) pt to true else 101 to false
    }

    private fun isNumberBlocked(caller: String): Boolean {
        val rawList = config.blockedNumbers.trim()
        if (rawList.isEmpty()) return false
        val cleanCaller = caller.replace(Regex("[^0-9+]"), "")
        return rawList.split(',', '\n', ';')
            .map { it.trim().replace(Regex("[^0-9+]"), "") }
            .filter { it.isNotEmpty() }
            .any { cleanCaller == it || cleanCaller.endsWith(it) || it.endsWith(cleanCaller) }
    }

    private fun findGatewayIpv4(): String {
        return try {
            val active = cm.activeNetwork
            val lp = if (active != null) cm.getLinkProperties(active) else null
            lp?.routes
                ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                ?.gateway?.hostAddress ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractRemoteTag(hdr: String): String? =
        Regex(""";tag=([^;\s>]+)""", RegexOption.IGNORE_CASE).find(hdr)?.groupValues?.get(1)

    private fun extractContactUri(hdr: String): String? =
        Regex("""<(sip:[^>]+)>""", RegexOption.IGNORE_CASE).find(hdr)?.groupValues?.get(1)

    private fun appendTag(hdr: String, tag: String): String =
        if (hdr.contains(";tag=", ignoreCase = true)) hdr else "$hdr;tag=$tag"

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "")
    private fun newTag(): String = UUID.randomUUID().toString().replace("-", "").take(10)

    private fun findLocalIpv4(): String {
        return try {
            val active = cm.activeNetwork
            val lp = if (active != null) cm.getLinkProperties(active) else null
            lp?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress ?: "0.0.0.0"
        } catch (_: Exception) {
            "0.0.0.0"
        }
    }

    private fun publishState() {
        val st = snapshot()
        mainHandler.post { listeners.forEach { it.onStateChanged(st) } }
    }

    private fun log(line: String) {
        if (!config.enableDebugLogs) return
        Log.i("IraSip", line)
        mainHandler.post { listeners.forEach { it.onLog(line) } }
    }

    private data class AuthChallenge(
        val realm: String,
        val nonce: String,
        val qop: String?,
        val opaque: String?,
        val algorithm: String?
    )

    private data class SipMsg(
        val isResponse: Boolean,
        val method: String,
        val statusCode: Int,
        val reason: String,
        private val headerList: List<Pair<String, String>>,
        val body: String
    ) {
        fun header(name: String): String =
            headerList.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second ?: ""
        fun headers(name: String): List<String> =
            headerList.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }
    }

    private fun parseSipMessage(raw: String): SipMsg? {
        val splitIdx = raw.indexOf("\r\n\r\n")
        val headerBlock = if (splitIdx >= 0) raw.substring(0, splitIdx) else raw
        val body = if (splitIdx >= 0) raw.substring(splitIdx + 4) else ""
        val lines = headerBlock.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val start = lines[0]
        val headers = lines.drop(1).mapNotNull { ln ->
            val colon = ln.indexOf(':')
            if (colon <= 0) null else ln.substring(0, colon).trim() to ln.substring(colon + 1).trim()
        }
        return if (start.startsWith("SIP/2.0 ")) {
            val parts = start.split(" ", limit = 3)
            SipMsg(true, "", parts.getOrNull(1)?.toIntOrNull() ?: 0, parts.getOrNull(2) ?: "", headers, body)
        } else {
            val parts = start.split(" ", limit = 3)
            SipMsg(false, parts[0], 0, "", headers, body)
        }
    }
}
