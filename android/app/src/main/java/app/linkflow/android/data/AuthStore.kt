package app.linkflow.android.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import java.util.UUID

/**
 * ペアリング済み PC 情報・端末識別子・各種設定を SharedPreferences で永続化するストア。
 */
class AuthStore(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    enum class MeteredSyncMode(
        val wireValue: String,
        val label: String,
        val description: String,
    ) {
        THUMBNAIL_ONLY(
            wireValue = "thumbnail_only",
            label = "サムネイルのみ自動同期",
            description = "PC でクリック/ドラッグ時に原本を取得します（既定）",
        ),
        FULL_SYNC(
            wireValue = "full_sync",
            label = "通常通り自動同期",
            description = "モバイル回線でも Wi-Fi と同様に自動同期します",
        ),
        MANUAL_ONLY(
            wireValue = "manual_only",
            label = "自動同期オフ（手動送信のみ）",
            description = "写真追加の自動通知を止め、手動スワイプ送信・URL 送信のみ許可します",
        );

        companion object {
            fun fromWire(value: String?): MeteredSyncMode =
                entries.firstOrNull { it.wireValue == value } ?: THUMBNAIL_ONLY
        }
    }

    companion object {
        private const val PREFS_NAME = "linkflow_auth_prefs"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_PC_ID = "pc_id"
        private const val KEY_PC_NAME = "pc_name"
        private const val KEY_AUTH_TOKEN = "auth_token"
        private const val KEY_PC_CERT_FINGERPRINT = "pc_cert_fingerprint"
        private const val KEY_LAST_HOSTS = "last_hosts"
        private const val KEY_RELAY_ENABLED = "relay_enabled"
        private const val KEY_RELAY_URL = "relay_url"
        private const val KEY_MANUAL_PC_IP = "manual_pc_ip"
        private const val KEY_PC_PORT = "pc_port"
        private const val KEY_METERED_SYNC_MODE = "metered_sync_mode"
        private const val KEY_DATA_SAVER_ON_METERED = "data_saver_on_metered"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_ONBOARDING_SHOWN = "onboarding_shown"
        private const val KEY_POINTER_SENSITIVITY = "pointer_sensitivity"
        private const val KEY_CLIPBOARD_SYNC_ENABLED = "clipboard_sync_enabled"
        private const val KEY_NOTIFICATION_MIRROR_ENABLED = "notification_mirror_enabled"
        private const val KEY_NOTIFICATION_FILTER_MODE = "notification_filter_mode"
        private const val KEY_ALLOWED_NOTIFICATION_PACKAGES = "allowed_notification_packages"
        private const val MAX_SAVED_HOSTS = 10

        const val FILTER_MODE_ALL = "all"
        const val FILTER_MODE_ALLOWLIST = "allowlist"
        const val DEFAULT_RELAY_URL = "https://linkflow-relay.linkflow.workers.dev"

        // 以前の既定の中継 URL（ハッシュで保持）。保存済みの設定やペアリング情報に残っていたら新しい既定へ置き換える
        val LEGACY_RELAY_URL_SHA256 = setOf("863beda35267889ceb8c5f05164700d7e44c701c46349227e875f68d2af87ac0")

        // 末尾の / を除いた URL の SHA-256 が旧既定のハッシュ一覧にあれば true
        fun isLegacyRelayUrl(url: String, legacyHashes: Set<String> = LEGACY_RELAY_URL_SHA256): Boolean {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(url.trim().trimEnd('/').toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) } in legacyHashes
        }
    }

    @Synchronized
    fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getDeviceName(): String {
        val saved = prefs.getString(KEY_DEVICE_NAME, null)?.takeIf { it.isNotBlank() }
        if (saved != null) return saved
        val model = Build.MODEL?.takeIf { it.isNotBlank() }
        return model ?: "Android 端末"
    }

    fun setDeviceName(name: String) {
        val trimmed = name.trim()
        prefs.edit().putString(KEY_DEVICE_NAME, trimmed).apply()
    }

    var pcId: String?
        get() = prefs.getString(KEY_PC_ID, null)?.takeIf { it.isNotBlank() }
        private set(value) = prefs.edit().putString(KEY_PC_ID, value).apply()

    var pcName: String?
        get() = prefs.getString(KEY_PC_NAME, null)?.takeIf { it.isNotBlank() }
        private set(value) = prefs.edit().putString(KEY_PC_NAME, value).apply()

    var authToken: String?
        get() = prefs.getString(KEY_AUTH_TOKEN, null)?.takeIf { it.isNotBlank() }
        private set(value) = prefs.edit().putString(KEY_AUTH_TOKEN, value).apply()

    var pcCertFingerprint: String?
        get() = prefs.getString(KEY_PC_CERT_FINGERPRINT, null)?.takeIf { it.isNotBlank() }
        private set(value) = prefs.edit().putString(KEY_PC_CERT_FINGERPRINT, value).apply()

    var relayEnabled: Boolean
        get() = prefs.getBoolean(KEY_RELAY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_RELAY_ENABLED, value).apply()

    var relayUrl: String
        get() {
            val stored = prefs.getString(KEY_RELAY_URL, null)?.trim() ?: return DEFAULT_RELAY_URL
            if (isLegacyRelayUrl(stored)) {
                prefs.edit().putString(KEY_RELAY_URL, DEFAULT_RELAY_URL).apply()
                return DEFAULT_RELAY_URL
            }
            return stored
        }
        set(value) {
            var normalized = Protocol.normalizeHttpUrl(value)?.trimEnd('/').orEmpty()
            if (isLegacyRelayUrl(normalized)) normalized = DEFAULT_RELAY_URL
            prefs.edit().putString(KEY_RELAY_URL, normalized).apply()
        }

    var manualPcIp: String?
        get() = prefs.getString(KEY_MANUAL_PC_IP, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_MANUAL_PC_IP, value?.trim()?.takeIf { it.isNotEmpty() }).apply()

    var pcPort: Int
        get() = prefs.getInt(KEY_PC_PORT, Protocol.PC_PORT).takeIf { it in 1..65535 } ?: Protocol.PC_PORT
        set(value) {
            val valid = value.takeIf { it in 1..65535 } ?: Protocol.PC_PORT
            prefs.edit().putInt(KEY_PC_PORT, valid).apply()
        }

    var meteredSyncMode: MeteredSyncMode
        get() {
            val saved = prefs.getString(KEY_METERED_SYNC_MODE, null)
            if (saved != null) return MeteredSyncMode.fromWire(saved)
            if (prefs.contains(KEY_DATA_SAVER_ON_METERED)) {
                return if (prefs.getBoolean(KEY_DATA_SAVER_ON_METERED, true)) {
                    MeteredSyncMode.THUMBNAIL_ONLY
                } else {
                    MeteredSyncMode.FULL_SYNC
                }
            }
            return MeteredSyncMode.THUMBNAIL_ONLY
        }
        set(value) {
            prefs.edit().putString(KEY_METERED_SYNC_MODE, value.wireValue).apply()
        }

    fun effectiveMeteredForPc(networkIsMetered: Boolean): Boolean =
        networkIsMetered && meteredSyncMode != MeteredSyncMode.FULL_SYNC

    fun shouldSuppressAutoPhotoPush(networkIsMetered: Boolean): Boolean =
        networkIsMetered && meteredSyncMode == MeteredSyncMode.MANUAL_ONLY

    /** リモコン（タッチパッド）のポインタ感度。設定画面のスライダーで変更する */
    var pointerSensitivity: Float
        get() = prefs.getFloat(KEY_POINTER_SENSITIVITY, 1.5f).coerceIn(0.5f, 3.0f)
        set(value) = prefs.edit().putFloat(KEY_POINTER_SENSITIVITY, value.coerceIn(0.5f, 3.0f)).apply()

    var serviceEnabled: Boolean
        get() = prefs.getBoolean(KEY_SERVICE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SERVICE_ENABLED, value).apply()

    /** 初回の使い方ガイドを表示済みか。ペアリング解除では消さない */
    var onboardingShown: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_SHOWN, value).apply()

    var clipboardSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_SYNC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_CLIPBOARD_SYNC_ENABLED, value).apply()

    var notificationMirrorEnabled: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_MIRROR_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATION_MIRROR_ENABLED, value).apply()

    var notificationFilterMode: String
        get() {
            val saved = prefs.getString(KEY_NOTIFICATION_FILTER_MODE, FILTER_MODE_ALL)
            return if (saved == FILTER_MODE_ALLOWLIST) FILTER_MODE_ALLOWLIST else FILTER_MODE_ALL
        }
        set(value) {
            val normalized = if (value == FILTER_MODE_ALLOWLIST) FILTER_MODE_ALLOWLIST else FILTER_MODE_ALL
            prefs.edit().putString(KEY_NOTIFICATION_FILTER_MODE, normalized).apply()
        }

    var allowedNotificationPackages: Set<String>
        get() {
            val raw = prefs.getString(KEY_ALLOWED_NOTIFICATION_PACKAGES, null) ?: return emptySet()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptySet()
            return buildSet {
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i).trim()
                    if (pkg.isNotEmpty()) add(pkg)
                }
            }
        }
        set(value) {
            val cleaned = value.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
            val arr = JSONArray().apply { cleaned.forEach { put(it) } }
            prefs.edit().putString(KEY_ALLOWED_NOTIFICATION_PACKAGES, arr.toString()).apply()
        }

    fun isNotificationPackageAllowed(packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        return if (notificationFilterMode == FILTER_MODE_ALLOWLIST) {
            pkg in allowedNotificationPackages
        } else {
            true
        }
    }

    fun getLastHosts(): List<String> {
        val raw = prefs.getString(KEY_LAST_HOSTS, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val h = arr.optString(i).trim()
                if (h.isNotEmpty() && h !in this) add(h)
            }
        }
    }

    @Synchronized
    fun setLastHosts(hosts: List<String>) {
        val distinct = hosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_SAVED_HOSTS)
        val arr = JSONArray().apply { distinct.forEach { put(it) } }
        prefs.edit().putString(KEY_LAST_HOSTS, arr.toString()).apply()
    }

    @Synchronized
    fun addOrPromoteHost(host: String) {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return
        val updated = listOf(trimmed) + getLastHosts().filterNot { it == trimmed }
        setLastHosts(updated)
    }

    fun isPaired(): Boolean =
        pcId != null && authToken != null && pcCertFingerprint != null

    @Synchronized
    fun savePairing(
        pcId: String,
        pcName: String,
        authToken: String,
        pcCertFingerprint: String,
        hosts: List<String>,
        pcPort: Int = Protocol.PC_PORT,
        relayUrl: String? = null,
    ) {
        val distinctHosts = hosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_SAVED_HOSTS)
        val arr = JSONArray().apply { distinctHosts.forEach { put(it) } }
        val normalizedRelayUrl = Protocol.normalizeHttpUrl(relayUrl)?.trimEnd('/')
        prefs.edit()
            .putString(KEY_PC_ID, pcId.trim())
            .putString(KEY_PC_NAME, pcName.trim())
            .putString(KEY_AUTH_TOKEN, authToken.trim())
            .putString(KEY_PC_CERT_FINGERPRINT, Protocol.normalizeFingerprint(pcCertFingerprint))
            .putString(KEY_LAST_HOSTS, arr.toString())
            .putInt(KEY_PC_PORT, pcPort.takeIf { it in 1..65535 } ?: Protocol.PC_PORT)
            .apply {
                if (!normalizedRelayUrl.isNullOrEmpty()) {
                    putString(KEY_RELAY_URL, normalizedRelayUrl)
                }
            }
            .apply()
    }

    @Synchronized
    fun clearPairing() {
        prefs.edit()
            .remove(KEY_PC_ID)
            .remove(KEY_PC_NAME)
            .remove(KEY_AUTH_TOKEN)
            .remove(KEY_PC_CERT_FINGERPRINT)
            .remove(KEY_LAST_HOSTS)
            .remove(KEY_RELAY_URL)
            .remove(KEY_MANUAL_PC_IP)
            .remove(KEY_PC_PORT)
            .apply()
    }
}
