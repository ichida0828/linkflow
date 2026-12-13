package app.linkflow.android.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 発表モードを LinkFlow が裏にいる間も音量ボタンで操作するための仕組み
 * （AccessibilityService・MediaProjection・SYSTEM_ALERT_WINDOW は使わない）。
 *
 * 最初は MediaSession の VolumeProvider（リモート再生扱い）で受け取っていたが、Xperia（Android 14 以降）では
 * 音量パネルにキャストの音量バーが出るだけで onAdjustVolume が届かなかった（2026-12-13 本人の実機で確認）。
 * そのため次のやり方に変えた：
 * 1. 無音の音声を流して「メディア音量」を操作対象にする（オーディオフォーカスは取らないので他のアプリは止まらない）。
 * 2. メディア音量を真ん中に合わせておき、音量ボタンで変わったら上がった／下がったを判定して、すぐ真ん中に戻す。
 * 3. 終わったら元の音量に戻す。
 * 押下は「押した」しか分からないため、判定は [BackgroundVolumeGesture] に任せる。
 */
class PresentationBackgroundSession(
    private val context: Context,
    private val onAction: (BackgroundVolumeGesture.Action) -> Unit,
) {
    enum class Vibe { POINTER_ON, POINTER_OFF, SLIDE }

    companion object {
        // AudioManager の非公開定数（音量が変わったときのブロードキャスト）。長く使われており、動的登録で受け取れる
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"

        /** 基準の音量から変わった向き（上がった = +1、下がった = -1、同じ = 0） */
        fun directionOf(baseline: Int, current: Int): Int = Integer.signum(current - baseline)

        /** 基準にする音量（上にも下にも動かせるよう真ん中。最大が 1 以下なら判定できないので -1） */
        fun baselineFor(maxVolume: Int): Int = if (maxVolume >= 2) maxVolume / 2 else -1
    }

    private val handler = Handler(Looper.getMainLooper())
    private val gesture = BackgroundVolumeGesture()
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val tickRunnable = Runnable { dispatch(gesture.tick(SystemClock.uptimeMillis())) }

    private var running = false
    private var baseline = -1
    private var originalVolume = -1
    private var track: AudioTrack? = null
    private var receiver: BroadcastReceiver? = null

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        gesture.reset()
        return runCatching {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val base = baselineFor(max)
            if (base < 0) return false
            originalVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            baseline = base
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, base, 0)
            track = startSilentTrack()
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (intent.getIntExtra(EXTRA_STREAM_TYPE, -1) != AudioManager.STREAM_MUSIC) return
                    val value = intent.getIntExtra(EXTRA_STREAM_VALUE, -1)
                    if (value >= 0) onVolumeChanged(value)
                }
            }
            val filter = IntentFilter(ACTION_VOLUME_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(r, filter)
            }
            receiver = r
            running = true
            true
        }.getOrElse {
            cleanUp()
            false
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        cleanUp()
    }

    private fun cleanUp() {
        running = false
        handler.removeCallbacks(tickRunnable)
        gesture.reset()
        receiver?.let { r -> runCatching { context.unregisterReceiver(r) } }
        receiver = null
        track?.let { t ->
            runCatching { t.stop() }
            runCatching { t.release() }
        }
        track = null
        // 元の音量に戻す
        if (originalVolume >= 0) {
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, originalVolume, 0) }
        }
        originalVolume = -1
        baseline = -1
    }

    /** 無音を繰り返し流す（メディア音量を音量ボタンの操作対象にするため）。フォーカスは取らない */
    private fun startSilentTrack(): AudioTrack {
        val sampleRate = 8000
        val frames = sampleRate / 2 // 0.5 秒分の無音をループ
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(frames * 2)
            .build()
        t.write(ShortArray(frames), 0, frames)
        t.setLoopPoints(0, frames, -1)
        t.play()
        return t
    }

    private fun onVolumeChanged(value: Int) {
        val base = synchronized(this) { if (running) baseline else -1 }
        if (base < 0 || value == base) return // 自分で戻したときの通知は無視
        val direction = directionOf(base, value)
        // すぐ真ん中に戻して、次の押下も判定できるようにする
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, base, 0) }
        dispatch(gesture.onAdjust(direction, SystemClock.uptimeMillis()))
    }

    private fun dispatch(actions: List<BackgroundVolumeGesture.Action>) {
        handler.removeCallbacks(tickRunnable)
        // 保留中の「次へ」があれば、確定する時刻に tick する
        gesture.pendingFlushAtMs()?.let { at ->
            handler.postDelayed(tickRunnable, (at - SystemClock.uptimeMillis()).coerceAtLeast(1L))
        }
        actions.forEach { runCatching { onAction(it) } }
    }

    /** 画面を見ずに状態が分かるよう、ごく短く振動する。ON は 1 回、OFF は 2 回、次へ・前へは 1 回 */
    fun vibrate(kind: Vibe) {
        val pattern = when (kind) {
            Vibe.POINTER_ON -> longArrayOf(0L, 40L)
            Vibe.POINTER_OFF -> longArrayOf(0L, 30L, 70L, 30L)
            Vibe.SLIDE -> longArrayOf(0L, 20L)
        }
        runCatching {
            val effect = VibrationEffect.createWaveform(pattern, -1)
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(effect)
        }
    }
}
