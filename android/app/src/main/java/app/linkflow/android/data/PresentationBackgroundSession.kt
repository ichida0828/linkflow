package app.linkflow.android.data

import android.content.Context
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 発表モードを LinkFlow が裏にいる間も音量ボタンで操作するための MediaSession。
 * 「音量ボタンを受け取る再生中のセッション」としてシステムに登録し、VolumeProvider.onAdjustVolume で押下を受け取る
 * （AccessibilityService・MediaProjection・SYSTEM_ALERT_WINDOW は使わない）。
 * メディア通知は出さない。押下は「押した」しか分からないため、判定は [BackgroundVolumeGesture] に任せる。
 */
class PresentationBackgroundSession(
    private val context: Context,
    private val onAction: (BackgroundVolumeGesture.Action) -> Unit,
) {
    enum class Vibe { POINTER_ON, POINTER_OFF, SLIDE }

    private val handler = Handler(Looper.getMainLooper())
    private val gesture = BackgroundVolumeGesture()
    private var session: MediaSession? = null
    private val tickRunnable = Runnable { dispatch(gesture.tick(SystemClock.uptimeMillis())) }

    @Synchronized
    fun start(): Boolean {
        if (session != null) return true
        gesture.reset()
        return runCatching {
            val s = MediaSession(context, "LinkFlowPresentation")
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                    .setActions(0L)
                    .build(),
            )
            s.setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) {
                    handler.post { onVolumeAdjust(direction) }
                }
            })
            s.isActive = true
            session = s
            true
        }.getOrDefault(false)
    }

    @Synchronized
    fun stop() {
        handler.removeCallbacks(tickRunnable)
        gesture.reset()
        val s = session ?: return
        session = null
        runCatching { s.isActive = false }
        runCatching { s.release() }
    }

    private fun onVolumeAdjust(direction: Int) {
        if (session == null) return
        val now = SystemClock.uptimeMillis()
        dispatch(gesture.onAdjust(direction, now))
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
