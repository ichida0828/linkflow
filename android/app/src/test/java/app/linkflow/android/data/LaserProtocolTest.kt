package app.linkflow.android.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LaserProtocolTest {

    @Test
    fun laserStart_json() {
        val json = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.LaserStart("primary")))
        assertEquals("remote_input", json.getString("type"))
        assertEquals("laser_start", json.getString("action"))
        assertEquals("primary", json.getString("display"))
        val def = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.LaserStart("xx")))
        assertEquals("external", def.getString("display"))
    }

    @Test
    fun laserMove_json_isClamped() {
        val json = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.LaserMove(0.012f, -3f)))
        assertEquals("laser_move", json.getString("action"))
        assertEquals(0.012, json.getDouble("dx"), 1e-6)
        assertEquals(-1.0, json.getDouble("dy"), 1e-9)
    }

    @Test
    fun laserStop_json() {
        val json = JSONObject(Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.LaserStop))
        assertEquals("remote_input", json.getString("type"))
        assertEquals("laser_stop", json.getString("action"))
    }
}
