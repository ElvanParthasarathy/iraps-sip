package com.iraparthasarathy.sip

import android.content.Context
import android.content.SharedPreferences

/**
 * Private app-local SharedPreferences store for host dialer settings screens.
 * Uses MODE_PRIVATE so settings stay isolated inside the host application.
 */
class IraSipSettingsStore(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    fun load(): IraSipConfig = IraSipConfig(
        server = prefs.getString(KEY_SERVER, IraBsnlPreset.DEFAULT_SERVER) ?: IraBsnlPreset.DEFAULT_SERVER,
        port = prefs.getInt(KEY_PORT, IraBsnlPreset.DEFAULT_PORT),
        domain = prefs.getString(KEY_DOMAIN, "") ?: "",
        outboundProxy = prefs.getString(KEY_PROXY, "") ?: "",
        outboundProxyPort = prefs.getInt(KEY_PROXY_PORT, IraBsnlPreset.DEFAULT_PORT),
        username = prefs.getString(KEY_USER, "") ?: "",
        authUsername = prefs.getString(KEY_AUTH_USER, "") ?: "",
        password = prefs.getString(KEY_PASSWORD, "") ?: "",
        displayName = prefs.getString(KEY_DISPLAY_NAME, "") ?: "",
        allowIpRewrite = prefs.getBoolean(KEY_ALLOW_REWRITE, true),
        keepAliveSeconds = prefs.getInt(KEY_KEEPALIVE, 13),
        registerExpirySeconds = prefs.getInt(KEY_EXPIRY, 300),
        preferPcma = prefs.getBoolean(KEY_PREFER_PCMA, true),
        rtpPortStart = prefs.getInt(KEY_RTP_START, 16000),
        rtpPortEnd = prefs.getInt(KEY_RTP_END, 16996),
        autoRotateSipPortOnWifiChange = prefs.getBoolean(KEY_AUTO_ROTATE, true),
        autoHealEnabled = prefs.getBoolean(KEY_AUTO_HEAL, true),
        fastRc0HealEnabled = prefs.getBoolean(KEY_FAST_RC0, true),
        maxAutoHeals = prefs.getInt(KEY_MAX_HEALS, 4),
        autoHealCooldownMs = prefs.getLong(KEY_HEAL_COOLDOWN, 8_000L),
        noRrHealAfterMs = prefs.getLong(KEY_NO_RR_MS, 6_000L),
        noRxHealAfterMs = prefs.getLong(KEY_NO_RX_MS, 4_000L),
        staleRrHealAfterMs = prefs.getLong(KEY_STALE_RR_MS, 8_000L),
        txLossHealPct = prefs.getInt(KEY_TX_LOSS_PCT, 50),
        normalizeIndianNumbers = prefs.getBoolean(KEY_NORMALIZE_NUM, true),
        useForegroundService = prefs.getBoolean(KEY_USE_FGS, true),
        notificationTitle = prefs.getString(KEY_NOTIF_TITLE, "BSNL SIP Call Active") ?: "BSNL SIP Call Active",
        hostActivityClassName = prefs.getString(KEY_HOST_ACTIVITY, null),
        userAgent = prefs.getString(KEY_USER_AGENT, "IraParthasarathySIP/1.0") ?: "IraParthasarathySIP/1.0",
        enableDebugLogs = prefs.getBoolean(KEY_DEBUG_LOGS, true)
    )

    fun save(config: IraSipConfig) {
        prefs.edit()
            .putString(KEY_SERVER, config.server.trim())
            .putInt(KEY_PORT, config.port)
            .putString(KEY_DOMAIN, config.domain.trim())
            .putString(KEY_PROXY, config.outboundProxy.trim())
            .putInt(KEY_PROXY_PORT, config.outboundProxyPort)
            .putString(KEY_USER, config.username.trim())
            .putString(KEY_AUTH_USER, config.authUsername.trim())
            .putString(KEY_PASSWORD, config.password)
            .putString(KEY_DISPLAY_NAME, config.displayName.trim())
            .putBoolean(KEY_ALLOW_REWRITE, config.allowIpRewrite)
            .putInt(KEY_KEEPALIVE, config.keepAliveSeconds)
            .putInt(KEY_EXPIRY, config.registerExpirySeconds)
            .putBoolean(KEY_PREFER_PCMA, config.preferPcma)
            .putInt(KEY_RTP_START, config.rtpPortStart)
            .putInt(KEY_RTP_END, config.rtpPortEnd)
            .putBoolean(KEY_AUTO_ROTATE, config.autoRotateSipPortOnWifiChange)
            .putBoolean(KEY_AUTO_HEAL, config.autoHealEnabled)
            .putBoolean(KEY_FAST_RC0, config.fastRc0HealEnabled)
            .putInt(KEY_MAX_HEALS, config.maxAutoHeals)
            .putLong(KEY_HEAL_COOLDOWN, config.autoHealCooldownMs)
            .putLong(KEY_NO_RR_MS, config.noRrHealAfterMs)
            .putLong(KEY_NO_RX_MS, config.noRxHealAfterMs)
            .putLong(KEY_STALE_RR_MS, config.staleRrHealAfterMs)
            .putInt(KEY_TX_LOSS_PCT, config.txLossHealPct)
            .putBoolean(KEY_NORMALIZE_NUM, config.normalizeIndianNumbers)
            .putBoolean(KEY_USE_FGS, config.useForegroundService)
            .putString(KEY_NOTIF_TITLE, config.notificationTitle)
            .putString(KEY_HOST_ACTIVITY, config.hostActivityClassName)
            .putString(KEY_USER_AGENT, config.userAgent)
            .putBoolean(KEY_DEBUG_LOGS, config.enableDebugLogs)
            .apply()
    }

    fun clearCredentials() {
        prefs.edit()
            .remove(KEY_USER)
            .remove(KEY_AUTH_USER)
            .remove(KEY_PASSWORD)
            .apply()
    }

    fun isConfigured(): Boolean = load().isConfigured

    companion object {
        const val DEFAULT_PREFS_NAME = "iraparthasarathy_sip_settings"

        private const val KEY_SERVER = "server"
        private const val KEY_PORT = "port"
        private const val KEY_DOMAIN = "domain"
        private const val KEY_PROXY = "proxy"
        private const val KEY_PROXY_PORT = "proxy_port"
        private const val KEY_USER = "username"
        private const val KEY_AUTH_USER = "auth_username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_ALLOW_REWRITE = "allow_ip_rewrite"
        private const val KEY_KEEPALIVE = "keep_alive_s"
        private const val KEY_EXPIRY = "register_expiry_s"
        private const val KEY_PREFER_PCMA = "prefer_pcma"
        private const val KEY_RTP_START = "rtp_port_start"
        private const val KEY_RTP_END = "rtp_port_end"
        private const val KEY_AUTO_ROTATE = "auto_rotate_wifi"
        private const val KEY_AUTO_HEAL = "auto_heal"
        private const val KEY_FAST_RC0 = "fast_rc0_heal"
        private const val KEY_MAX_HEALS = "max_auto_heals"
        private const val KEY_HEAL_COOLDOWN = "heal_cooldown_ms"
        private const val KEY_NO_RR_MS = "no_rr_heal_ms"
        private const val KEY_NO_RX_MS = "no_rx_heal_ms"
        private const val KEY_STALE_RR_MS = "stale_rr_heal_ms"
        private const val KEY_TX_LOSS_PCT = "tx_loss_heal_pct"
        private const val KEY_NORMALIZE_NUM = "normalize_indian_numbers"
        private const val KEY_USE_FGS = "use_foreground_service"
        private const val KEY_NOTIF_TITLE = "notification_title"
        private const val KEY_HOST_ACTIVITY = "host_activity_class"
        private const val KEY_USER_AGENT = "user_agent"
        private const val KEY_DEBUG_LOGS = "enable_debug_logs"
    }
}
