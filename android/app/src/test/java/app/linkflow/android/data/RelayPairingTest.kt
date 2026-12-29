package app.linkflow.android.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

/** 中継経由のペアリング（QR の relayPair、purpose=pair の URL、中継に回す判定）の単体テスト */
class RelayPairingTest {

    private val fingerprint = "0123456789abcdef".repeat(4)

    private fun encode(extra: JSONObject.() -> Unit): String {
        val json = JSONObject().apply {
            put("v", 1)
            put("pcId", "pc-uuid-1234")
            put("pcName", "DESKTOP-MAIN")
            put("hosts", JSONArray(listOf("192.168.1.20")))
            put("port", 51820)
            put("pairToken", "a".repeat(64))
            put("certFingerprint", fingerprint)
            put("relayUrl", "https://relay.example.workers.dev")
            extra()
        }.toString()
        val data = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        return "linkflow://pair?data=$data"
    }

    private fun payload(relayPair: Boolean, relayUrl: String?) = Protocol.PairingPayload(
        version = 1,
        pcId = "pc",
        pcName = "PC",
        hosts = listOf("192.168.1.20"),
        port = 51820,
        pairToken = "t",
        certFingerprint = fingerprint,
        relayUrl = relayUrl,
        relayPair = relayPair,
    )

    @Test
    fun buildRelayWsUrl_purposeなしは従来どおり() {
        assertEquals(
            "wss://relay.example.com/ws?room=r1&role=android",
            RelayClient.buildRelayWsUrl("https://relay.example.com/", "r1"),
        )
    }

    @Test
    fun buildRelayWsUrl_purposeがあれば末尾に付く() {
        assertEquals(
            "wss://relay.example.com/ws?room=r1&role=android&purpose=pair",
            RelayClient.buildRelayWsUrl("https://relay.example.com", "r1", RelayClient.PURPOSE_PAIR),
        )
    }

    @Test
    fun parsePairingUri_relayPairあり() {
        val p = Protocol.parsePairingUri(encode { put("relayPair", true) })
        assertTrue(p.relayPair)
    }

    @Test
    fun parsePairingUri_relayPairなしはfalse() {
        val p = Protocol.parsePairingUri(encode { })
        assertFalse(p.relayPair)
    }

    @Test
    fun parsePairingUri_本人確認の印() {
        assertTrue(Protocol.parsePairingUri(encode { put("pairProof", 1) }).pairProof)
        // 3.5.0 までの PC の QR には印がない
        assertFalse(Protocol.parsePairingUri(encode { }).pairProof)
    }

    @Test
    fun 中継に回す判定_relayPairとrelayUrlがそろえば回す() {
        val p = payload(relayPair = true, relayUrl = "https://relay.example.com")
        assertTrue(Protocol.canPairViaRelay(p))
        assertTrue(Protocol.shouldTryRelayPairing(p, directRejectedByPc = false))
    }

    @Test
    fun 中継に回す判定_PCが拒否したときは回さない() {
        val p = payload(relayPair = true, relayUrl = "https://relay.example.com")
        assertFalse(Protocol.shouldTryRelayPairing(p, directRejectedByPc = true))
    }

    @Test
    fun 中継に回す判定_relayPairがfalseやrelayUrlなしは回さない() {
        assertFalse(Protocol.shouldTryRelayPairing(payload(false, "https://relay.example.com"), false))
        assertFalse(Protocol.shouldTryRelayPairing(payload(true, null), false))
        assertFalse(Protocol.shouldTryRelayPairing(payload(true, "not a url"), false))
    }
}
