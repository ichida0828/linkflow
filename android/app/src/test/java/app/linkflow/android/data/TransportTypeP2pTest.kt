package app.linkflow.android.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportTypeP2pTest {

    private val wifi = NetworkMonitor.NetworkSnapshot(isMetered = false, isWifiConnected = true)

    @Test
    fun P2Pの送信値はp2pで_中継のトンネル経由として扱う() {
        assertEquals("p2p", Protocol.TransportType.P2P.wireValue)
        assertTrue(Protocol.TransportType.P2P.viaRelayTunnel)
        assertTrue(Protocol.TransportType.RELAY.viaRelayTunnel)
        assertFalse(Protocol.TransportType.LAN.viaRelayTunnel)
        assertFalse(Protocol.TransportType.TETHERING.viaRelayTunnel)
        assertFalse(Protocol.TransportType.DISCONNECTED.viaRelayTunnel)
    }

    @Test
    fun network_statusにp2pを入れて送れる() {
        val json = JSONObject(Protocol.buildNetworkStatusJson(Protocol.TransportType.P2P, isMetered = true))
        assertEquals("network_status", json.getString("type"))
        assertEquals("p2p", json.getString("transport"))
        assertTrue(json.getBoolean("isMetered"))
    }

    @Test
    fun 今のIPは渡したときだけ入る() {
        val status = JSONObject(
            Protocol.buildNetworkStatusJson(Protocol.TransportType.P2P, isMetered = false, lanIps = listOf("192.168.0.5")),
        )
        assertEquals("192.168.0.5", status.getJSONArray("lanIps").getString(0))
        val hello = JSONObject(
            Protocol.buildHelloJson("dev", "Phone", Protocol.TransportType.RELAY, isMetered = false, lanIps = listOf("192.168.0.5")),
        )
        assertEquals(1, hello.getJSONArray("lanIps").length())
        assertFalse(JSONObject(Protocol.buildNetworkStatusJson(Protocol.TransportType.LAN, false)).has("lanIps"))
    }

    @Test
    fun 経路の判定_中継でP2Pが開いていればp2p() {
        assertEquals(
            Protocol.TransportType.P2P,
            NetworkMonitor.resolveTransport(Protocol.RELAY_VIRTUAL_HOST, wifi, isRelay = true, isP2p = true),
        )
        assertEquals(
            Protocol.TransportType.RELAY,
            NetworkMonitor.resolveTransport(Protocol.RELAY_VIRTUAL_HOST, wifi, isRelay = true, isP2p = false),
        )
        // 直結の WebSocket があるときは P2P にならない（isRelay が false）
        assertEquals(
            Protocol.TransportType.LAN,
            NetworkMonitor.resolveTransport("192.168.0.2", wifi, isRelay = false, isP2p = true),
        )
    }
}
