package app.linkflow.android.data

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class P2pFramingTest {

    private fun bytes(size: Int, seed: Int = 7): ByteArray = ByteArray(size) { ((it * 31 + seed) and 0xFF).toByte() }

    private fun roundTrip(frame: ByteArray): ByteArray? {
        val reassembler = P2pFraming.Reassembler()
        var out: ByteArray? = null
        for (part in P2pFraming.split(frame)) {
            out = reassembler.push(part) ?: out
        }
        return out
    }

    @Test
    fun 定数はPC側と同じ値() {
        assertEquals(60 * 1024, P2pFraming.MAX_SEGMENT_BYTES)
        assertEquals(4 * 1024 * 1024, P2pFraming.MAX_FRAME_BYTES)
        assertEquals("linkflow", P2pFraming.CHANNEL_LABEL)
        assertEquals(0x00.toByte(), P2pFraming.SEG_WHOLE)
        assertEquals(0x01.toByte(), P2pFraming.SEG_FIRST)
        assertEquals(0x02.toByte(), P2pFraming.SEG_MIDDLE)
        assertEquals(0x03.toByte(), P2pFraming.SEG_LAST)
        assertEquals(
            listOf("stun:stun.cloudflare.com:3478", "stun:stun.l.google.com:19302"),
            P2pFraming.ICE_SERVER_URLS,
        )
    }

    @Test
    fun 空フレームと小さなフレームは単独1メッセージ() {
        val empty = P2pFraming.split(ByteArray(0))
        assertEquals(1, empty.size)
        assertArrayEquals(byteArrayOf(P2pFraming.SEG_WHOLE), empty[0])

        val small = bytes(100)
        val parts = P2pFraming.split(small)
        assertEquals(1, parts.size)
        assertEquals(P2pFraming.SEG_WHOLE, parts[0][0])
        assertArrayEquals(small, roundTrip(small))
        assertArrayEquals(ByteArray(0), roundTrip(ByteArray(0)))
    }

    @Test
    fun ちょうど60KiBは単独_1バイト超えると2つに分かれる() {
        val exact = bytes(P2pFraming.MAX_SEGMENT_BYTES)
        val exactParts = P2pFraming.split(exact)
        assertEquals(1, exactParts.size)
        assertEquals(1 + P2pFraming.MAX_SEGMENT_BYTES, exactParts[0].size)

        val over = bytes(P2pFraming.MAX_SEGMENT_BYTES + 1)
        val overParts = P2pFraming.split(over)
        assertEquals(2, overParts.size)
        assertEquals(P2pFraming.SEG_FIRST, overParts[0][0])
        assertEquals(P2pFraming.SEG_LAST, overParts[1][0])
        assertEquals(1 + P2pFraming.MAX_SEGMENT_BYTES, overParts[0].size)
        assertEquals(2, overParts[1].size)
        assertArrayEquals(over, roundTrip(over))
    }

    @Test
    fun 複数に分けたときの区切りは最初_途中_最後() {
        val frame = bytes(P2pFraming.MAX_SEGMENT_BYTES * 3 + 10)
        val parts = P2pFraming.split(frame)
        assertEquals(4, parts.size)
        assertEquals(
            listOf(P2pFraming.SEG_FIRST, P2pFraming.SEG_MIDDLE, P2pFraming.SEG_MIDDLE, P2pFraming.SEG_LAST),
            parts.map { it[0] },
        )
        assertTrue(parts.all { it.size - 1 <= P2pFraming.MAX_SEGMENT_BYTES })
        assertArrayEquals(frame, roundTrip(frame))
    }

    @Test
    fun 上限ちょうどの4MiBは通り_超えると例外() {
        val max = bytes(P2pFraming.MAX_FRAME_BYTES)
        assertArrayEquals(max, roundTrip(max))
        try {
            P2pFraming.split(ByteArray(P2pFraming.MAX_FRAME_BYTES + 1))
            fail("上限超えは例外にするはず")
        } catch (_: IllegalArgumentException) {
            // 想定どおり
        }
    }

    @Test
    fun 再構成は途中の完成では返さない() {
        val frame = bytes(P2pFraming.MAX_SEGMENT_BYTES * 2 + 5)
        val parts = P2pFraming.split(frame)
        val r = P2pFraming.Reassembler()
        assertNull(r.push(parts[0]))
        assertTrue(r.isAssembling())
        assertNull(r.push(parts[1]))
        assertArrayEquals(frame, r.push(parts[2]))
        assertFalse(r.isAssembling())
    }

    @Test
    fun 順序が食い違った断片は捨てる() {
        val r = P2pFraming.Reassembler()
        // 最初なしの途中・最後は無視
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_MIDDLE, 1, 2)))
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_LAST, 1, 2)))
        // 未知の区切りは途中経過も捨てる
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_FIRST, 1)))
        assertTrue(r.isAssembling())
        assertNull(r.push(byteArrayOf(0x09, 1)))
        assertFalse(r.isAssembling())
        // 空メッセージは無視
        assertNull(r.push(ByteArray(0)))
    }

    @Test
    fun 組み立て途中に単独が来たら途中経過を捨てて単独を受理する() {
        val r = P2pFraming.Reassembler()
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_FIRST, 1, 2, 3)))
        val whole = r.push(byteArrayOf(P2pFraming.SEG_WHOLE, 9, 8))
        assertArrayEquals(byteArrayOf(9, 8), whole)
        assertFalse(r.isAssembling())
        // 捨てた途中経過の続きは受け付けない
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_LAST, 4)))
    }

    @Test
    fun 組み立て途中にもう一度最初が来たら最初からやり直す() {
        val r = P2pFraming.Reassembler()
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_FIRST, 1, 1)))
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_FIRST, 2, 2)))
        assertArrayEquals(byteArrayOf(2, 2, 3), r.push(byteArrayOf(P2pFraming.SEG_LAST, 3)))
    }

    @Test
    fun 再構成の上限を超えたら捨てる() {
        val r = P2pFraming.Reassembler(maxFrameBytes = 10)
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_FIRST, 1, 2, 3, 4, 5, 6)))
        assertNull(r.push(byteArrayOf(P2pFraming.SEG_LAST, 1, 2, 3, 4, 5)))
        assertFalse(r.isAssembling())
        // 単独が上限超え
        assertNull(r.push(ByteArray(12) { if (it == 0) P2pFraming.SEG_WHOLE else 1 }))
        // 上限ちょうどは通る
        assertNotNull(r.push(ByteArray(11) { if (it == 0) P2pFraming.SEG_WHOLE else 1 }))
    }

    @Test
    fun 小さい分割サイズでも往復できる() {
        val frame = bytes(100)
        val parts = P2pFraming.split(frame, maxSegmentBytes = 30)
        assertEquals(4, parts.size)
        val r = P2pFraming.Reassembler()
        var out: ByteArray? = null
        for (p in parts) out = r.push(p) ?: out
        assertArrayEquals(frame, out)
    }

    // ---- シグナリング ----

    private fun json(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    @Test
    fun offerを解析できる() {
        val sig = P2pFraming.parseSignal(json("""{"t":"offer","sdp":"v=0\r\no=- 1 2 IN IP4 127.0.0.1"}"""))
        assertEquals(P2pFraming.InSignal.Offer("v=0\r\no=- 1 2 IN IP4 127.0.0.1"), sig)
    }

    @Test
    fun offerのsdpが空や欠けていると無視() {
        assertNull(P2pFraming.parseSignal(json("""{"t":"offer","sdp":""}""")))
        assertNull(P2pFraming.parseSignal(json("""{"t":"offer"}""")))
        assertNull(P2pFraming.parseSignal(json("""{"t":"offer","sdp":5}""")))
    }

    @Test
    fun iceを解析できる_midやindexがなくても許す() {
        assertEquals(
            P2pFraming.InSignal.Ice("candidate:1 1 udp 1 1.2.3.4 5 typ host", "0", 0),
            P2pFraming.parseSignal(
                json("""{"t":"ice","candidate":"candidate:1 1 udp 1 1.2.3.4 5 typ host","sdpMid":"0","sdpMLineIndex":0}"""),
            ),
        )
        assertEquals(
            P2pFraming.InSignal.Ice("candidate:x", null, null),
            P2pFraming.parseSignal(json("""{"t":"ice","candidate":"candidate:x","sdpMid":null,"sdpMLineIndex":null}""")),
        )
        // 範囲外の index は null
        assertEquals(
            P2pFraming.InSignal.Ice("candidate:x", "1", null),
            P2pFraming.parseSignal(json("""{"t":"ice","candidate":"candidate:x","sdpMid":"1","sdpMLineIndex":999}""")),
        )
    }

    @Test
    fun 空のcandidateは収集終了の合図として解析できる() {
        assertEquals(
            P2pFraming.InSignal.Ice("", null, null),
            P2pFraming.parseSignal(json("""{"t":"ice","candidate":"","sdpMid":null,"sdpMLineIndex":null}""")),
        )
        assertNull(P2pFraming.parseSignal(json("""{"t":"ice"}""")))
        assertNull(P2pFraming.parseSignal(json("""{"t":"ice","candidate":3}""")))
    }

    @Test
    fun closeを解析できる() {
        assertEquals(P2pFraming.InSignal.Close, P2pFraming.parseSignal(json("""{"t":"close"}""")))
    }

    @Test
    fun 不正な形式_未知の種類_Androidが受けない種類は無視() {
        assertNull(P2pFraming.parseSignal(ByteArray(0)))
        assertNull(P2pFraming.parseSignal(json("not json")))
        assertNull(P2pFraming.parseSignal(json("[1,2]")))
        assertNull(P2pFraming.parseSignal(json("""{"t":"unknown"}""")))
        assertNull(P2pFraming.parseSignal(json("""{"v":1}""")))
        // Android は answer 側なので、answer・p2p_hello は受け付けない
        assertNull(P2pFraming.parseSignal(json("""{"t":"answer","sdp":"x"}""")))
        assertNull(P2pFraming.parseSignal(json("""{"t":"p2p_hello","v":1}""")))
        // 大きすぎる
        assertNull(P2pFraming.parseSignal(ByteArray(P2pFraming.SIGNAL_MAX_BYTES + 1) { 'a'.code.toByte() }))
    }

    @Test
    fun 送るシグナリングの形はPC側の解析と合う() {
        val hello = JSONObject(String(P2pFraming.buildSignal(P2pFraming.OutSignal.Hello)))
        assertEquals("p2p_hello", hello.getString("t"))
        assertEquals(1, hello.getInt("v"))

        val answer = JSONObject(String(P2pFraming.buildSignal(P2pFraming.OutSignal.Answer("v=0\r\n"))))
        assertEquals("answer", answer.getString("t"))
        assertEquals("v=0\r\n", answer.getString("sdp"))

        val ice = JSONObject(String(P2pFraming.buildSignal(P2pFraming.OutSignal.Ice("candidate:1", "0", 2))))
        assertEquals("ice", ice.getString("t"))
        assertEquals("candidate:1", ice.getString("candidate"))
        assertEquals("0", ice.getString("sdpMid"))
        assertEquals(2, ice.getInt("sdpMLineIndex"))

        // 収集終了: 空の candidate、mid と index は null
        val end = JSONObject(String(P2pFraming.buildSignal(P2pFraming.OutSignal.Ice("", null, null))))
        assertEquals("", end.getString("candidate"))
        assertTrue(end.isNull("sdpMid"))
        assertTrue(end.isNull("sdpMLineIndex"))

        val close = JSONObject(String(P2pFraming.buildSignal(P2pFraming.OutSignal.Close)))
        assertEquals("close", close.getString("t"))
    }
}
