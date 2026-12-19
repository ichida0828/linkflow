package app.linkflow.android.data

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * P2P の実体（ネイティブの PeerConnection / DataChannel）へ頼む窓口。
 * Android は answer 側なので、PC の offer を受け取ってから作る。
 * ネイティブの実装は [WebRtcP2pHost]。テストでは偽物に差し替える。
 */
interface P2pHost {
    /** PC の offer を反映し、answer を作って [P2pHostEvents.onSignal] で返す */
    fun acceptOffer(sdp: String)

    /** PC から届いた候補を渡す（offer の反映より先に呼ばれても、実装が保留して後から足す） */
    fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int?)

    /** DataChannel の 1 メッセージを送る。送れなければ false */
    fun send(data: ByteArray): Boolean

    /** DataChannel の送信待ちバイト数（不明なら 0） */
    fun bufferedAmount(): Long

    fun close()
}

/** P2P の実体から [P2pLink] へ届くイベント */
interface P2pHostEvents {
    fun onSignal(signal: P2pFraming.OutSignal)

    /** DataChannel `linkflow` が開いた */
    fun onOpen()

    /** つながらなかった・切れた（原因は区別しない） */
    fun onClosed()

    /** 接続が切れかけた（disconnected）。続くようなら閉じる */
    fun onDisconnected()

    /** 切れかけから戻った */
    fun onRecovered()

    fun onMessage(data: ByteArray)
}

/** 時計とタイマー（テストで差し替える） */
interface P2pScheduler {
    fun nowMs(): Long

    /** [delayMs] 後に [task] を実行する。戻り値を呼ぶと取り消す */
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit

    companion object {
        /** 本番用。デーモンスレッド 1 本で動かす */
        fun system(): P2pScheduler = object : P2pScheduler {
            private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "linkflow-p2p-timer").apply { isDaemon = true }
            }

            override fun nowMs(): Long = System.currentTimeMillis()

            override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
                val future = executor.schedule({ runCatching(task) }, delayMs, TimeUnit.MILLISECONDS)
                return { future.cancel(false) }
            }
        }
    }
}

/**
 * 中継 1 本ぶんの P2P の状態遷移（IDLE → CONNECTING → OPEN → IDLE）。docs/protocol.md 13 節。
 * - 中継で相手と話せるようになったら `p2p_hello` を送る → PC が offer を作る。Android は answer / ice を返す
 * - 10 秒以内に開かなければ閉じて、5 分間は再試行しない（中継につなぎ直したら解除）
 * - 開いたあとに切れたら、待ち時間なしですぐ中継へ戻る（P2P の再挑戦は 30 秒後）
 * - disconnected が 5 秒続いたら閉じたものとして扱う
 * - シグナリング（0x20）は常に中継経由。SDP・ICE 候補（IP を含む）は保存・記録しない
 */
