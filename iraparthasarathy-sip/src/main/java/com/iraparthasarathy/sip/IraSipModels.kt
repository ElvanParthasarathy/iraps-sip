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
    val running: Boolean = false
)

data class IraSipSnapshot(
    val regState: IraRegState = IraRegState.IDLE,
    val regMessage: String = "IDLE",
    val localIp: String = "-",
    val natIp: String = "-",
    val localSipPort: Int = 0,
    val wifiStatus: String = "WAIT",
    val callState: IraCallState = IraCallState.IDLE,
    val activeNumber: String = "",
    val healCount: Int = 0,
    val muted: Boolean = false,
    val speakerOn: Boolean = false,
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
