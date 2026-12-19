package app.linkflow.android.data

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class P2pLinkTest {

    /** 時計とタイマーを手で進める */
    private class FakeScheduler : P2pScheduler {
        private class Entry(val at: Long, val task: () -> Unit, var cancelled: Boolean = false)

        var now = 0L
        private val entries = ArrayList<Entry>()

        override fun nowMs(): Long = now

        override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
            val e = Entry(now + delayMs, task)
            entries.add(e)
            return { e.cancelled = true }
        }

        fun advance(ms: Long) {
            val target = now + ms
            while (true) {
                val next = entries.filter { !it.cancelled && it.at <= target }.minByOrNull { it.at } ?: break
                entries.remove(next)
                now = maxOf(now, next.at)
                next.task()
            }
            now = target
        }

        fun pendingCount(): Int = entries.count { !it.cancelled }
    }

    private class FakeHost(val events: P2pHostEvents) : P2pHost {
        var offer: String? = null
        val ice = ArrayList<Triple<String, String?, Int?>>()
        val sent = ArrayList<ByteArray>()
        var closed = false
        var sendOk = true
        var buffered = 0L

        /** true なら、呼び出しの中で別スレッドからの通知が終わるのを待つ（実物の WebRTC と同じ動き） */
        var waitForCallback = false
        var callbackBlocked = false

        private fun callbackFromOtherThread() {
            if (!waitForCallback) return
            val t = Thread { events.onSignal(P2pFraming.OutSignal.Answer("v=0 answer")) }
            t.isDaemon = true
            t.start()
            t.join(2_000)
            if (t.isAlive) callbackBlocked = true
        }

        override fun acceptOffer(sdp: String) {
            offer = sdp
            callbackFromOtherThread()
        }

        override fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int?) {
            ice.add(Triple(candidate, sdpMid, sdpMLineIndex))
            callbackFromOtherThread()
        }

        override fun send(data: ByteArray): Boolean {
            if (!sendOk) return false
            sent.add(data)
            return true
        }

        override fun bufferedAmount(): Long = buffered

        override fun close() {
            closed = true
        }
    }

    private val scheduler = FakeScheduler()
    private val hosts = ArrayList<FakeHost>()
    private val signals = ArrayList<JSONObject>()
    private val frames = ArrayList<ByteArray>()
    private val openChanges = ArrayList<Boolean>()
    private var relaySendOk = true
    private var createFails = false
    private var hostWaitsForCallback = false
    private lateinit var link: P2pLink

    @Before
    fun setUp() {
        link = P2pLink(
            createHost = { events ->
                if (createFails) throw IllegalStateException("作れない")
                FakeHost(events).also {
                    it.waitForCallback = hostWaitsForCallback
                    hosts.add(it)
                }
            },
            sendSignal = { payload ->
                if (relaySendOk) signals.add(JSONObject(String(payload, Charsets.UTF_8)))
                relaySendOk
            },
            onFrame = { frames.add(it) },
            onOpenChanged = { openChanges.add(it) },
            scheduler = scheduler,
        )
    }

    private fun sent(type: String) = signals.filter { it.getString("t") == type }

    private fun offerBytes(sdp: String = "v=0 offer") =
        JSONObject().put("t", "offer").put("sdp", sdp).toString().toByteArray()

    private fun iceBytes(candidate: String = "candidate:1 1 udp 1 1.2.3.4 5 typ host") =
        JSONObject().put("t", "ice").put("candidate", candidate).put("sdpMid", "0").put("sdpMLineIndex", 0)
            .toString().toByteArray()

    private fun closeBytes() = """{"t":"close"}""".toByteArray()

    /** 中継 OK → offer 受信 → DataChannel が開く、まで進める */
    private fun openLink(): FakeHost {
        link.onRelayReady()
        link.handleSignal(offerBytes())
        val host = hosts.last()
        host.events.onOpen()
        return host
    }

    @Test
    fun 中継で話せるようになったらp2p_helloを送りCONNECTINGになる() {
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        link.onRelayReady()
        assertEquals(P2pLink.Phase.CONNECTING, link.getPhase())
        assertEquals(1, sent("p2p_hello").size)
        assertEquals(1, sent("p2p_hello")[0].getInt("v"))
        // offer が来るまでは実体を作らない
        assertTrue(hosts.isEmpty())
    }

    @Test
    fun offerを受けたら実体を作りofferを渡す_answerとiceは中継へ出す() {
        link.onRelayReady()
        link.handleSignal(offerBytes("v=0 A"))
        assertEquals(1, hosts.size)
        assertEquals("v=0 A", hosts[0].offer)

        hosts[0].events.onSignal(P2pFraming.OutSignal.Answer("v=0 answer"))
        hosts[0].events.onSignal(P2pFraming.OutSignal.Ice("candidate:9", "0", 0))
        hosts[0].events.onSignal(P2pFraming.OutSignal.Ice("", null, null))
        assertEquals("v=0 answer", sent("answer")[0].getString("sdp"))
        assertEquals("candidate:9", sent("ice")[0].getString("candidate"))
        assertEquals("", sent("ice")[1].getString("candidate"))
    }

    @Test
    fun 実体を呼んでいる間に別スレッドから通知が来ても待ち合いにならない() {
        // 鍵を握ったまま addIceCandidate を呼ぶと、通知側のスレッドが同じ鍵を待って両方止まっていた
        hostWaitsForCallback = true
        link.onRelayReady()
        link.handleSignal(iceBytes("candidate:early"))
        link.handleSignal(offerBytes())
        link.handleSignal(iceBytes("candidate:late"))
        assertFalse(hosts[0].callbackBlocked)
        assertEquals(listOf("candidate:early", "candidate:late"), hosts[0].ice.map { it.first })
        assertEquals(3, sent("answer").size)
    }

    @Test
    fun offerの後に届いたiceは実体へ渡し_空の候補は渡さない() {
        link.onRelayReady()
        link.handleSignal(offerBytes())
        link.handleSignal(iceBytes("candidate:a"))
        link.handleSignal(iceBytes(""))
        assertEquals(listOf("candidate:a"), hosts[0].ice.map { it.first })
        assertEquals("0", hosts[0].ice[0].second)
        assertEquals(0, hosts[0].ice[0].third)
    }

    @Test
    fun offerより先に届いたiceは保留し_offerの反映後に渡す() {
        link.onRelayReady()
        link.handleSignal(iceBytes("candidate:early1"))
        link.handleSignal(iceBytes("candidate:early2"))
        assertTrue(hosts.isEmpty())
        link.handleSignal(offerBytes())
        assertEquals(listOf("candidate:early1", "candidate:early2"), hosts[0].ice.map { it.first })
    }

    @Test
    fun 開通するとonOpenChangedがtrueになり_フレームを受け取れる() {
        val host = openLink()
        assertEquals(P2pLink.Phase.OPEN, link.getPhase())
        assertTrue(link.isOpen())
        assertEquals(listOf(true), openChanges)

        val payload = ByteArray(10) { it.toByte() }
        host.events.onMessage(byteArrayOf(P2pFraming.SEG_WHOLE) + payload)
        assertEquals(1, frames.size)
        assertArrayEquals(payload, frames[0])
    }

    @Test
    fun 分割されたフレームを再構成して渡す() {
        val host = openLink()
        val frame = ByteArray(P2pFraming.MAX_SEGMENT_BYTES * 2 + 3) { (it % 251).toByte() }
        P2pFraming.split(frame).forEach { host.events.onMessage(it) }
        assertEquals(1, frames.size)
        assertArrayEquals(frame, frames[0])
    }

    @Test
    fun 開く前に届いたメッセージは捨てる() {
        link.onRelayReady()
        link.handleSignal(offerBytes())
        hosts[0].events.onMessage(byteArrayOf(P2pFraming.SEG_WHOLE, 1))
        assertTrue(frames.isEmpty())
    }

    @Test
    fun 送信は分割して実体へ渡す_開いていなければfalse() {
        assertFalse(link.send(byteArrayOf(1, 2, 3)))
        link.onRelayReady()
        assertFalse(link.send(byteArrayOf(1, 2, 3)))

        link.handleSignal(offerBytes())
        val host = hosts[0]
        host.events.onOpen()
        val frame = ByteArray(P2pFraming.MAX_SEGMENT_BYTES + 5) { 1 }
        assertTrue(link.send(frame))
        assertEquals(2, host.sent.size)
        assertEquals(P2pFraming.SEG_FIRST, host.sent[0][0])
        assertEquals(P2pFraming.SEG_LAST, host.sent[1][0])
    }

    @Test
    fun 上限を超えるフレームはfalseを返して中継に任せる_P2Pは閉じない() {
        val host = openLink()
        assertFalse(link.send(ByteArray(P2pFraming.MAX_FRAME_BYTES + 1)))
        assertTrue(link.isOpen())
        assertFalse(host.closed)
    }

    @Test
    fun 送信に失敗したらP2Pを閉じてfalse_相手へcloseを知らせる() {
        val host = openLink()
        host.sendOk = false
        assertFalse(link.send(byteArrayOf(1)))
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertTrue(host.closed)
        assertEquals(listOf(true, false), openChanges)
        assertEquals(1, sent("close").size)
        // 開通後の失敗なので待ち時間はない
        assertFalse(link.isInBackoff())
    }

    @Test
    fun 送信待ちバイト数は実体の値() {
        val host = openLink()
        host.buffered = 12345L
        assertEquals(12345L, link.bufferedAmount())
    }

    @Test
    fun 十秒以内に開かなければ閉じて5分は試さない() {
        link.onRelayReady()
        link.handleSignal(offerBytes())
        scheduler.advance(9_999)
        assertEquals(P2pLink.Phase.CONNECTING, link.getPhase())
        scheduler.advance(1)
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertTrue(hosts[0].closed)
        assertEquals(1, sent("close").size)
        assertTrue(link.isInBackoff())
        assertTrue(openChanges.isEmpty())
        // 待ち時間の間は hello を送らない
        scheduler.advance(P2pLink.RETRY_BACKOFF_MS - 1_000)
        assertEquals(1, sent("p2p_hello").size)
        assertTrue(link.isInBackoff())
    }

    @Test
    fun offerが来ないまま10秒たっても失敗扱い_実体はなくcloseだけ送る() {
        link.onRelayReady()
        scheduler.advance(10_000)
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertTrue(hosts.isEmpty())
        assertEquals(1, sent("close").size)
        assertTrue(link.isInBackoff())
    }

    @Test
    fun 失敗の5分後に自動で再挑戦する() {
        link.onRelayReady()
        scheduler.advance(10_000)
        assertEquals(1, sent("p2p_hello").size)
        scheduler.advance(P2pLink.RETRY_BACKOFF_MS)
        assertEquals(2, sent("p2p_hello").size)
        assertEquals(P2pLink.Phase.CONNECTING, link.getPhase())
        assertFalse(link.isInBackoff())
    }

    @Test
    fun 中継につなぎ直したら待ち時間を解除してすぐ試す() {
        link.onRelayReady()
        scheduler.advance(10_000)
        assertTrue(link.isInBackoff())
        link.onRelayDown()
        link.onRelayReady()
        assertFalse(link.isInBackoff())
        assertEquals(2, sent("p2p_hello").size)
        assertEquals(P2pLink.Phase.CONNECTING, link.getPhase())
    }

    @Test
    fun つなぐ途中で相手がcloseしたら待ち時間を置く_こちらからcloseは返さない() {
        link.onRelayReady()
        link.handleSignal(offerBytes())
        link.handleSignal(closeBytes())
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertTrue(hosts[0].closed)
        assertTrue(link.isInBackoff())
        assertTrue(sent("close").isEmpty())
    }

    @Test
    fun つなぐ途中で実体が閉じたら待ち時間を置く() {
        link.onRelayReady()
        link.handleSignal(offerBytes())
        hosts[0].events.onClosed()
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertTrue(link.isInBackoff())
        assertEquals(1, sent("close").size)
    }

    @Test
    fun 開通後に相手がcloseしたら待ち時間なしで中継へ戻り_30秒後に再挑戦() {
        val host = openLink()
        link.handleSignal(closeBytes())
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertTrue(host.closed)
        assertEquals(listOf(true, false), openChanges)
        assertFalse(link.isInBackoff())
        assertTrue(sent("close").isEmpty())
        scheduler.advance(P2pLink.REOPEN_DELAY_MS - 1)
        assertEquals(1, sent("p2p_hello").size)
        scheduler.advance(1)
        assertEquals(2, sent("p2p_hello").size)
    }

    @Test
    fun 開通後に実体が閉じたら待ち時間なしで中継へ戻る() {
        val host = openLink()
        host.events.onClosed()
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertEquals(listOf(true, false), openChanges)
        assertFalse(link.isInBackoff())
        assertEquals(1, sent("close").size)
    }

    @Test
    fun disconnectedが5秒続いたら閉じる() {
        val host = openLink()
        host.events.onDisconnected()
        scheduler.advance(4_999)
        assertTrue(link.isOpen())
        scheduler.advance(1)
        assertFalse(link.isOpen())
        assertTrue(host.closed)
        assertEquals(listOf(true, false), openChanges)
    }

    @Test
    fun disconnectedから5秒以内に戻れば閉じない() {
        val host = openLink()
        host.events.onDisconnected()
        scheduler.advance(3_000)
        host.events.onRecovered()
        scheduler.advance(10_000)
        assertTrue(link.isOpen())
        assertEquals(listOf(true), openChanges)
    }

    @Test
    fun 同じ実体からのdisconnectedを繰り返してもタイマーは1つ() {
        val host = openLink()
        host.events.onDisconnected()
        scheduler.advance(2_000)
        host.events.onDisconnected()
        scheduler.advance(3_000)
        // 最初の通知から 5 秒で閉じる（延びない）
        assertFalse(link.isOpen())
    }

    @Test
    fun 中継が切れたら閉じる_シグナリングは送れないのでcloseは出さない() {
        val host = openLink()
        link.onRelayDown()
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertTrue(host.closed)
        assertEquals(listOf(true, false), openChanges)
        assertTrue(sent("close").isEmpty())
        // 中継が戻るまで再挑戦しない
        scheduler.advance(P2pLink.RETRY_BACKOFF_MS * 2)
        assertEquals(1, sent("p2p_hello").size)
    }

    @Test
    fun 破棄すると相手へcloseを知らせて閉じる() {
        val host = openLink()
        link.dispose()
        assertTrue(host.closed)
        assertEquals(1, sent("close").size)
        assertEquals(listOf(true, false), openChanges)
        // 破棄後は何も始めない
        link.onRelayReady()
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertEquals(1, sent("p2p_hello").size)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun 開通後にofferがもう一度来たら作り直す() {
        val first = openLink()
        link.handleSignal(offerBytes("v=0 second"))
        assertTrue(first.closed)
        assertEquals(2, hosts.size)
        assertEquals("v=0 second", hosts[1].offer)
        assertEquals(P2pLink.Phase.CONNECTING, link.getPhase())
        assertEquals(listOf(true, false), openChanges)
        // 古い実体のイベントは無視される
        first.events.onMessage(byteArrayOf(P2pFraming.SEG_WHOLE, 1))
        first.events.onClosed()
        assertEquals(P2pLink.Phase.CONNECTING, link.getPhase())
        assertTrue(frames.isEmpty())
        hosts[1].events.onOpen()
        assertTrue(link.isOpen())
    }

    @Test
    fun hello前や待ち時間中に届いたofferは受けない() {
        link.handleSignal(offerBytes())
        assertTrue(hosts.isEmpty())
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())

        link.onRelayReady()
        scheduler.advance(10_000)
        link.handleSignal(offerBytes())
        assertTrue(hosts.isEmpty())
    }

    @Test
    fun 実体を作れなかったら失敗扱いで待ち時間を置く() {
        createFails = true
        link.onRelayReady()
        link.handleSignal(offerBytes())
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertTrue(link.isInBackoff())
        assertEquals(1, sent("close").size)
    }

    @Test
    fun 中継にhelloを出せなかったら待ち時間なしでIDLEへ戻る() {
        relaySendOk = false
        link.onRelayReady()
        assertEquals(P2pLink.Phase.IDLE, link.getPhase())
        assertFalse(link.isInBackoff())
    }

    @Test
    fun 古い実体のシグナルは中継へ出さない() {
        link.onRelayReady()
        link.handleSignal(offerBytes())
        val old = hosts[0]
        link.handleSignal(closeBytes())
        old.events.onSignal(P2pFraming.OutSignal.Answer("late"))
        assertTrue(sent("answer").isEmpty())
    }

    @Test
    fun 形式の合わないシグナリングは無視する() {
        link.onRelayReady()
        link.handleSignal("garbage".toByteArray())
        link.handleSignal(ByteArray(0))
        assertEquals(P2pLink.Phase.CONNECTING, link.getPhase())
        assertNull(hosts.firstOrNull())
    }
}
