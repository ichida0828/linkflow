package app.linkflow.android.data

import android.content.Context
import android.os.Looper
import android.util.Log
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [P2pHost] のネイティブ実装（libwebrtc の PeerConnection / DataChannel）。
 * Android は answer 側。PC が作った DataChannel `linkflow`（ordered・reliable・バイナリ）を onDataChannel で受ける。
 * SDP・ICE 候補（IP を含む）はログに出さず、保存もしない。
 * ネイティブ層なので JVM のユニットテストでは初期化しない（状態遷移は [P2pLink] 側のテストで確かめる）。
 */
class WebRtcP2pHost(
    context: Context,
    listener: P2pHostEvents,
) : P2pHost {

    private val events: P2pHostEvents = AsyncEvents(listener)

    private val appContext = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val lock = Any()

    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var remoteSet = false
    private val pendingIce = ArrayList<IceCandidate>()

    override fun acceptOffer(sdp: String) {
        if (closed.get()) return
        Log.i(TAG, "offer を受信")
        val factory = obtainFactory(appContext)
        val config = PeerConnection.RTCConfiguration(
            P2pFraming.ICE_SERVER_URLS.map { PeerConnection.IceServer.builder(it).createIceServer() },
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val pc = factory.createPeerConnection(config, peerObserver)
        if (pc == null) {
            events.onClosed()
            return
        }
        synchronized(lock) {
            if (closed.get()) {
                closeAsync(pc, null)
                return
            }
            peer = pc
        }
        pc.setRemoteDescription(
            object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    flushPendingIce(pc)
                    createAnswer(pc)
                }

                override fun onSetFailure(error: String?) = failed()
            },
            SessionDescription(SessionDescription.Type.OFFER, sdp),
        )
    }

    private fun createAnswer(pc: PeerConnection) {
        pc.createAnswer(
            object : SimpleSdpObserver() {
                override fun onCreateSuccess(desc: SessionDescription) {
                    pc.setLocalDescription(
                        object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                if (closed.get()) return
                                events.onSignal(P2pFraming.OutSignal.Answer(desc.description))
                            }

                            override fun onSetFailure(error: String?) = failed()
                        },
                        desc,
                    )
                }

                override fun onCreateFailure(error: String?) = failed()
            },
            MediaConstraints(),
        )
    }

    override fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int?) {
        if (closed.get()) return
        if (candidate.isEmpty()) {
            Log.i(TAG, "PC の候補: 収集おわり")
            return
        }
        Log.i(TAG, "PC の候補: ${describeCandidate(candidate)}")
        val ice = IceCandidate(sdpMid ?: "", sdpMLineIndex ?: 0, candidate)
        val pc = synchronized(lock) {
            if (!remoteSet) {
                // offer の反映が終わるまでは保留し、終わってからまとめて足す
                if (pendingIce.size < 64) pendingIce.add(ice)
                return
            }
            peer
        }
        runCatching { pc?.addIceCandidate(ice) }
    }

    private fun flushPendingIce(pc: PeerConnection) {
        val queued = synchronized(lock) {
            remoteSet = true
            ArrayList(pendingIce).also { pendingIce.clear() }
        }
        queued.forEach { runCatching { pc.addIceCandidate(it) } }
    }

    override fun send(data: ByteArray): Boolean {
        val ch = synchronized(lock) { channel } ?: return false
        if (ch.state() != DataChannel.State.OPEN) return false
        if (!waitForSendRoom(ch)) return false
        return runCatching { ch.send(DataChannel.Buffer(ByteBuffer.wrap(data), true)) }.getOrDefault(false)
    }

    /**
     * 送信待ちが多いときは減るまで待つ。libwebrtc は送信待ちが約 16 MiB を超えると send が失敗し、
     * DataChannel が閉じてしまう（大きなファイルを一気に流し込むと P2P が切れていた）。
     * 主スレッドは止められないので待たない（主スレッドから送るのは小さな制御フレームだけ）。
     * 待ちきれなければ false（呼び出し側が P2P を閉じて中継に戻す）。
     */
    private fun waitForSendRoom(ch: DataChannel): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return true
        val deadline = System.nanoTime() + SEND_WAIT_TIMEOUT_NANOS
        while (true) {
            val buffered = runCatching { ch.bufferedAmount() }.getOrDefault(0L)
            if (buffered < SEND_HIGH_WATER_BYTES) return true
            if (closed.get() || ch.state() != DataChannel.State.OPEN) return false
            if (System.nanoTime() > deadline) return false
            try {
                Thread.sleep(SEND_WAIT_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    override fun bufferedAmount(): Long {
        val ch = synchronized(lock) { channel } ?: return 0L
        return runCatching { ch.bufferedAmount() }.getOrDefault(0L)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        Log.i(TAG, "閉じる")
        val pc: PeerConnection?
        val ch: DataChannel?
        synchronized(lock) {
            pc = peer
            ch = channel
            peer = null
            channel = null
            pendingIce.clear()
        }
        closeAsync(pc, ch)
    }

    /** 失敗を 1 回だけ伝える（閉じたあとの通知は捨てる） */
    private fun failed() {
        if (closed.get()) return
        Log.w(TAG, "SDP の処理に失敗")
        events.onClosed()
    }

    private val peerObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            if (closed.get()) return
            Log.i(TAG, "スマホの候補: ${describeCandidate(candidate.sdp)}")
            events.onSignal(P2pFraming.OutSignal.Ice(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex))
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            Log.i(TAG, "候補の収集: $state")
            if (closed.get() || state != PeerConnection.IceGatheringState.COMPLETE) return
            // 空の candidate は「候補の収集が終わった」合図
            events.onSignal(P2pFraming.OutSignal.Ice("", null, null))
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            Log.i(TAG, "接続の状態: $state")
            if (closed.get()) return
            when (state) {
                PeerConnection.PeerConnectionState.DISCONNECTED -> events.onDisconnected()
                PeerConnection.PeerConnectionState.CONNECTED -> events.onRecovered()
                PeerConnection.PeerConnectionState.FAILED,
                PeerConnection.PeerConnectionState.CLOSED,
                -> events.onClosed()
                else -> Unit
            }
        }

        override fun onDataChannel(dc: DataChannel) {
            if (closed.get()) return
            if (dc.label() != P2pFraming.CHANNEL_LABEL) {
                // 想定外のチャネルは使わない
                runCatching { dc.close() }
                return
            }
            synchronized(lock) { channel = dc }
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit

                override fun onStateChange() {
                    if (closed.get()) return
                    Log.i(TAG, "DataChannel: ${dc.state()}")
                    when (dc.state()) {
                        DataChannel.State.OPEN -> events.onOpen()
                        DataChannel.State.CLOSING, DataChannel.State.CLOSED -> events.onClosed()
                        else -> Unit
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (closed.get() || !buffer.binary) return
                    val data = ByteArray(buffer.data.remaining())
                    buffer.data.get(data)
                    events.onMessage(data)
                }
            })
            // 登録の前にすでに開いていた場合の取りこぼし防止
            if (dc.state() == DataChannel.State.OPEN) events.onOpen()
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i(TAG, "ICE の状態: $state")
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    /**
     * 通知を専用スレッド 1 本に順番どおり渡す。WebRTC のスレッドがアプリ側の鍵を待つと、
     * WebRTC の返事を待つほかのスレッドまで止まってしまうため、コールバックの中では待たない。
     */
    private class AsyncEvents(private val target: P2pHostEvents) : P2pHostEvents {
        private fun post(task: () -> Unit) = eventExecutor.execute { runCatching(task) }

        override fun onSignal(signal: P2pFraming.OutSignal) = post { target.onSignal(signal) }
        override fun onOpen() = post { target.onOpen() }
        override fun onClosed() = post { target.onClosed() }
        override fun onDisconnected() = post { target.onDisconnected() }
        override fun onRecovered() = post { target.onRecovered() }
        override fun onMessage(data: ByteArray) = post { target.onMessage(data) }
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    companion object {
        private const val TAG = "LinkFlowP2p"
        /** 送信待ちがこれを超えたら、減るまで待つ */
        private const val SEND_HIGH_WATER_BYTES = 4L * 1024 * 1024
        private const val SEND_WAIT_POLL_MS = 5L
        /** 送信待ちが減らないまま、これだけ待ったらあきらめる */
        private const val SEND_WAIT_TIMEOUT_NANOS = 20_000_000_000L
        private val factoryLock = Any()

        /**
         * ICE 候補を、IP アドレスを伏せて「種類・IP の種別・プロトコル」だけにする（ログ用）。
         * 例: "srflx IPv4 udp"。形式は RFC 8839 の candidate-attribute
         */
        internal fun describeCandidate(candidate: String): String {
            val parts = candidate.removePrefix("candidate:").trim().split(' ')
            if (parts.size < 8) return "不明な形式"
            val protocol = parts[2].lowercase()
            val address = parts[4]
            val type = parts.getOrNull(parts.indexOf("typ") + 1)?.takeIf { parts.contains("typ") } ?: "?"
            val family = when {
                address.endsWith(".local") -> "mDNS"
                address.contains(':') -> "IPv6"
                else -> "IPv4"
            }
            return "$type $family $protocol"
        }

        @Volatile
        private var factory: PeerConnectionFactory? = null

        /** close / dispose はネイティブの別スレッドの待ちになることがあるので、コールバックの中では行わず別スレッドへ逃がす */
        private val closeExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "linkflow-p2p-close").apply { isDaemon = true }
        }

        /** WebRTC からの通知をアプリ側へ渡すスレッド（[AsyncEvents]） */
        private val eventExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "linkflow-p2p-events").apply { isDaemon = true }
        }

        /** アプリで 1 つだけ作る（初期化でネイティブライブラリを読み込む） */
        private fun obtainFactory(context: Context): PeerConnectionFactory {
            factory?.let { return it }
            synchronized(factoryLock) {
                factory?.let { return it }
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
                )
                return PeerConnectionFactory.builder().createPeerConnectionFactory().also { factory = it }
            }
        }

        private fun closeAsync(pc: PeerConnection?, dc: DataChannel?) {
            if (pc == null) {
                closeNow(null, dc)
                return
            }
            // 閉じる前に、候補の組ごとの確認のやり取りの数をログに残す（IP は出さない）。
            // どちら向きの通信が届いていないかを切り分けるため
            val done = AtomicBoolean(false)
            val finish = { if (done.compareAndSet(false, true)) closeNow(pc, dc) }
            runCatching {
                pc.getStats { report ->
                    runCatching { logPairStats(report) }
                    finish()
                }
            }.onFailure { finish() }
            // getStats が返ってこないときも 1 秒で閉じる
            closeExecutor.execute {
                Thread.sleep(1000)
                finish()
            }
        }

        private fun logPairStats(report: org.webrtc.RTCStatsReport) {
            val stats = report.statsMap.values
            fun typeOf(id: Any?): String {
                val c = stats.firstOrNull { it.id == id } ?: return "?"
                val addr = c.members["address"]?.toString().orEmpty()
                val fam = when {
                    addr.endsWith(".local") -> "mDNS"
                    addr.contains(':') -> "IPv6"
                    else -> "IPv4"
                }
                return "${c.members["candidateType"]} $fam ${c.members["protocol"]}"
            }
            val pairs = stats.filter { it.type == "candidate-pair" }
            if (pairs.isEmpty()) Log.i(TAG, "候補の組: なし")
            pairs.forEach { p ->
                val m = p.members
                Log.i(
                    TAG,
                    "候補の組: スマホ[${typeOf(m["localCandidateId"])}] ⇄ PC[${typeOf(m["remoteCandidateId"])}] " +
                        "状態=${m["state"]} 確認の送信=${m["requestsSent"]} 確認の受信=${m["requestsReceived"]} " +
                        "応答の受信=${m["responsesReceived"]} 応答の送信=${m["responsesSent"]}",
                )
            }
        }

        private fun closeNow(pc: PeerConnection?, dc: DataChannel?) {
            closeExecutor.execute {
                runCatching {
                    dc?.unregisterObserver()
                    dc?.close()
                }
                runCatching { pc?.close() }
                runCatching { dc?.dispose() }
                runCatching { pc?.dispose() }
            }
        }
    }
}
