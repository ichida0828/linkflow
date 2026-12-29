package app.linkflow.android.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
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

    /** ペアリング済みの PC 1 台ぶんの情報（スマホ 1 台 ⇄ 複数 PC で、PC ごとに持つ） */
    data class PairedPc(
        val pcId: String,
        val pcName: String,
        val authToken: String,
        val pcCertFingerprint: String,
        val hosts: List<String> = emptyList(),
        val pcPort: Int = Protocol.PC_PORT,
        /** この PC とつなぐ中継サーバー。null なら共通の設定（なければ既定）を使う。空文字は「使わない」 */
        val relayUrl: String? = null,
    )

    init {
        migrateLegacySinglePcIfNeeded()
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
        private const val KEY_PAIRED_PCS_JSON = "paired_pcs_json"
        private const val KEY_ACTIVE_PC_ID = "active_pc_id"
        private const val KEY_FREE_CODE = "entitlement_free_code"
        private const val KEY_PLAY_PURCHASE_TOKEN = "entitlement_play_purchase_token"
        private const val KEY_PLAY_SUBSCRIPTION_ACTIVE = "entitlement_play_subscription_active"
        private const val KEY_PLAY_TRIAL_PERIOD = "play_trial_period"
        private const val KEY_PLAY_TRIAL_PRICE = "play_trial_price"
        private const val KEY_PLAY_TRIAL_ENDS_AT = "play_trial_ends_at"
        private const val KEY_PLAY_TRIAL_WILL_RENEW = "play_trial_will_renew"
        private const val KEY_PLAY_TRIAL_REMINDER_SHOWN = "play_trial_reminder_shown"
        private const val KEY_METERED_SYNC_MODE = "metered_sync_mode"
        private const val KEY_DATA_SAVER_ON_METERED = "data_saver_on_metered"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_ONBOARDING_SHOWN = "onboarding_shown"
        private const val KEY_GUIDE_STEP = "guide_step"
        private const val KEY_POINTER_SENSITIVITY = "pointer_sensitivity"
        private const val KEY_CLIPBOARD_SYNC_ENABLED = "clipboard_sync_enabled"
        private const val KEY_NOTIFICATION_MIRROR_ENABLED = "notification_mirror_enabled"
        private const val KEY_SYNC_CONSENT_ANSWERED = "sync_consent_answered"
        private const val KEY_PHOTO_LIST_ENABLED = "photo_list_enabled"
        private const val KEY_NOTIFICATION_CONSENT = "notification_consent_given"
        private const val KEY_NOTIFICATION_FILTER_MODE = "notification_filter_mode"
        private const val KEY_ALLOWED_NOTIFICATION_PACKAGES = "allowed_notification_packages"
        private const val MAX_SAVED_HOSTS = 10
        private const val MAX_PAIRED_PCS = 10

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

        /** 公式の中継か。購入の情報や無料コードは、ここにだけ送る */
        fun isOfficialRelay(url: String): Boolean =
            Protocol.normalizeHttpUrl(url)?.trimEnd('/').equals(DEFAULT_RELAY_URL, ignoreCase = true)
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

    /** アクティブ（いま接続する対象）の PC の情報。以下の pcId / pcName / authToken / pcCertFingerprint はその値 */
    val pcId: String? get() = getActivePc()?.pcId

    val pcName: String? get() = getActivePc()?.pcName?.takeIf { it.isNotBlank() }

    val authToken: String? get() = getActivePc()?.authToken?.takeIf { it.isNotBlank() }

    val pcCertFingerprint: String? get() = getActivePc()?.pcCertFingerprint?.takeIf { it.isNotBlank() }

    var relayEnabled: Boolean
        get() = prefs.getBoolean(KEY_RELAY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_RELAY_ENABLED, value).apply()

    /** アクティブ PC とつなぐ中継サーバー。PC ごとに持ち、ある PC の設定がほかの PC の通信に影響しないようにする */
    var relayUrl: String
        get() = relayUrlOf(getActivePc())
        @Synchronized
        set(value) {
            var normalized = Protocol.normalizeHttpUrl(value)?.trimEnd('/').orEmpty()
            if (isLegacyRelayUrl(normalized)) normalized = DEFAULT_RELAY_URL
            val id = activePcId
            if (id == null) {
                prefs.edit().putString(KEY_RELAY_URL, normalized).apply()
            } else {
                updatePc(id) { it.copy(relayUrl = normalized) }
            }
        }

    /** [pc] とつなぐ中継サーバー。PC ごとの設定がない登録（3.5.0 まで）は、以前の共通の設定を使う */
    fun relayUrlOf(pc: PairedPc?): String {
        val stored = (pc?.relayUrl ?: prefs.getString(KEY_RELAY_URL, null))?.trim() ?: return DEFAULT_RELAY_URL
        return if (isLegacyRelayUrl(stored)) DEFAULT_RELAY_URL else stored
    }

    var manualPcIp: String?
        get() = prefs.getString(KEY_MANUAL_PC_IP, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_MANUAL_PC_IP, value?.trim()?.takeIf { it.isNotEmpty() }).apply()

    /** アクティブ PC の PC 側ポート。保存先は PC ごと */
    var pcPort: Int
        get() = getActivePc()?.pcPort?.takeIf { it in 1..65535 } ?: Protocol.PC_PORT
        set(value) {
            val id = activePcId ?: return
            setPcPortFor(id, value)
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

    /** 使い方ガイドを終えたか、やめたか（true なら自動では出さない）。ペアリング解除では消さない */
    var onboardingShown: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_SHOWN, value).apply()

    /** 使い方ガイドの途中の段（続きから始めるための記録）。途中でなければ null */
    var guideStep: String?
        get() = prefs.getString(KEY_GUIDE_STEP, null)
        set(value) = prefs.edit().putString(KEY_GUIDE_STEP, value).apply()

    var clipboardSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_SYNC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_CLIPBOARD_SYNC_ENABLED, value).apply()

    /** PC の写真一覧に、スマホの最近の写真を出すか（公開版の設定で切り替える） */
    var photoListEnabled: Boolean
        get() = prefs.getBoolean(KEY_PHOTO_LIST_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PHOTO_LIST_ENABLED, value).apply()

    /** クリップボードと最近の写真を自動で送る説明に、同意する・しないを答えたか（公開版で使う） */
    val syncConsentAnswered: Boolean
        get() = prefs.getBoolean(KEY_SYNC_CONSENT_ANSWERED, false)

    /** 説明への答えを保存する。同意しなければ両方オフにする（あとから設定で 1 つずつオンにできる） */
    fun answerSyncConsent(agreed: Boolean) {
        prefs.edit()
            .putBoolean(KEY_CLIPBOARD_SYNC_ENABLED, agreed)
            .putBoolean(KEY_PHOTO_LIST_ENABLED, agreed)
            .putBoolean(KEY_SYNC_CONSENT_ANSWERED, true)
            .apply()
    }

    /** クリップボードを自動で同期してよいか。[consentRequired]（公開版）では、答えるまで同期しない */
    fun canSyncClipboard(consentRequired: Boolean): Boolean =
        clipboardSyncEnabled && (!consentRequired || syncConsentAnswered)

    /** 最近の写真を PC に見せてよいか。[consentRequired]（公開版）では、答えるまで見せない */
    fun canSharePhotoList(consentRequired: Boolean): Boolean =
        !consentRequired || (syncConsentAnswered && photoListEnabled)

    var notificationMirrorEnabled: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_MIRROR_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATION_MIRROR_ENABLED, value).apply()

    /** 通知の中身を PC へ送ることに、アプリ内の説明を読んで同意したか（公開版で使う） */
    var notificationConsentGiven: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_CONSENT, false)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATION_CONSENT, value).apply()

    /** 通知を PC へ送ってよいか。[consentRequired]（公開版）では、転送がオンでも同意があるまで送らない */
    fun canMirrorNotifications(consentRequired: Boolean): Boolean =
        notificationMirrorEnabled && (!consentRequired || notificationConsentGiven)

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

    /** アクティブ PC の接続先ホスト履歴 */
    fun getLastHosts(): List<String> = getActivePc()?.hosts.orEmpty()

    @Synchronized
    fun addOrPromoteHost(host: String) {
        val id = activePcId ?: return
        addOrPromoteHostFor(id, host)
    }

    /** 指定 PC のホスト履歴の先頭へ host を入れる（非アクティブ PC のホスト情報の更新にも使う） */
    @Synchronized
    fun addOrPromoteHostFor(pcId: String, host: String) {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return
        updatePc(pcId) { pc ->
            pc.copy(hosts = normalizeHosts(listOf(trimmed) + pc.hosts.filterNot { it == trimmed }))
        }
    }

    @Synchronized
    fun setPcPortFor(pcId: String, port: Int) {
        val valid = port.takeIf { it in 1..65535 } ?: Protocol.PC_PORT
        updatePc(pcId) { it.copy(pcPort = valid) }
    }

    fun isPaired(): Boolean = getActivePc() != null

    // ===== 複数 PC（スマホ 1 台 ⇄ 複数 PC。同時に接続するのはアクティブな 1 台だけ） =====

    /** ペアリング済みの PC 一覧（登録順） */
    @Synchronized
    fun getPairedPcs(): List<PairedPc> = readPcs()

    /** アクティブ PC の pcId。未設定・不正なときは先頭の PC を使う */
    val activePcId: String?
        get() = getActivePc()?.pcId

    @Synchronized
    fun getActivePc(): PairedPc? {
        val pcs = readPcs()
        if (pcs.isEmpty()) return null
        val activeId = prefs.getString(KEY_ACTIVE_PC_ID, null)
        return pcs.firstOrNull { it.pcId == activeId } ?: pcs.first()
    }

    /** アクティブ PC を切り替える。登録のない pcId なら false */
    @Synchronized
    fun setActivePc(pcId: String): Boolean {
        if (readPcs().none { it.pcId == pcId }) return false
        prefs.edit().putString(KEY_ACTIVE_PC_ID, pcId).apply()
        return true
    }

    /** 登録済み PC の pcId → authToken */
    @Synchronized
    fun getPcTokens(): Map<String, String> =
        readPcs().filter { it.authToken.isNotBlank() }.associate { it.pcId to it.authToken }

    /**
     * 受け取ったトークンと一致する PC を探す。全 PC を最後まで定数時間で比較し、
     * 比較時間から「どの PC のトークンに近いか」が漏れないようにする。
     */
    fun findPcByToken(provided: String): PairedPc? =
        matchPcByToken(getPairedPcs(), provided)

    /** 1 台だけペアリング解除する。アクティブ PC を外したときは残りの先頭がアクティブになる */
    @Synchronized
    fun removePc(pcId: String) {
        val remaining = readPcs().filterNot { it.pcId == pcId }
        writePcs(remaining)
        val edit = prefs.edit()
        if (prefs.getString(KEY_ACTIVE_PC_ID, null) == pcId) {
            if (remaining.isEmpty()) {
                edit.remove(KEY_ACTIVE_PC_ID)
            } else {
                edit.putString(KEY_ACTIVE_PC_ID, remaining.first().pcId)
            }
        }
        edit.apply()
        if (remaining.isEmpty()) resetPerPairingSettings()
    }

    /**
     * PC を追加する（同じ pcId は上書き）。追加した PC がアクティブになる。
     * 既存のペアリングは残す。
     */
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
        val id = pcId.trim()
        val current = readPcs()
        val pc = PairedPc(
            pcId = id,
            pcName = pcName.trim(),
            authToken = authToken.trim(),
            pcCertFingerprint = Protocol.normalizeFingerprint(pcCertFingerprint),
            hosts = normalizeHosts(hosts),
            pcPort = pcPort.takeIf { it in 1..65535 } ?: Protocol.PC_PORT,
            relayUrl = Protocol.normalizeHttpUrl(relayUrl)?.trimEnd('/')?.takeIf { it.isNotEmpty() }
                ?: current.firstOrNull { it.pcId == id }?.relayUrl,
        )
        val replaced = if (current.any { it.pcId == id }) {
            current.map { if (it.pcId == id) pc else it }
        } else {
            (current + pc).takeLast(MAX_PAIRED_PCS)
        }
        writePcs(replaced)
        prefs.edit().putString(KEY_ACTIVE_PC_ID, id).apply()
    }

    /** すべての PC のペアリングを解除する */
    @Synchronized
    fun clearPairing() {
        writePcs(emptyList())
        prefs.edit().remove(KEY_ACTIVE_PC_ID).apply()
        resetPerPairingSettings()
    }

    private fun resetPerPairingSettings() {
        prefs.edit()
            .remove(KEY_RELAY_URL)
            .remove(KEY_MANUAL_PC_IP)
            .apply()
    }

    // ===== 外出先の通信の利用資格（無料コード・Play の定期購入） =====

    /** 入力された無料コード。空なら null */
    var freeCode: String?
        get() = prefs.getString(KEY_FREE_CODE, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_FREE_CODE, value?.trim()?.takeIf { it.isNotEmpty() }).apply()

    /** Play の定期購入の purchaseToken（play 版だけが保存する）。ヘッダーに使う */
    var playPurchaseToken: String?
        get() = prefs.getString(KEY_PLAY_PURCHASE_TOKEN, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_PLAY_PURCHASE_TOKEN, value?.trim()?.takeIf { it.isNotEmpty() }).apply()

    /** 最後に確かめた定期購入の状態。未確認は null */
    var playSubscriptionActive: Boolean?
        get() = if (prefs.contains(KEY_PLAY_SUBSCRIPTION_ACTIVE)) {
            prefs.getBoolean(KEY_PLAY_SUBSCRIPTION_ACTIVE, false)
        } else {
            null
        }
        set(value) {
            val edit = prefs.edit()
            if (value == null) edit.remove(KEY_PLAY_SUBSCRIPTION_ACTIVE) else edit.putBoolean(KEY_PLAY_SUBSCRIPTION_ACTIVE, value)
            edit.apply()
        }

    // 無料期間が終わる前のお知らせ（play 版だけが保存する）

    /** 購入画面で選んだ無料期間（ISO 8601）。購入が済んだら [playTrialEndsAtMs] に変えて消す */
    var playTrialPeriod: String?
        get() = prefs.getString(KEY_PLAY_TRIAL_PERIOD, null)
        set(value) = prefs.edit().putString(KEY_PLAY_TRIAL_PERIOD, value).apply()

    /** 無料期間のあとの価格の表示 */
    var playTrialPrice: String?
        get() = prefs.getString(KEY_PLAY_TRIAL_PRICE, null)
        set(value) = prefs.edit().putString(KEY_PLAY_TRIAL_PRICE, value).apply()

    /** 無料期間が終わる日時の見込み */
    var playTrialEndsAtMs: Long?
        get() = prefs.getLong(KEY_PLAY_TRIAL_ENDS_AT, 0L).takeIf { it > 0L }
        set(value) = prefs.edit().putLong(KEY_PLAY_TRIAL_ENDS_AT, value ?: 0L).apply()

    /** 自動更新が続くか。解約すると false */
    var playTrialWillRenew: Boolean
        get() = prefs.getBoolean(KEY_PLAY_TRIAL_WILL_RENEW, true)
        set(value) = prefs.edit().putBoolean(KEY_PLAY_TRIAL_WILL_RENEW, value).apply()

    var playTrialReminderShown: Boolean
        get() = prefs.getBoolean(KEY_PLAY_TRIAL_REMINDER_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_PLAY_TRIAL_REMINDER_SHOWN, value).apply()

    // ===== 保存形式（PC 一覧は JSON 配列。旧単一形式からは初回に自動移行する） =====

    private fun normalizeHosts(hosts: List<String>): List<String> =
        hosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_SAVED_HOSTS)

    /** 直前に解析した保存データとその結果。通信のたびに読まれるので、中身が同じ間は解析し直さない */
    private var parsedPcs: Pair<String, List<PairedPc>>? = null

    /** 呼び出し側で必ず @Synchronized にする */
    private fun readPcs(): List<PairedPc> {
        val raw = prefs.getString(KEY_PAIRED_PCS_JSON, null) ?: return emptyList()
        parsedPcs?.let { (cachedRaw, pcs) -> if (cachedRaw == raw) return pcs }
        return parsePcs(raw).also { parsedPcs = raw to it }
    }

    private fun parsePcs(raw: String): List<PairedPc> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("pcId").trim()
                val token = o.optString("authToken").trim()
                val fingerprint = o.optString("pcCertFingerprint").trim()
                if (id.isEmpty() || token.isEmpty() || fingerprint.isEmpty()) continue
                val hostsArr = o.optJSONArray("hosts")
                val hosts = buildList {
                    if (hostsArr != null) for (j in 0 until hostsArr.length()) add(hostsArr.optString(j))
                }
                add(
                    PairedPc(
                        pcId = id,
                        pcName = o.optString("pcName").trim(),
                        authToken = token,
                        pcCertFingerprint = fingerprint,
                        hosts = normalizeHosts(hosts),
                        pcPort = o.optInt("pcPort", Protocol.PC_PORT).takeIf { it in 1..65535 } ?: Protocol.PC_PORT,
                        relayUrl = if (o.has("relayUrl")) o.optString("relayUrl").trim() else null,
                    ),
                )
            }
        }
    }

    private fun writePcs(pcs: List<PairedPc>) {
        val arr = JSONArray()
        pcs.forEach { pc ->
            arr.put(
                JSONObject()
                    .put("pcId", pc.pcId)
                    .put("pcName", pc.pcName)
                    .put("authToken", pc.authToken)
                    .put("pcCertFingerprint", pc.pcCertFingerprint)
                    .put("hosts", JSONArray().apply { pc.hosts.forEach { put(it) } })
                    .put("pcPort", pc.pcPort)
                    .apply { pc.relayUrl?.let { put("relayUrl", it) } },
            )
        }
        prefs.edit().putString(KEY_PAIRED_PCS_JSON, arr.toString()).apply()
    }

    private fun updatePc(pcId: String, transform: (PairedPc) -> PairedPc) {
        val pcs = readPcs()
        if (pcs.none { it.pcId == pcId }) return
        writePcs(pcs.map { if (it.pcId == pcId) transform(it) else it })
    }

    /** 旧形式（PC 1 台ぶんのキー）が残っていたら、複数 PC の形式へ 1 回だけ移す。既存のペアリングを失わない */
    @Synchronized
    private fun migrateLegacySinglePcIfNeeded() {
        if (prefs.contains(KEY_PAIRED_PCS_JSON)) return
        val legacyId = prefs.getString(KEY_PC_ID, null)?.takeIf { it.isNotBlank() }
        val legacyToken = prefs.getString(KEY_AUTH_TOKEN, null)?.takeIf { it.isNotBlank() }
        val legacyFingerprint = prefs.getString(KEY_PC_CERT_FINGERPRINT, null)?.takeIf { it.isNotBlank() }
        if (legacyId != null && legacyToken != null && legacyFingerprint != null) {
            val hosts = prefs.getString(KEY_LAST_HOSTS, null)
                ?.let { raw -> runCatching { JSONArray(raw) }.getOrNull() }
                ?.let { arr -> List(arr.length()) { arr.optString(it) } }
                .orEmpty()
            val pc = PairedPc(
                pcId = legacyId,
                pcName = prefs.getString(KEY_PC_NAME, null).orEmpty(),
                authToken = legacyToken,
                pcCertFingerprint = legacyFingerprint,
                hosts = normalizeHosts(hosts),
                pcPort = prefs.getInt(KEY_PC_PORT, Protocol.PC_PORT).takeIf { it in 1..65535 } ?: Protocol.PC_PORT,
            )
            writePcs(listOf(pc))
            prefs.edit().putString(KEY_ACTIVE_PC_ID, legacyId).apply()
        } else {
            writePcs(emptyList())
        }
        prefs.edit()
            .remove(KEY_PC_ID)
            .remove(KEY_PC_NAME)
            .remove(KEY_AUTH_TOKEN)
            .remove(KEY_PC_CERT_FINGERPRINT)
            .remove(KEY_LAST_HOSTS)
            .remove(KEY_PC_PORT)
            .apply()
    }
}

/**
 * provided と一致するトークンの PC を返す（なければ null）。
 * 全 PC を途中で打ち切らずに MessageDigest.isEqual で比較する（定数時間）。
 */
internal fun matchPcByToken(pcs: List<AuthStore.PairedPc>, provided: String): AuthStore.PairedPc? {
    val providedBytes = provided.trim().toByteArray(Charsets.UTF_8)
    if (providedBytes.isEmpty()) return null
    var found: AuthStore.PairedPc? = null
    for (pc in pcs) {
        val expected = pc.authToken.trim().toByteArray(Charsets.UTF_8)
        val same = expected.isNotEmpty() && java.security.MessageDigest.isEqual(providedBytes, expected)
        if (same && found == null) found = pc
    }
    return found
}
