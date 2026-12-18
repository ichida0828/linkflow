package app.linkflow.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 「ご意見を送る」。中継サーバーの POST {relayUrl}/feedback に JSON を送る（認証なし）。
 * 本文・連絡先はログに出さない。
 */
object FeedbackSender {
    const val MAX_MESSAGE_LENGTH = 4000
    const val MAX_CONTACT_LENGTH = 200

    /** 「アプリの版・端末の機種」として付ける値。Build.* は呼び出し側から渡す（JVM テストのため） */
    data class AppInfo(
        val appVersion: String,
        val edition: String,
        val device: String,
        val os: String,
    )

    sealed class Result {
        object Success : Result()
        /** HTTP の失敗（状態コード） */
        data class HttpError(val code: Int) : Result()
        /** 通信そのものの失敗 */
        object NetworkError : Result()
    }

    /** 画面に出す版・機種の短い説明（例「LinkFlow 2.1.0（Git 版）・XQ-EC44・Android 16」） */
    fun describeAppInfo(info: AppInfo): String {
        val editionLabel = when (info.edition) {
            "git" -> "Git 版"
            "play" -> "Play 版"
            else -> info.edition
        }
        return "LinkFlow ${info.appVersion}（$editionLabel）・${info.device}・${info.os}"
    }

    /** 接続の状態の送信用文字列。未接続は "none" */
    fun transportValue(transport: Protocol.TransportType): String =
        if (transport == Protocol.TransportType.DISCONNECTED) "none" else transport.wireValue

    /** 送る JSON。空の任意項目と、付けないことにした情報は入れない */
    fun buildJson(
        message: String,
        contact: String,
        appInfo: AppInfo?,
        transport: String?,
    ): String = JSONObject().apply {
        put("platform", "android")
        put("message", message.trim().take(MAX_MESSAGE_LENGTH))
        contact.trim().take(MAX_CONTACT_LENGTH).takeIf { it.isNotEmpty() }?.let { put("contact", it) }
        if (appInfo != null) {
            appInfo.appVersion.trim().takeIf { it.isNotEmpty() }?.let { put("appVersion", it) }
            appInfo.edition.trim().takeIf { it.isNotEmpty() }?.let { put("edition", it) }
            appInfo.device.trim().takeIf { it.isNotEmpty() }?.let { put("device", it) }
            appInfo.os.trim().takeIf { it.isNotEmpty() }?.let { put("os", it) }
        }
        transport?.trim()?.takeIf { it.isNotEmpty() }?.let { put("transport", it) }
    }.toString()

    /** 結果を利用者向けの日本語の案内にする。成功のときは null */
    fun errorMessage(result: Result): String? = when (result) {
        Result.Success -> null
        Result.NetworkError -> "送れませんでした。インターネットにつながっているか確かめてください"
        is Result.HttpError -> when (result.code) {
            429 -> "送る回数が多すぎます。少し時間をおいてから送ってください"
            400, 413 -> "内容を送れませんでした。本文が長すぎないか確かめてください"
            else -> "送れませんでした。時間をおいてもう一度お試しください"
        }
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /** relayUrl の末尾の / を除いて /feedback をつなぐ */
    fun feedbackUrl(relayUrl: String): String = relayUrl.trim().trimEnd('/') + "/feedback"

    suspend fun send(relayUrl: String, jsonBody: String): Result = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(feedbackUrl(relayUrl))
                .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) Result.Success else Result.HttpError(response.code)
            }
        } catch (_: IOException) {
            Result.NetworkError
        } catch (_: IllegalArgumentException) {
            // URL が不正なときなど
            Result.NetworkError
        }
    }
}
