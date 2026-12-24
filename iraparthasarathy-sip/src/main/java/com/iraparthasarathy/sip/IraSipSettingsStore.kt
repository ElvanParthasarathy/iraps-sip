package com.iraparthasarathy.sip

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed Android Keystore AES-256-GCM wrapper for storing SIP credentials
 * inside MODE_PRIVATE SharedPreferences, plus passphrase-based PBKDF2+AES-GCM
 * encrypted backup export/import between phones.
 */
object IraSecretBox {
    private const val KEY_ALIAS = "ira_sip_cred_key_v1"
    private const val PREFIX = "enc1:"
    private const val BACKUP_PREFIX = "IRABACKUP1:"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encryptLocal(plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ct, 0, combined, iv.size, ct.size)
            PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Exception) {
            plaintext
        }
    }

    fun decryptLocal(stored: String): String {
        if (stored.isEmpty() || !stored.startsWith(PREFIX)) return stored
        return try {
            val raw = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            if (raw.size <= IV_LEN) return ""
            val iv = raw.copyOfRange(0, IV_LEN)
            val ct = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    fun exportBackup(cfg: IraSipConfig, passphrase: String): String {
        require(passphrase.length >= 4) { "Passphrase must be at least 4 characters" }
        val json = JSONObject().apply {
            put("v", 1)
            put("server", cfg.server)
            put("port", cfg.port)
            put("domain", cfg.domain)
            put("proxy", cfg.outboundProxy)
            put("proxyPort", cfg.outboundProxyPort)
            put("username", cfg.username)
            put("authUsername", cfg.authUsername)
            put("password", cfg.password)
            put("displayName", cfg.displayName)
            put("enableAgc", cfg.enableAgc)
            put("micGain", cfg.micGainPercent)
            put("spkGain", cfg.speakerGainPercent)
            put("swDsp", cfg.enableSoftwareDspFallback)
            put("dtmfMode", cfg.dtmfMode.name)
            put("autoAnswer", cfg.autoAnswerIncoming)
            put("blocked", cfg.blockedNumbers)
            put("autoRecord", cfg.autoRecordCalls)
            put("recordStereo", cfg.recordStereo)
            put("recordFormat", cfg.recordFormat.name)
            put("wipeDays", cfg.recordingAutoDeleteDays)
            put("homeWifiOnly", cfg.homeWifiOnly)
            put("homeWifiGw", cfg.homeWifiGateway)
            put("dropAlert", cfg.dropAlertEnabled)
            put("autoRotate", cfg.autoRotateSipPortOnWifiChange)
            put("autoHeal", cfg.autoHealEnabled)
            put("fastHeal", cfg.fastRc0HealEnabled)
            put("normalize", cfg.normalizeIndianNumbers)
            put("fgs", cfg.useForegroundService)
        }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val ct = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val payload = ByteArray(salt.size + iv.size + ct.size)
        System.arraycopy(salt, 0, payload, 0, salt.size)
        System.arraycopy(iv, 0, payload, salt.size, iv.size)
        System.arraycopy(ct, 0, payload, salt.size + iv.size, ct.size)
        return BACKUP_PREFIX + Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    fun importBackup(encoded: String, passphrase: String, base: IraSipConfig): IraSipConfig {
        val clean = encoded.trim()
        require(clean.startsWith(BACKUP_PREFIX)) { "Invalid backup code format" }
        val payload = Base64.decode(clean.removePrefix(BACKUP_PREFIX), Base64.NO_WRAP)
        require(payload.size > 16 + IV_LEN) { "Backup code is corrupted" }
        val salt = payload.copyOfRange(0, 16)
        val iv = payload.copyOfRange(16, 16 + IV_LEN)
        val ct = payload.copyOfRange(16 + IV_LEN, payload.size)
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val json = JSONObject(String(cipher.doFinal(ct), Charsets.UTF_8))
        val dtmf = runCatching { IraDtmfMode.valueOf(json.optString("dtmfMode", IraDtmfMode.AUTO.name)) }.getOrDefault(IraDtmfMode.AUTO)
        val recFmt = runCatching { IraRecordFormat.valueOf(json.optString("recordFormat", IraRecordFormat.M4A.name)) }.getOrDefault(IraRecordFormat.M4A)
        return base.copy(
            server = json.optString("server", base.server),
            port = json.optInt("port", 5060),
            domain = json.optString("domain", ""),
            outboundProxy = json.optString("proxy", ""),
            outboundProxyPort = json.optInt("proxyPort", 5060),
            username = json.optString("username", ""),
            authUsername = json.optString("authUsername", ""),
            password = json.optString("password", ""),
            displayName = json.optString("displayName", ""),
            enableAgc = json.optBoolean("enableAgc", true),
            micGainPercent = json.optInt("micGain", 100).coerceIn(50, 200),
            speakerGainPercent = json.optInt("spkGain", 100).coerceIn(50, 200),
            enableSoftwareDspFallback = json.optBoolean("swDsp", true),
            dtmfMode = dtmf,
            autoAnswerIncoming = json.optBoolean("autoAnswer", false),
            blockedNumbers = json.optString("blocked", ""),
            autoRecordCalls = json.optBoolean("autoRecord", false),
            recordStereo = json.optBoolean("recordStereo", true),
            recordFormat = recFmt,
            recordingAutoDeleteDays = json.optInt("wipeDays", 30),
            homeWifiOnly = json.optBoolean("homeWifiOnly", false),
            homeWifiGateway = json.optString("homeWifiGw", ""),
            dropAlertEnabled = json.optBoolean("dropAlert", true),
            autoRotateSipPortOnWifiChange = json.optBoolean("autoRotate", true),
            autoHealEnabled = json.optBoolean("autoHeal", true),
            fastRc0HealEnabled = json.optBoolean("fastHeal", true),
            normalizeIndianNumbers = json.optBoolean("normalize", true),
            useForegroundService = json.optBoolean("fgs", true)
        )
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 30_000, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }
}

/**
 * Private app-local SharedPreferences store for host dialer settings screens.
 * Encrypts the saved SIP password via Android Keystore AES-256-GCM automatically.
 */
class IraSipSettingsStore(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    init {
        if (prefs.getInt(KEY_AUDIO_DEFAULTS_VER, 0) < AUDIO_DEFAULTS_VER) {
            prefs.edit()
                .putInt(KEY_PLAY_BUF_MULT, 2)
                .putBoolean(KEY_ENABLE_AEC, true)
                .putBoolean(KEY_ENABLE_NS, true)
                .putBoolean(KEY_USE_VOICE_COMM_SRC, true)
                .putBoolean(KEY_URGENT_AUDIO_PRIO, true)
                .putBoolean(KEY_ENABLE_JB, true)
                .putBoolean(KEY_ENABLE_PLC, true)
                .putBoolean(KEY_DEBUG_RX_CAPTURE, false)
                .putInt(KEY_AUDIO_DEFAULTS_VER, AUDIO_DEFAULTS_VER)
                .apply()
        }
        if (prefs.getInt(KEY_REC_FORMAT_DEFAULTS_VER, 0) < REC_FORMAT_DEFAULTS_VER) {
            prefs.edit()
                .putString(KEY_REC_FORMAT, IraRecordFormat.M4A.name)
                .putInt(KEY_REC_FORMAT_DEFAULTS_VER, REC_FORMAT_DEFAULTS_VER)
                .apply()
        }
        // Transparently migrate any legacy plaintext password to Keystore AES-256-GCM.
        val rawPw = prefs.getString(KEY_PASSWORD, "") ?: ""
        if (rawPw.isNotEmpty() && !IraSecretBox.isEncrypted(rawPw)) {
            val enc = IraSecretBox.encryptLocal(rawPw)
            if (IraSecretBox.isEncrypted(enc)) {
                prefs.edit().putString(KEY_PASSWORD, enc).apply()
            }
        }
    }

    fun load(): IraSipConfig {
        val dtmfRaw = prefs.getString(KEY_DTMF_MODE, IraDtmfMode.AUTO.name) ?: IraDtmfMode.AUTO.name
        val fmtRaw = prefs.getString(KEY_REC_FORMAT, IraRecordFormat.M4A.name) ?: IraRecordFormat.M4A.name
        val rawPw = prefs.getString(KEY_PASSWORD, "") ?: ""
        return IraSipConfig(
            server = prefs.getString(KEY_SERVER, IraBsnlPreset.DEFAULT_SERVER) ?: IraBsnlPreset.DEFAULT_SERVER,
            port = prefs.getInt(KEY_PORT, IraBsnlPreset.DEFAULT_PORT),
            domain = prefs.getString(KEY_DOMAIN, "") ?: "",
            outboundProxy = prefs.getString(KEY_PROXY, "") ?: "",
            outboundProxyPort = prefs.getInt(KEY_PROXY_PORT, IraBsnlPreset.DEFAULT_PORT),
            username = prefs.getString(KEY_USER, "") ?: "",
            authUsername = prefs.getString(KEY_AUTH_USER, "") ?: "",
            password = IraSecretBox.decryptLocal(rawPw),
            displayName = prefs.getString(KEY_DISPLAY_NAME, "") ?: "",
            allowIpRewrite = prefs.getBoolean(KEY_ALLOW_REWRITE, true),
            keepAliveSeconds = prefs.getInt(KEY_KEEPALIVE, 13),
            registerExpirySeconds = prefs.getInt(KEY_EXPIRY, 300),
            preferPcma = prefs.getBoolean(KEY_PREFER_PCMA, true),
            rtpPortStart = prefs.getInt(KEY_RTP_START, 16000),
            rtpPortEnd = prefs.getInt(KEY_RTP_END, 16996),
            playBufferMultiplier = prefs.getInt(KEY_PLAY_BUF_MULT, 2).coerceIn(2, 4),
            enableAec = prefs.getBoolean(KEY_ENABLE_AEC, true),
            enableNoiseSuppressor = prefs.getBoolean(KEY_ENABLE_NS, true),
            enableAgc = prefs.getBoolean(KEY_ENABLE_AGC, true),
            enableSoftwareDspFallback = prefs.getBoolean(KEY_ENABLE_SW_DSP, true),
            micGainPercent = prefs.getInt(KEY_MIC_GAIN, 100).coerceIn(50, 200),
            speakerGainPercent = prefs.getInt(KEY_SPK_GAIN, 100).coerceIn(50, 200),
            useVoiceCommSource = prefs.getBoolean(KEY_USE_VOICE_COMM_SRC, true),
            urgentAudioPriority = prefs.getBoolean(KEY_URGENT_AUDIO_PRIO, true),
            enableJitterBuffer = prefs.getBoolean(KEY_ENABLE_JB, true),
            enablePlc = prefs.getBoolean(KEY_ENABLE_PLC, true),
            debugRxCapture = prefs.getBoolean(KEY_DEBUG_RX_CAPTURE, false),
            dtmfMode = runCatching { IraDtmfMode.valueOf(dtmfRaw) }.getOrDefault(IraDtmfMode.AUTO),
            autoAnswerIncoming = prefs.getBoolean(KEY_AUTO_ANSWER, false),
            blockedNumbers = prefs.getString(KEY_BLOCKED_NUMS, "") ?: "",
            autoRecordCalls = prefs.getBoolean(KEY_AUTO_RECORD, false),
            recordStereo = prefs.getBoolean(KEY_RECORD_STEREO, true),
            recordFormat = runCatching { IraRecordFormat.valueOf(fmtRaw) }.getOrDefault(IraRecordFormat.M4A),
            recordingAutoDeleteDays = prefs.getInt(KEY_REC_AUTO_DELETE_DAYS, 30),
            homeWifiOnly = prefs.getBoolean(KEY_HOME_WIFI_ONLY, false),
            homeWifiGateway = prefs.getString(KEY_HOME_WIFI_GW, "") ?: "",
            dropAlertEnabled = prefs.getBoolean(KEY_DROP_ALERT, true),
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
            userAgent = prefs.getString(KEY_USER_AGENT, "IraPsSIP/1.0") ?: "IraPsSIP/1.0",
            enableDebugLogs = prefs.getBoolean(KEY_DEBUG_LOGS, true)
        )
    }

    fun save(config: IraSipConfig) {
        val encPw = IraSecretBox.encryptLocal(config.password)
        prefs.edit()
            .putString(KEY_SERVER, config.server.trim())
            .putInt(KEY_PORT, config.port)
            .putString(KEY_DOMAIN, config.domain.trim())
            .putString(KEY_PROXY, config.outboundProxy.trim())
            .putInt(KEY_PROXY_PORT, config.outboundProxyPort)
            .putString(KEY_USER, config.username.trim())
            .putString(KEY_AUTH_USER, config.authUsername.trim())
            .putString(KEY_PASSWORD, encPw)
            .putString(KEY_DISPLAY_NAME, config.displayName.trim())
            .putBoolean(KEY_ALLOW_REWRITE, config.allowIpRewrite)
            .putInt(KEY_KEEPALIVE, config.keepAliveSeconds)
            .putInt(KEY_EXPIRY, config.registerExpirySeconds)
            .putBoolean(KEY_PREFER_PCMA, config.preferPcma)
            .putInt(KEY_RTP_START, config.rtpPortStart)
            .putInt(KEY_RTP_END, config.rtpPortEnd)
            .putInt(KEY_PLAY_BUF_MULT, config.playBufferMultiplier.coerceIn(2, 4))
            .putBoolean(KEY_ENABLE_AEC, config.enableAec)
            .putBoolean(KEY_ENABLE_NS, config.enableNoiseSuppressor)
            .putBoolean(KEY_ENABLE_AGC, config.enableAgc)
            .putBoolean(KEY_ENABLE_SW_DSP, config.enableSoftwareDspFallback)
            .putInt(KEY_MIC_GAIN, config.micGainPercent.coerceIn(50, 200))
            .putInt(KEY_SPK_GAIN, config.speakerGainPercent.coerceIn(50, 200))
            .putBoolean(KEY_USE_VOICE_COMM_SRC, config.useVoiceCommSource)
            .putBoolean(KEY_URGENT_AUDIO_PRIO, config.urgentAudioPriority)
            .putBoolean(KEY_ENABLE_JB, config.enableJitterBuffer)
            .putBoolean(KEY_ENABLE_PLC, config.enablePlc)
            .putBoolean(KEY_DEBUG_RX_CAPTURE, config.debugRxCapture)
            .putString(KEY_DTMF_MODE, config.dtmfMode.name)
            .putBoolean(KEY_AUTO_ANSWER, config.autoAnswerIncoming)
            .putString(KEY_BLOCKED_NUMS, config.blockedNumbers)
            .putBoolean(KEY_AUTO_RECORD, config.autoRecordCalls)
            .putBoolean(KEY_RECORD_STEREO, config.recordStereo)
            .putString(KEY_REC_FORMAT, config.recordFormat.name)
            .putInt(KEY_REC_AUTO_DELETE_DAYS, config.recordingAutoDeleteDays)
            .putBoolean(KEY_HOME_WIFI_ONLY, config.homeWifiOnly)
            .putString(KEY_HOME_WIFI_GW, config.homeWifiGateway.trim())
            .putBoolean(KEY_DROP_ALERT, config.dropAlertEnabled)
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

    fun isPasswordEncrypted(): Boolean =
        IraSecretBox.isEncrypted(prefs.getString(KEY_PASSWORD, "") ?: "")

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
        private const val KEY_PLAY_BUF_MULT = "play_buffer_mult"
        private const val KEY_ENABLE_AEC = "enable_aec"
        private const val KEY_ENABLE_NS = "enable_ns"
        private const val KEY_ENABLE_AGC = "enable_agc"
        private const val KEY_ENABLE_SW_DSP = "enable_sw_dsp_fallback"
        private const val KEY_MIC_GAIN = "mic_gain_pct"
        private const val KEY_SPK_GAIN = "speaker_gain_pct"
        private const val KEY_USE_VOICE_COMM_SRC = "use_voice_comm_source"
        private const val KEY_URGENT_AUDIO_PRIO = "urgent_audio_priority"
        private const val KEY_ENABLE_JB = "enable_jitter_buffer"
        private const val KEY_ENABLE_PLC = "enable_plc"
        private const val KEY_DEBUG_RX_CAPTURE = "debug_rx_capture"
        private const val KEY_DTMF_MODE = "dtmf_mode"
        private const val KEY_AUTO_ANSWER = "auto_answer_incoming"
        private const val KEY_BLOCKED_NUMS = "blocked_numbers"
        private const val KEY_AUTO_RECORD = "auto_record_calls"
        private const val KEY_RECORD_STEREO = "record_stereo"
        private const val KEY_REC_FORMAT = "record_format"
        private const val KEY_REC_FORMAT_DEFAULTS_VER = "rec_format_defaults_ver"
        private const val REC_FORMAT_DEFAULTS_VER = 1
        private const val KEY_REC_AUTO_DELETE_DAYS = "rec_auto_delete_days"
        private const val KEY_HOME_WIFI_ONLY = "home_wifi_only"
        private const val KEY_HOME_WIFI_GW = "home_wifi_gw"
        private const val KEY_DROP_ALERT = "drop_alert_enabled"
        private const val KEY_AUDIO_DEFAULTS_VER = "audio_defaults_ver"
        private const val AUDIO_DEFAULTS_VER = 2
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
