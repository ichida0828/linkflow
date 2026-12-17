package app.linkflow.android.data

import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * WebRTC P2P（docs/protocol.md 13 節）の純粋な部品。PC 側の `pc/electron/p2pFraming.ts` と値・意味をそろえる。
 * - DataChannel 上の分割（`[1B 区切り][本体 最大 60 KiB]`）と再構成
 * - シグナリング（内部多重化フレーム 0x20 の JSON）の解析と組み立て
 * ネイティブの WebRTC・ネットワークには依存しない（JVM のユニットテストで確かめられるよう分けている）。
 */
object P2pFraming {
    /** 区切りバイト: 単独 */
    const val SEG_WHOLE: Byte = 0x00

    /** 区切りバイト: 最初 */
    const val SEG_FIRST: Byte = 0x01

    /** 区切りバイト: 途中 */
    const val SEG_MIDDLE: Byte = 0x02

    /** 区切りバイト: 最後 */
    const val SEG_LAST: Byte = 0x03

    /** 1 メッセージの本体の最大サイズ（60 KiB。区切りの 1 バイトは含まない） */
    const val MAX_SEGMENT_BYTES = 60 * 1024

    /** 再構成した 1 フレームの上限（4 MiB） */
    const val MAX_FRAME_BYTES = 4 * 1024 * 1024

    /** シグナリング JSON の最大サイズ（SDP は数 KiB。余裕を見て 64 KiB） */
    const val SIGNAL_MAX_BYTES = 64 * 1024

    /** DataChannel のラベル（PC が作り、Android は onDataChannel で受ける） */
    const val CHANNEL_LABEL = "linkflow"

    /** STUN サーバー（TURN は使わない） */
    val ICE_SERVER_URLS: List<String> = listOf(
        "stun:stun.cloudflare.com:3478",
        "stun:stun.l.google.com:19302",
    )

    /**
     * 内部多重化フレーム 1 つを、DataChannel の 1 メッセージ以下の断片へ分ける。
     * 返す各配列は `[区切り][本体]`。空フレームも単独 1 メッセージにする。
     * 上限（4 MiB）を超えるフレームは分割せず例外にする（受信側が捨てるため）。
     */
    fun split(frame: ByteArray, maxSegmentBytes: Int = MAX_SEGMENT_BYTES): List<ByteArray> {
        require(maxSegmentBytes > 0) { "分割サイズが不正です" }
        require(frame.size <= MAX_FRAME_BYTES) { "P2P で送るフレームが上限（4 MiB）を超えています" }
        if (frame.size <= maxSegmentBytes) {
            val out = ByteArray(1 + frame.size)
            out[0] = SEG_WHOLE
            frame.copyInto(out, destinationOffset = 1)
            return listOf(out)
        }
        val parts = ArrayList<ByteArray>((frame.size + maxSegmentBytes - 1) / maxSegmentBytes)
        var offset = 0
        while (offset < frame.size) {
            val end = minOf(frame.size, offset + maxSegmentBytes)
            val out = ByteArray(1 + (end - offset))
            out[0] = when {
                offset == 0 -> SEG_FIRST
                end >= frame.size -> SEG_LAST
                else -> SEG_MIDDLE
            }
            frame.copyInto(out, destinationOffset = 1, startIndex = offset, endIndex = end)
            parts.add(out)
            offset = end
        }
        return parts
    }

    /**
     * 受信した DataChannel メッセージをつなぎ合わせて、内部多重化フレームへ戻す。
     * 不正（順序の食い違い・上限超え・未知の区切り）なときは途中経過を捨てて null を返す。
     * DataChannel は ordered・reliable なので、食い違いは相手のバグか悪意として扱う。
     */
    class Reassembler(private val maxFrameBytes: Int = MAX_FRAME_BYTES) {
        private val chunks = ArrayList<ByteArray>()
        private var total = 0
        private var assembling = false

        /** 途中経過があるか */
        fun isAssembling(): Boolean = assembling

        fun reset() {
            chunks.clear()
            total = 0
            assembling = false
        }

