package app.linkflow.android.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackSenderTest {
    private val info = FeedbackSender.AppInfo("2.1.0", "git", "XQ-EC44", "Android 16")

    @Test
    fun 全部付けたJSON() {
        val o = JSONObject(FeedbackSender.buildJson("こんにちは", "a@example.com", info, "relay"))
        assertEquals("android", o.getString("platform"))
        assertEquals("こんにちは", o.getString("message"))
        assertEquals("a@example.com", o.getString("contact"))
        assertEquals("2.1.0", o.getString("appVersion"))
        assertEquals("git", o.getString("edition"))
        assertEquals("XQ-EC44", o.getString("device"))
        assertEquals("Android 16", o.getString("os"))
        assertEquals("relay", o.getString("transport"))
    }

    @Test
    fun フラグが外れた情報はJSONに入れない() {
        val o = JSONObject(FeedbackSender.buildJson("本文", "", null, null))
        assertEquals(setOf("platform", "message"), o.keys().asSequence().toSet())
    }

    @Test
    fun 端末情報だけ外すと接続の状態は残る() {
        val o = JSONObject(FeedbackSender.buildJson("本文", "", null, "lan"))
        assertFalse(o.has("device"))
        assertFalse(o.has("appVersion"))
        assertEquals("lan", o.getString("transport"))
    }

    @Test
    fun 空や空白の任意項目は送らない() {
        val blank = FeedbackSender.AppInfo(" ", "", "  ", "")
        val o = JSONObject(FeedbackSender.buildJson("本文", "   ", blank, "  "))
        assertEquals(setOf("platform", "message"), o.keys().asSequence().toSet())
    }

    @Test
    fun 前後の空白は除く() {
        val o = JSONObject(FeedbackSender.buildJson("  本文\n", "  me@x.jp ", info, null))
        assertEquals("本文", o.getString("message"))
        assertEquals("me@x.jp", o.getString("contact"))
    }

    @Test
    fun 長さの上限で切る() {
        val o = JSONObject(
            FeedbackSender.buildJson("あ".repeat(5000), "c".repeat(300), null, null),
        )
        assertEquals(4000, o.getString("message").length)
        assertEquals(200, o.getString("contact").length)
    }

    @Test
    fun 状態コードから案内() {
        assertNull(FeedbackSender.errorMessage(FeedbackSender.Result.Success))
        assertTrue(FeedbackSender.errorMessage(FeedbackSender.Result.HttpError(429))!!.contains("回数が多すぎます"))
        assertTrue(FeedbackSender.errorMessage(FeedbackSender.Result.HttpError(400))!!.contains("長すぎない"))
        assertEquals(
            FeedbackSender.errorMessage(FeedbackSender.Result.HttpError(400)),
            FeedbackSender.errorMessage(FeedbackSender.Result.HttpError(413)),
        )
        assertTrue(FeedbackSender.errorMessage(FeedbackSender.Result.HttpError(500))!!.contains("時間をおいて"))
        assertTrue(FeedbackSender.errorMessage(FeedbackSender.Result.HttpError(415))!!.contains("時間をおいて"))
        assertTrue(FeedbackSender.errorMessage(FeedbackSender.Result.NetworkError)!!.contains("インターネット"))
    }

    @Test
    fun transportの文字列化() {
        assertEquals("none", FeedbackSender.transportValue(Protocol.TransportType.DISCONNECTED))
        assertEquals("lan", FeedbackSender.transportValue(Protocol.TransportType.LAN))
        assertEquals("relay", FeedbackSender.transportValue(Protocol.TransportType.RELAY))
        assertEquals("p2p", FeedbackSender.transportValue(Protocol.TransportType.P2P))
        assertEquals("tethering", FeedbackSender.transportValue(Protocol.TransportType.TETHERING))
    }

    @Test
    fun 版と機種の表示() {
        assertEquals("LinkFlow 2.1.0（Git 版）・XQ-EC44・Android 16", FeedbackSender.describeAppInfo(info))
        assertTrue(FeedbackSender.describeAppInfo(info.copy(edition = "play")).contains("Play 版"))
    }

    @Test
    fun 送り先URL() {
        assertEquals("https://r.example/feedback", FeedbackSender.feedbackUrl("https://r.example/"))
        assertEquals("https://r.example/feedback", FeedbackSender.feedbackUrl("https://r.example"))
    }
}
