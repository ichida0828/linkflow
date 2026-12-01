package app.linkflow.android.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class ProtocolTest {

    private val validFingerprint = "0123456789abcdef".repeat(4)

    @Test
    fun parsePairingUri_validPayload_succeeds() {
        val json = JSONObject().apply {
            put("v", 1)
            put("pcId", "pc-uuid-1234")
            put("pcName", "DESKTOP-MAIN")
            put("hosts", JSONArray(listOf("192.168.1.20", "100.64.0.5")))
            put("port", 51820)
            put("pairToken", "a".repeat(64))
            put("certFingerprint", validFingerprint.uppercase())
        }.toString()

        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        val uri = "linkflow://pair?data=$encoded"

        val payload = Protocol.parsePairingUri(uri)
        assertEquals(1, payload.version)
        assertEquals("pc-uuid-1234", payload.pcId)
        assertEquals("DESKTOP-MAIN", payload.pcName)
        assertEquals(listOf("192.168.1.20", "100.64.0.5"), payload.hosts)
        assertEquals(51820, payload.port)
        assertEquals("a".repeat(64), payload.pairToken)
        assertEquals(validFingerprint, payload.certFingerprint)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parsePairingUri_invalidScheme_throws() {
        Protocol.parsePairingUri("https://example.com/pair?data=abc")
    }

    @Test(expected = IllegalArgumentException::class)
    fun parsePairingUri_invalidFingerprint_throws() {
        val json = JSONObject().apply {
            put("v", 1)
            put("pcId", "pc-1")
            put("pcName", "PC")
            put("hosts", JSONArray(listOf("192.168.1.2")))
            put("port", 51820)
            put("pairToken", "tok")
            put("certFingerprint", "short-fp")
        }.toString()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        Protocol.parsePairingUri("linkflow://pair?data=$encoded")
    }

    @Test(expected = IllegalArgumentException::class)
    fun parsePairingUri_unsupportedVersion_throws() {
        val json = JSONObject().apply {
            put("v", 2)
            put("pcId", "pc-1")
            put("pcName", "PC")
            put("hosts", JSONArray(listOf("192.168.1.2")))
            put("port", 51820)
            put("pairToken", "tok")
            put("certFingerprint", validFingerprint)
        }.toString()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        Protocol.parsePairingUri("linkflow://pair?data=$encoded")
    }

    @Test
    fun urlValidation_acceptsHttpAndHttpsOnly() {
        assertTrue(Protocol.isValidHttpUrl("https://example.com/path?a=1"))
        assertTrue(Protocol.isValidHttpUrl("http://192.168.1.1:8080"))
        assertEquals("https://example.com", Protocol.normalizeHttpUrl("  https://example.com  "))

        assertFalse(Protocol.isValidHttpUrl("javascript:alert(1)"))
        assertFalse(Protocol.isValidHttpUrl("file:///etc/passwd"))
        assertFalse(Protocol.isValidHttpUrl("intent://scan/#Intent;end"))
        assertFalse(Protocol.isValidHttpUrl("https://"))
        assertNull(Protocol.normalizeHttpUrl("   "))
    }

    @Test
    fun wsJsonAndParsing_matchProtocolSpec() {
        val hello = JSONObject(
            Protocol.buildHelloJson(
                deviceId = "dev-1",
                deviceName = "Xperia 1 VI",
                transport = Protocol.TransportType.LAN,
                isMetered = false,
                androidPort = 51821,
                tailscaleIp = null,
            ),
        )
        assertEquals("hello", hello.getString("type"))
        assertEquals("lan", hello.getString("transport"))
        assertTrue(hello.isNull("tailscaleIp"))

        val event = Protocol.parseWsInboundEvent("""{"type":"open_url","url":"https://example.org"}""")
        assertTrue(event is Protocol.WsInboundEvent.OpenUrl)
        assertEquals("https://example.org", (event as Protocol.WsInboundEvent.OpenUrl).url)

        val ping = Protocol.parseWsInboundEvent("""{"type":"ping","ts":1733000000000}""")
        assertTrue(ping is Protocol.WsInboundEvent.Ping)
        assertEquals(1733000000000L, (ping as Protocol.WsInboundEvent.Ping).ts)
    }

    @Test
    fun tailscaleIpRange_boundaryCheck() {
        assertTrue(NetworkMonitor.isTailscaleIp("100.64.0.1"))
        assertTrue(NetworkMonitor.isTailscaleIp("100.127.255.254"))
        assertFalse(NetworkMonitor.isTailscaleIp("100.63.255.255"))
        assertFalse(NetworkMonitor.isTailscaleIp("100.128.0.1"))
        assertFalse(NetworkMonitor.isTailscaleIp("192.168.1.10"))
    }

    @Test
    fun phase2WsBuildersAndParsers_matchProtocolSpec() {
        val clipText = "こんにちは LinkFlow"
        val clipHash = Protocol.sha256Hex(clipText)
        val clipJson = JSONObject(Protocol.buildClipboardSyncJson(clipText, clipHash, Protocol.ORIGIN_ANDROID, 1733000000000L))
        assertEquals("clipboard_sync", clipJson.getString("type"))
        assertEquals("text", clipJson.getString("kind"))
        assertEquals(clipText, clipJson.getString("text"))
        assertEquals(clipHash, clipJson.getString("hash"))
        assertEquals("android", clipJson.getString("origin"))

        val clipInbound = Protocol.parseWsInboundEvent(
            """{"type":"clipboard_sync","kind":"text","text":"from pc","hash":"$clipHash","origin":"pc","ts":1733000000001}""",
        )
        assertTrue(clipInbound is Protocol.WsInboundEvent.ClipboardSync)
        clipInbound as Protocol.WsInboundEvent.ClipboardSync
        assertEquals("from pc", clipInbound.text)
        assertEquals("pc", clipInbound.origin)

        val posted = JSONObject(
            Protocol.buildNotificationPostedJson(
                key = "0|jp.naver.line.android|1|null|100",
                packageName = "jp.naver.line.android",
                appName = "LINE",
                title = "田中",
                text = "認証コード 123456",
                otpCode = "123456",
                canReply = true,
                postedAt = 1733000000000L,
            ),
        )
        assertEquals("notification_posted", posted.getString("type"))
        assertEquals("123456", posted.getString("otpCode"))
        assertTrue(posted.getBoolean("canReply"))

        val postedNoOtp = JSONObject(
            Protocol.buildNotificationPostedJson(
                key = "k2",
                packageName = "com.example",
                appName = "App",
                title = "t",
                text = "hello",
                otpCode = null,
                canReply = false,
                postedAt = 1L,
            ),
        )
        assertTrue(postedNoOtp.isNull("otpCode"))

        val removed = JSONObject(Protocol.buildNotificationRemovedJson("k2"))
        assertEquals("notification_removed", removed.getString("type"))
        assertEquals("k2", removed.getString("key"))

        val replyInbound = Protocol.parseWsInboundEvent("""{"type":"notification_reply","key":"k1","text":"了解！"}""")
        assertTrue(replyInbound is Protocol.WsInboundEvent.NotificationReply)
        assertEquals("了解！", (replyInbound as Protocol.WsInboundEvent.NotificationReply).text)

        val move = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.MouseMove(12, -8)))
        assertEquals("remote_input", move.getString("type"))
        assertEquals("mouse_move", move.getString("action"))
        assertEquals(12, move.getInt("dx"))
        assertEquals(-8, move.getInt("dy"))

        val click = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.MouseClick("right", true)))
        assertEquals("mouse_click", click.getString("action"))
        assertEquals("right", click.getString("button"))
        assertTrue(click.getBoolean("doubleClick"))

        val textCmd = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.TextInput("日本語テスト")))
        assertEquals("text_input", textCmd.getString("action"))
        assertEquals("日本語テスト", textCmd.getString("text"))

        val keyCmd = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.KeyPress("alt_tab")))
        assertEquals("key_press", keyCmd.getString("action"))
        assertEquals("alt_tab", keyCmd.getString("key"))

        val mediaCmd = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.Media("vol_up")))
        assertEquals("media", mediaCmd.getString("action"))
        assertEquals("vol_up", mediaCmd.getString("command"))

        val powerCmd = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.Power("lock")))
        assertEquals("power", powerCmd.getString("action"))
        assertEquals("lock", powerCmd.getString("command"))

        val deviceStatus = JSONObject(Protocol.buildDeviceStatusJson(batteryLevel = 78, isCharging = true, ts = 1733000000000L))
        assertEquals("device_status", deviceStatus.getString("type"))
        assertEquals(78, deviceStatus.getInt("batteryLevel"))
        assertTrue(deviceStatus.getBoolean("isCharging"))

        val findPhoneInbound = Protocol.parseWsInboundEvent("""{"type":"find_phone","action":"start"}""")
        assertTrue(findPhoneInbound is Protocol.WsInboundEvent.FindPhone)
        assertEquals("start", (findPhoneInbound as Protocol.WsInboundEvent.FindPhone).action)
    }
}