        /** 1 メッセージを渡す。1 フレームが完成したらそれを返す */
        fun push(message: ByteArray): ByteArray? {
            if (message.isEmpty()) return null
            val marker = message[0]
            val bodySize = message.size - 1

            when (marker) {
                SEG_WHOLE -> {
                    // 組み立て途中に単独が来るのは不正。途中経過は捨て、単独フレームは受理する
                    reset()
                    if (bodySize > maxFrameBytes) return null
                    return message.copyOfRange(1, message.size)
                }
                SEG_FIRST -> {
                    reset()
                    if (bodySize > maxFrameBytes) return null
                    assembling = true
                    chunks.add(message.copyOfRange(1, message.size))
                    total = bodySize
                    return null
                }
                SEG_MIDDLE, SEG_LAST -> {
                    if (!assembling) return null
                    total += bodySize
                    if (total > maxFrameBytes) {
                        reset()
                        return null
                    }
                    chunks.add(message.copyOfRange(1, message.size))
                    if (marker == SEG_MIDDLE) return null
                    val out = ByteArray(total)
                    var pos = 0
                    for (c in chunks) {
                        c.copyInto(out, destinationOffset = pos)
                        pos += c.size
                    }
                    reset()
                    return out
                }
                else -> {
                    reset()
                    return null
                }
            }
        }
    }

    // ---- シグナリング（内部多重化フレーム 0x20 の JSON）----

    /** PC → Android のシグナリング。Android は answer 側なので受け付けるのは offer / ice / close だけ */
    sealed interface InSignal {
        data class Offer(val sdp: String) : InSignal

        /** candidate が空文字のときは「候補の収集が終わった」合図（addIceCandidate しない） */
        data class Ice(
            val candidate: String,
            val sdpMid: String?,
            val sdpMLineIndex: Int?,
        ) : InSignal

        data object Close : InSignal
    }

    /** Android → PC のシグナリング */
    sealed interface OutSignal {
        data object Hello : OutSignal

        data class Answer(val sdp: String) : OutSignal

        data class Ice(
            val candidate: String,
            val sdpMid: String?,
            val sdpMLineIndex: Int?,
        ) : OutSignal

        data object Close : OutSignal
    }

    /**
     * 受信したシグナリング（0x20 のペイロード）を解析する。
     * 形式が合わない・未知の種類は null（無視）。SDP・候補の中身は記録しない。
     */
    fun parseSignal(payload: ByteArray): InSignal? {
        if (payload.isEmpty() || payload.size > SIGNAL_MAX_BYTES) return null
        val obj = runCatching { JSONObject(String(payload, StandardCharsets.UTF_8)) }.getOrNull() ?: return null
        return when (obj.opt("t")) {
            "offer" -> {
                val sdp = obj.opt("sdp") as? String
                if (sdp.isNullOrEmpty()) null else InSignal.Offer(sdp)
            }
            "ice" -> {
                // 空文字の candidate は「候補の収集が終わった」合図として許す
                val candidate = obj.opt("candidate") as? String ?: return null
                val sdpMid = obj.opt("sdpMid") as? String
                val idx = obj.opt("sdpMLineIndex")
                val sdpMLineIndex = if (idx is Int && idx in 0..255) idx else null
                InSignal.Ice(candidate, sdpMid, sdpMLineIndex)
            }
            "close" -> InSignal.Close
            else -> null
        }
    }

    /** 送るシグナリングを JSON のバイト列にする */
    fun buildSignal(signal: OutSignal): ByteArray {
        val json = when (signal) {
            OutSignal.Hello -> JSONObject().put("t", "p2p_hello").put("v", 1)
            is OutSignal.Answer -> JSONObject().put("t", "answer").put("sdp", signal.sdp)
            is OutSignal.Ice -> JSONObject()
                .put("t", "ice")
                .put("candidate", signal.candidate)
                .put("sdpMid", signal.sdpMid ?: JSONObject.NULL)
                .put("sdpMLineIndex", signal.sdpMLineIndex ?: JSONObject.NULL)
            OutSignal.Close -> JSONObject().put("t", "close")
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }
}
