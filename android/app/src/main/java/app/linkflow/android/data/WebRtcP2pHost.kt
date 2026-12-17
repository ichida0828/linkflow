package app.linkflow.android.data

import android.content.Context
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
    private val events: P2pHostEvents,
) : P2pHost {

    private val appContext = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val lock = Any()

    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var remoteSet = false
    private val pendingIce = ArrayList<IceCandidate>()

    override fun acceptOffer(sdp: String) {
        if (closed.get()) return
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
        if (closed.get() || candidate.isEmpty()) return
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
        return runCatching { ch.send(DataChannel.Buffer(ByteBuffer.wrap(data), true)) }.getOrDefault(false)
    }

    override fun bufferedAmount(): Long {
        val ch = synchronized(lock) { channel } ?: return 0L
        return runCatching { ch.bufferedAmount() }.getOrDefault(0L)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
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
        events.onClosed()
    }

    private val peerObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            if (closed.get()) return
            events.onSignal(P2pFraming.OutSignal.Ice(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex))
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (closed.get() || state != PeerConnection.IceGatheringState.COMPLETE) return
            // 空の candidate は「候補の収集が終わった」合図
            events.onSignal(P2pFraming.OutSignal.Ice("", null, null))
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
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
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    companion object {
        private val factoryLock = Any()

        @Volatile
        private var factory: PeerConnectionFactory? = null

        /** close / dispose はネイティブの別スレッドの待ちになることがあるので、コールバックの中では行わず別スレッドへ逃がす */
        private val closeExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "linkflow-p2p-close").apply { isDaemon = true }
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
