package com.iraparthasarathy.sip

enum class IraRegState {
    IDLE,
    NO_WIFI,
    REGISTERING,
    REGISTERED,
    AUTH_FAILED,
    ERROR
}

enum class IraCallState {
    IDLE,
    DIALING,
    TRYING,
    EARLY_MEDIA,
    RINGING_OUT,
    RINGING_IN,
    CONNECTED
}

data class IraMediaStats(
    val localRtpPort: Int = 0,
    val remotePeer: String = "-",
    val payloadType: Int = 8,
    val txPackets: Long = 0,
    val rxPackets: Long = 0,
    val rxLost: Long = 0,
    val rxLastAgeMs: Long = -1,
    val txRrCount: Long = 0,
    val txRrLastAgeMs: Long = -1,
    val txPeerLost: Int = -1,
    val txPeerFracPct: Int = -1,
    val micPeak: Int = 0,
    val spkPeak: Int = 0,
    val rxGapCount: Long = 0,
    val rxMaxGapMs: Long = 0,
    val rxIgnoredPtPackets: Long = 0,
    val dtmfTxCount: Long = 0,
    val jbDepthMs: Int = 0,
    val jbTargetMs: Int = 0,
    val jbDiscards: Long = 0,
    val jbPlcFrames: Long = 0,
    val audioUnderruns: Int = 0,
    val running: Boolean = false
)

enum class IraDtmfMode {
    AUTO,
    RFC4733,
    SIP_INFO,
    INBAND
}

enum class IraRecordFormat {
    WAV,
    M4A
}

data class IraLineDiagnostics(
    val wifiIp: String,
    val wifiGateway: String,
    val registered: Boolean,
    val regMessage: String,
    val regRttMs: Long,
    val serverConfigured: Boolean,
    val micPermissionGranted: Boolean,
    val aecAvailable: Boolean,
    val nsAvailable: Boolean,
    val agcAvailable: Boolean,
    val dtmfNegotiated: Boolean,
    val ignoringBatteryOptimizations: Boolean
)

data class IraSipSnapshot(
    val regState: IraRegState = IraRegState.IDLE,
    val regMessage: String = "IDLE",
    val localIp: String = "-",
    val natIp: String = "-",
    val localSipPort: Int = 0,
    val wifiStatus: String = "WAIT",
    val wifiGateway: String = "",
    val callState: IraCallState = IraCallState.IDLE,
    val activeNumber: String = "",
    val healCount: Int = 0,
    val muted: Boolean = false,
    val speakerOn: Boolean = false,
    val onHold: Boolean = false,
    val recording: Boolean = false,
    val dtmfNegotiated: Boolean = false,
    val lastRegRttMs: Long = -1L,
    val regDownSinceMs: Long = 0L,
    val aecActive: Boolean = false,
    val nsActive: Boolean = false,
    val agcActive: Boolean = false,
    val media: IraMediaStats = IraMediaStats()
)

/**
 * Callback interface for plugging IraParthasarathy SIP into any Android dialer UI or Telecom bridge.
 * All callbacks are delivered on the Android main thread.
 */
interface IraSipListener {
    fun onStateChanged(snapshot: IraSipSnapshot) {}
    fun onIncomingCall(callerNumber: String) {}
    fun onCallEnded(reason: String) {}
    fun onLog(message: String) {}
}
