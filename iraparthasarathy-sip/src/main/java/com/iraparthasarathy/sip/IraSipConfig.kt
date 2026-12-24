package com.iraparthasarathy.sip

/**
 * Complete runtime configuration for IraParthasarathy SIP Engine (BSNL FTTH).
 *
 * Credentials are NEVER hardcoded inside the library; pass them from the host dialer
 * settings screen or persist them locally via [IraSipSettingsStore].
 */
data class IraSipConfig(
    val server: String = IraBsnlPreset.DEFAULT_SERVER,
    val port: Int = IraBsnlPreset.DEFAULT_PORT,
    val domain: String = "",
    val outboundProxy: String = "",
    val outboundProxyPort: Int = IraBsnlPreset.DEFAULT_PORT,
    val username: String = "",
    val authUsername: String = "",
    val password: String = "",
    val displayName: String = "",
    val allowIpRewrite: Boolean = true,
    val keepAliveSeconds: Int = 13,
    val registerExpirySeconds: Int = 300,
    val preferPcma: Boolean = true,
    val rtpPortStart: Int = 16000,
    val rtpPortEnd: Int = 16996,
    val playBufferMultiplier: Int = 2,
    val enableAec: Boolean = true,
    val enableNoiseSuppressor: Boolean = true,
    val enableAgc: Boolean = true,
    val enableSoftwareDspFallback: Boolean = true,
    val micGainPercent: Int = 100,
    val speakerGainPercent: Int = 100,
    val useVoiceCommSource: Boolean = true,
    val urgentAudioPriority: Boolean = true,
    val enableJitterBuffer: Boolean = true,
    val enablePlc: Boolean = true,
    val debugRxCapture: Boolean = false,
    val dtmfMode: IraDtmfMode = IraDtmfMode.AUTO,
    val autoAnswerIncoming: Boolean = false,
    val blockedNumbers: String = "",
    val autoRecordCalls: Boolean = false,
    val recordStereo: Boolean = true,
    val recordFormat: IraRecordFormat = IraRecordFormat.WAV,
    val recordingAutoDeleteDays: Int = 30,
    val homeWifiOnly: Boolean = false,
    val homeWifiGateway: String = "",
    val dropAlertEnabled: Boolean = true,
    val autoRotateSipPortOnWifiChange: Boolean = true,
    val autoHealEnabled: Boolean = true,
    val fastRc0HealEnabled: Boolean = true,
    val maxAutoHeals: Int = 4,
    val autoHealCooldownMs: Long = 8_000L,
    val noRrHealAfterMs: Long = 6_000L,
    val noRxHealAfterMs: Long = 4_000L,
    val staleRrHealAfterMs: Long = 8_000L,
    val txLossHealPct: Int = 50,
    val normalizeIndianNumbers: Boolean = true,
    val useForegroundService: Boolean = true,
    val notificationTitle: String = "BSNL SIP Call Active",
    val notificationSmallIconResId: Int = 0,
    val hostActivityClassName: String? = null,
    val userAgent: String = "IraPsSIP/1.0",
    val enableDebugLogs: Boolean = true
) {
    val effectiveDomain: String
        get() = domain.trim().ifEmpty { server.trim() }

    val effectiveAuthUser: String
        get() = authUsername.trim().ifEmpty { username.trim() }

    val effectiveProxyHost: String
        get() = outboundProxy.trim().ifEmpty { server.trim() }

    val effectiveProxyPort: Int
        get() = if (outboundProxy.isNotBlank() && outboundProxyPort > 0) outboundProxyPort else port

    val isConfigured: Boolean
        get() = server.isNotBlank() && username.isNotBlank() && password.isNotBlank()
}

/**
 * Verified non-secret defaults for BSNL FTTH voice VLAN (IPv4 UDP, no STUN/ICE).
 */
object IraBsnlPreset {
    const val DEFAULT_SERVER = ""
    const val DEFAULT_PORT = 5060
    const val ENGINE_CODENAME = "iraps-sip"
    const val ENGINE_VERSION = "1.0.0"

    fun create(
        username: String,
        password: String,
        server: String,
        port: Int = DEFAULT_PORT,
        hostActivityClassName: String? = null
    ): IraSipConfig = IraSipConfig(
        server = server.trim(),
        port = port,
        domain = server.trim(),
        outboundProxy = server.trim(),
        outboundProxyPort = port,
        username = username.trim(),
        authUsername = username.trim(),
        password = password,
        allowIpRewrite = true,
        keepAliveSeconds = 13,
        registerExpirySeconds = 300,
        preferPcma = true,
        rtpPortStart = 16000,
        rtpPortEnd = 16996,
        autoRotateSipPortOnWifiChange = true,
        autoHealEnabled = true,
        fastRc0HealEnabled = true,
        maxAutoHeals = 4,
        normalizeIndianNumbers = true,
        useForegroundService = true,
        hostActivityClassName = hostActivityClassName
    )
}