class P2pLink(
    private val createHost: (P2pHostEvents) -> P2pHost,
    /** 中継経由でシグナリングを送る。送れなければ false */
    private val sendSignal: (ByteArray) -> Boolean,
    /** P2P で受け取った内部多重化フレームを渡す */
    private val onFrame: (ByteArray) -> Unit,
    /** P2P が開いた・閉じた */
    private val onOpenChanged: (Boolean) -> Unit,
    private val scheduler: P2pScheduler = P2pScheduler.system(),
    private val openTimeoutMs: Long = OPEN_TIMEOUT_MS,
    private val retryBackoffMs: Long = RETRY_BACKOFF_MS,
    private val reopenDelayMs: Long = REOPEN_DELAY_MS,
    private val disconnectGraceMs: Long = DISCONNECT_GRACE_MS,
) {
    enum class Phase { IDLE, CONNECTING, OPEN }

    companion object {
        /** DataChannel が開くまで待つ時間（これを過ぎたらあきらめて中継のまま） */
        const val OPEN_TIMEOUT_MS = 10_000L

        /** つなぐ途中で失敗したあと、次に試すまで空ける時間（中継につなぎ直したときは除く） */
        const val RETRY_BACKOFF_MS = 5 * 60 * 1000L

        /** 開通したあとに切れたとき、次に試すまでの短い待ち（切れ続けて中継を邪魔しないため） */
        const val REOPEN_DELAY_MS = 30_000L

        /** disconnected がこの時間続いたら閉じたものとして扱う */
        const val DISCONNECT_GRACE_MS = 5_000L

        /** offer より先に届いた候補を保留する上限 */
        private const val MAX_PENDING_ICE = 64
    }

    private class PendingIce(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int?)

    private val lock = ReentrantLock()
    private val deferred = ArrayList<() -> Unit>()
    private val sendLock = Any()
    private val reassembler = P2pFraming.Reassembler()
    private val pendingIce = ArrayList<PendingIce>()

    private var phase = Phase.IDLE
    private var host: P2pHost? = null
    private var generation = 0
    private var relayReady = false
    private var disposed = false
    private var backoffUntilMs = 0L
    private var cancelOpenTimer: (() -> Unit)? = null
    private var cancelGraceTimer: (() -> Unit)? = null
    private var cancelRetryTimer: (() -> Unit)? = null

    fun getPhase(): Phase = locked { phase }

    fun isOpen(): Boolean = locked { phase == Phase.OPEN }

    /** 再試行を待っている間か（つなぐ途中で失敗したあとの 5 分） */
    fun isInBackoff(): Boolean = locked { scheduler.nowMs() < backoffUntilMs }

    /** 中継で相手と話せるようになった（初回・相手の再接続）。待ち時間を解除して試す */
    fun onRelayReady() = locked {
        if (disposed) return@locked
        relayReady = true
        cancelRetry()
        backoffUntilMs = 0L
        if (phase != Phase.IDLE) teardown(notifyPeer = false, retryAfterMs = null)
        startAttempt()
    }

    /** 中継が切れた・相手が落ちた。シグナリングが送れないので閉じて待つ */
    fun onRelayDown() = locked {
        relayReady = false
        cancelRetry()
        if (phase != Phase.IDLE) teardown(notifyPeer = false, retryAfterMs = null)
    }

    /** 中継から届いたシグナリング（0x20 のペイロード）を処理する */
    fun handleSignal(payload: ByteArray) {
        val signal = P2pFraming.parseSignal(payload) ?: return
        locked {
            if (disposed) return@locked
            when (signal) {
                is P2pFraming.InSignal.Offer -> handleOffer(signal.sdp)
                is P2pFraming.InSignal.Ice -> handleIce(signal)
                P2pFraming.InSignal.Close -> {
                    if (phase != Phase.IDLE) {
                        // つなぐ途中で相手が閉じたときは失敗とみなして待ち時間を置く
                        failAndRetry(wasOpen = phase == Phase.OPEN, notifyPeer = false)
                    }
                }
            }
        }
    }

    /**
     * 内部多重化フレームを P2P で送る。送れなければ false（呼び出し側は中継で送り直す）。
     * 1 フレームの断片は途切れずに続けて送る（別スレッドの送信と混ざらないよう専用の鍵を使う）。
     */
    fun send(frame: ByteArray): Boolean {
        val h = locked { if (phase == Phase.OPEN) host else null } ?: return false
        val parts = try {
            P2pFraming.split(frame)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val ok = synchronized(sendLock) {
            try {
                parts.all { h.send(it) }
            } catch (_: Exception) {
                false
            }
        }
        if (!ok) {
            // 途中で止まると相手の再構成が壊れるので、この P2P は閉じて中継に戻す
            locked { if (host === h) failAndRetry(wasOpen = true, notifyPeer = true) }
        }
        return ok
    }

    fun bufferedAmount(): Long = locked { host }?.let { runCatching { it.bufferedAmount() }.getOrDefault(0L) } ?: 0L

    /** 中継を閉じる・直結へ移るので、P2P も閉じる（相手へ close を知らせる） */
    fun dispose() = locked {
        if (disposed) return@locked
        cancelRetry()
        if (phase != Phase.IDLE) teardown(notifyPeer = true, retryAfterMs = null)
        disposed = true
    }

    // ---- 内部（すべて lock 内で呼ぶ）----

    private fun startAttempt() {
        if (disposed || !relayReady || phase != Phase.IDLE) return
        phase = Phase.CONNECTING
        generation++
        reassembler.reset()
        pendingIce.clear()
        val gen = generation
        armOpenTimer(gen)
        if (!sendSignal(P2pFraming.buildSignal(P2pFraming.OutSignal.Hello))) {
            // 中継に出せなかった（切れかけ）。待ち時間は置かず、中継が戻ったときに onRelayReady で試す
            teardown(notifyPeer = false, retryAfterMs = null)
        }
    }

    private fun armOpenTimer(gen: Int) {
        cancelOpenTimer?.invoke()
        cancelOpenTimer = scheduler.schedule(openTimeoutMs) {
            locked {
                if (gen == generation && phase == Phase.CONNECTING) {
                    failAndRetry(wasOpen = false, notifyPeer = true)
                }
            }
        }
    }

    private fun handleOffer(sdp: String) {
        // hello を送っていない（待ち時間中・失敗後）のに届いた offer は受けない
        if (phase == Phase.IDLE || !relayReady) return
        val wasOpen = phase == Phase.OPEN
        // 相手がやり直した（再 offer）。いまの実体は捨てて新しく作る
        val old = host
        host = null
        cancelGrace()
        generation++
        reassembler.reset()
        if (old != null) deferred.add { runCatching { old.close() } }
        if (wasOpen) {
            phase = Phase.CONNECTING
            deferred.add { onOpenChanged(false) }
        }
        val gen = generation
        armOpenTimer(gen)
        val created = try {
            createHost(HostEvents(gen))
        } catch (_: Exception) {
            failAndRetry(wasOpen = false, notifyPeer = true)
            return
        }
        host = created
        val queued = ArrayList(pendingIce)
        pendingIce.clear()
        // 実体の呼び出しは WebRTC のスレッドの返事を待つことがある。鍵を握ったまま呼ぶと、
        // 通知で同じ鍵を待つ WebRTC 側と待ち合って両方止まるので、鍵を放してから呼ぶ
        deferred.add {
            try {
                created.acceptOffer(sdp)
                queued.forEach { created.addIceCandidate(it.candidate, it.sdpMid, it.sdpMLineIndex) }
            } catch (_: Exception) {
                locked { if (host === created) failAndRetry(wasOpen = false, notifyPeer = true) }
            }
        }
    }

    private fun handleIce(signal: P2pFraming.InSignal.Ice) {
        // 空の candidate は収集終了の合図。addIceCandidate しない
        if (signal.candidate.isEmpty()) return
        val h = host
        when {
            phase == Phase.IDLE -> Unit
            h == null -> {
                // offer より先に届いた候補は、offer を反映してから足す
                if (pendingIce.size < MAX_PENDING_ICE) {
                    pendingIce.add(PendingIce(signal.candidate, signal.sdpMid, signal.sdpMLineIndex))
                }
            }
            else -> deferred.add {
                runCatching { h.addIceCandidate(signal.candidate, signal.sdpMid, signal.sdpMLineIndex) }
            }
        }
    }

    private fun cancelRetry() {
        cancelRetryTimer?.invoke()
        cancelRetryTimer = null
    }

    private fun cancelGrace() {
        cancelGraceTimer?.invoke()
        cancelGraceTimer = null
    }

    /**
     * 失敗・切断で IDLE へ戻す。つなぐ途中の失敗は 5 分、開通後の切断は 30 秒あとに再挑戦する。
     * （どちらも中継が使える間だけ。中継につなぎ直したときは onRelayReady がすぐ試す）
     */
    private fun failAndRetry(wasOpen: Boolean, notifyPeer: Boolean) {
        val delay = if (wasOpen) reopenDelayMs else retryBackoffMs
        if (!wasOpen) backoffUntilMs = scheduler.nowMs() + retryBackoffMs
        teardown(notifyPeer = notifyPeer, retryAfterMs = delay)
    }

    private fun teardown(notifyPeer: Boolean, retryAfterMs: Long?) {
        val wasOpen = phase == Phase.OPEN
        val wasActive = phase != Phase.IDLE
        val h = host
        cancelOpenTimer?.invoke()
        cancelOpenTimer = null
        cancelGrace()
        host = null
        phase = Phase.IDLE
        generation++
        reassembler.reset()
        pendingIce.clear()
        if (h != null) deferred.add { runCatching { h.close() } }
        if (notifyPeer && wasActive) {
            sendSignal(P2pFraming.buildSignal(P2pFraming.OutSignal.Close))
        }
        if (wasOpen) deferred.add { onOpenChanged(false) }
        cancelRetry()
        if (retryAfterMs != null && relayReady && !disposed) {
            cancelRetryTimer = scheduler.schedule(retryAfterMs) {
                locked {
                    cancelRetryTimer = null
                    if (relayReady && !disposed && phase == Phase.IDLE) startAttempt()
                }
            }
        }
    }

    private inner class HostEvents(private val gen: Int) : P2pHostEvents {
        override fun onSignal(signal: P2pFraming.OutSignal) {
            locked {
                if (gen != generation || phase == Phase.IDLE) return@locked
                sendSignal(P2pFraming.buildSignal(signal))
            }
        }

        override fun onOpen() {
            locked {
                if (gen != generation || phase != Phase.CONNECTING) return@locked
                cancelOpenTimer?.invoke()
                cancelOpenTimer = null
                phase = Phase.OPEN
                deferred.add { onOpenChanged(true) }
            }
        }

        override fun onClosed() {
            locked {
                if (gen != generation || phase == Phase.IDLE) return@locked
                // 開いたあとに切れたなら待ち時間なしですぐ中継へ。つなぐ途中の失敗は待ち時間を置く
                failAndRetry(wasOpen = phase == Phase.OPEN, notifyPeer = true)
            }
        }

        override fun onDisconnected() {
            locked {
                if (gen != generation || phase == Phase.IDLE || cancelGraceTimer != null) return@locked
                cancelGraceTimer = scheduler.schedule(disconnectGraceMs) {
                    locked {
                        cancelGraceTimer = null
                        if (gen == generation && phase != Phase.IDLE) {
                            failAndRetry(wasOpen = phase == Phase.OPEN, notifyPeer = true)
                        }
                    }
                }
            }
        }

        override fun onRecovered() {
            locked {
                if (gen == generation) cancelGrace()
            }
        }

        override fun onMessage(data: ByteArray) {
            locked {
                if (gen != generation || phase != Phase.OPEN) return@locked
                val frame = reassembler.push(data) ?: return@locked
                deferred.add { onFrame(frame) }
            }
        }
    }

    /**
     * 状態を守る鍵。外へ出る呼び出し（フレームの引き渡し・開閉の通知・実体の操作）は、
     * 鍵を放してからまとめて行う（別の鍵と入れ違いにならないように）。
     */
    private fun <T> locked(block: () -> T): T {
        lock.lock()
        var toRun: List<() -> Unit> = emptyList()
        val result: T
        try {
            result = block()
        } finally {
            if (lock.holdCount == 1 && deferred.isNotEmpty()) {
                toRun = ArrayList(deferred)
                deferred.clear()
            }
            lock.unlock()
        }
        toRun.forEach { it() }
        return result
    }
}
