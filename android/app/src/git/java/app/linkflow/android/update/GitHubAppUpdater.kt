package app.linkflow.android.update

import android.content.SharedPreferences
import app.linkflow.android.data.AppUpdater
import app.linkflow.android.data.AppUpdater.Phase
import app.linkflow.android.data.AppUpdater.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** GitHub のリリースに付いている APK */
data class ReleaseApk(
    val version: String,
    val url: String,
    val sizeBytes: Long,
    /** GitHub が計算した SHA-256。古いリリースには無いことがある */
    val sha256: String?,
)

/**
 * GitHub のリリースを 1 日 1 回確認し、押されたら APK をダウンロードしてインストールの確認画面を開く。
 * 壊れたファイルや、今のアプリと署名が違うファイルは使わない。
 */
class GitHubAppUpdater(
    private val currentVersion: String,
    private val prefs: SharedPreferences,
    private val downloadDir: File,
    private val canStart: () -> Boolean,
    private val verify: (File) -> Boolean,
    private val launchInstaller: (File) -> Unit,
    private val apiUrl: String = LATEST_RELEASE_URL,
    private val isAllowedUrl: (String) -> Boolean = ::isGitHubReleaseUrl,
    private val now: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AppUpdater {

    override val supported = true

    private val _state = MutableStateFlow(State())
    override val state: StateFlow<State> = _state.asStateFlow()

    private var found: ReleaseApk? = null
    private var lastAttemptAt: Long? = null

    /** 画面に出す状態で判断する。処理の終わりを待つ形だと、結果が出た直後に押された操作を取りこぼす */
    private val isWorking: Boolean
        get() = _state.value.phase == Phase.CHECKING || _state.value.phase == Phase.DOWNLOADING

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    override var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()

    override fun shouldNotify(version: String): Boolean =
        autoCheckEnabled && prefs.getString(KEY_DISMISSED_VERSION, null) != version

    override fun dismissNotice(version: String) =
        prefs.edit().putString(KEY_DISMISSED_VERSION, version).apply()

    override fun checkIfDue() {
        if (!autoCheckEnabled || !canStart() || _state.value.phase == Phase.AVAILABLE) return
        // 失敗が続くときに、アプリを開くたびに通信しない
        lastAttemptAt?.let { if (now() - it in 0 until RETRY_INTERVAL_MS) return }
        // 前に見つけた新しい版をまだ入れていなければ、1 日たっていなくても確認し直す（アプリの再起動で表示が消えるため）
        val pending = prefs.getString(KEY_FOUND_VERSION, null)?.let { isNewerVersion(it, currentVersion) } == true
        if (!pending && now() - prefs.getLong(KEY_LAST_CHECK, 0L) in 0 until CHECK_INTERVAL_MS) return
        check()
    }

    @Synchronized
    override fun check() {
        if (isWorking) return
        lastAttemptAt = now()
        _state.value = State(Phase.CHECKING)
        scope.launch {
            try {
                val release = fetchLatest()?.takeIf { isNewerVersion(it.version, currentVersion) }
                found = release
                prefs.edit()
                    .putLong(KEY_LAST_CHECK, now())
                    .putString(KEY_FOUND_VERSION, release?.version)
                    .apply()
                if (release == null) {
                    // 更新し終わったあとの、いらなくなった APK を消す
                    downloadDir.deleteRecursively()
                    _state.value = State(Phase.LATEST)
                } else {
                    _state.value = available(release)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.value = State(Phase.ERROR, message = CHECK_FAILED)
            }
        }
    }

    @Synchronized
    override fun downloadAndInstall() {
        val release = found ?: return
        if (isWorking) return
        if (!canStart()) {
            _state.value = available(release, "発表中やファイルの送受信中は更新できません。終わってからお試しください")
            return
        }
        _state.value = available(release).copy(phase = Phase.DOWNLOADING)
        scope.launch {
            val message = try {
                val apk = download(release)
                when {
                    !verify(apk) -> {
                        apk.delete()
                        "ダウンロードしたファイルが、今の LinkFlow と同じ作者のものか確かめられなかったため、使いませんでした"
                    }
                    // ダウンロードの間に発表や送受信が始まっていたら、確認画面をかぶせない
                    !canStart() -> "ダウンロードできました。もう一度押すとインストールに進みます"
                    else -> {
                        launchInstaller(apk)
                        null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "ダウンロードできませんでした。インターネットにつながっているか確かめて、もう一度お試しください"
            }
            // 確認画面でやめても、もう一度押せるようにしておく
            _state.value = available(release, message)
        }
    }

    private fun available(release: ReleaseApk, message: String? = null) =
        State(Phase.AVAILABLE, version = release.version, sizeBytes = release.sizeBytes, message = message)

    private fun fetchLatest(): ReleaseApk? {
        val request = Request.Builder().url(apiUrl).header("Accept", "application/vnd.github+json").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return parseRelease(response.body?.string().orEmpty(), isAllowedUrl)
        }
    }

    /** ダウンロード済みならそれを使う。大きさか SHA-256 が合わないときは消して失敗にする */
    private fun download(release: ReleaseApk): File {
        val target = File(downloadDir, "LinkFlow-${release.version}.apk")
        if (target.exists() && matches(target, release)) return target
        downloadDir.deleteRecursively()
        if (!downloadDir.mkdirs()) throw IOException("保存先を作れませんでした")
        val part = File(downloadDir, "download.part")
        client.newCall(Request.Builder().url(release.url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("空の応答")
            part.outputStream().use { out ->
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > release.sizeBytes) throw IOException("大きさが違います")
                    out.write(buffer, 0, read)
                    val percent = (total * 100 / release.sizeBytes).toInt()
                    if (percent != _state.value.percent) _state.value = _state.value.copy(percent = percent)
                }
            }
        }
        if (!matches(part, release) || !part.renameTo(target)) {
            part.delete()
            throw IOException("ファイルが壊れています")
        }
        return target
    }

    private fun matches(file: File, release: ReleaseApk): Boolean =
        file.length() == release.sizeBytes && (release.sha256 == null || sha256Of(file) == release.sha256)

    companion object {
        const val LATEST_RELEASE_URL = "https://api.github.com/repos/ichida0828/linkflow/releases/latest"
        const val CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L
        const val RETRY_INTERVAL_MS = 60 * 60 * 1000L
        private const val CHECK_FAILED =
            "更新を確認できませんでした。インターネットにつながっているか確かめて、もう一度お試しください"
        private const val KEY_AUTO_CHECK = "auto_check"
        private const val KEY_LAST_CHECK = "last_check_at"
        private const val KEY_FOUND_VERSION = "found_version"
        private const val KEY_DISMISSED_VERSION = "dismissed_version"
    }
}

/** このリポジトリのリリースに付いたファイルの URL だけを使う */
fun isGitHubReleaseUrl(url: String): Boolean =
    url.startsWith("https://github.com/ichida0828/linkflow/releases/download/")

/** 「3.4.0」形式の数字を左から比べる。読めない形なら新しいとみなさない */
fun isNewerVersion(candidate: String, current: String): Boolean {
    val a = parseVersion(candidate) ?: return false
    val b = parseVersion(current) ?: return false
    for (i in 0 until maxOf(a.size, b.size)) {
        val diff = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
        if (diff != 0) return diff > 0
    }
    return false
}

private fun parseVersion(text: String): List<Int>? {
    val parts = text.trim().removePrefix("v").split('.').map { it.toIntOrNull() ?: return null }
    return parts.takeIf { list -> list.all { it >= 0 } }
}

/** GitHub の releases/latest の応答から APK を取り出す。APK が付いていないリリース（PC だけの版など）は null */
fun parseRelease(json: String, isAllowedUrl: (String) -> Boolean = ::isGitHubReleaseUrl): ReleaseApk? {
    val root = JSONObject(json)
    val version = root.getString("tag_name").removePrefix("v")
    if (parseVersion(version) == null) return null
    val assets = root.optJSONArray("assets") ?: return null
    for (i in 0 until assets.length()) {
        val asset = assets.getJSONObject(i)
        if (asset.optString("name") != "LinkFlow-$version.apk") continue
        val url = asset.optString("browser_download_url")
        val size = asset.optLong("size")
        if (size <= 0L || !isAllowedUrl(url)) return null
        val sha256 = asset.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase()
        return ReleaseApk(version, url, size, sha256)
    }
    return null
}

private fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
