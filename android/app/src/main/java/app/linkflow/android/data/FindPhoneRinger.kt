package app.linkflow.android.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 通知の「停止」ボタンからスマホを探すアラームを即時停止する BroadcastReceiver。
 */
class FindPhoneStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext as? LinkFlowApp ?: return
        app.findPhoneRinger.stopRinging()
    }
}

/**
 * 「スマホを探す」機能：マナーモード時でも USAGE_ALARM でアラーム音とバイブを最大 30 秒鳴動させる。
 */
class FindPhoneRinger(private val context: Context) {

    companion object {
        const val CHANNEL_ID = "linkflow_find_phone"
        private const val NOTIFICATION_ID = 1002
        const val MAX_RING_DURATION_MS = 30_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val _isRinging = MutableStateFlow(false)
    val isRinging: StateFlow<Boolean> = _isRinging.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null
    private var autoStopRunnable: Runnable? = null

    @Synchronized
    fun startRinging(): Boolean {
        stopRingingInternal()

        ensureChannel()
        showRingingNotification()

        val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        if (alarmUri != null) {
            runCatching {
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    setDataSource(context, alarmUri)
                    isLooping = true
                    prepare()
                    start()
                }
                mediaPlayer = player
            }
        }

        startVibration()

        val stopTask = Runnable { stopRinging() }
        autoStopRunnable = stopTask
        mainHandler.postDelayed(stopTask, MAX_RING_DURATION_MS)
        _isRinging.value = true
        return true
    }

    @Synchronized
    fun stopRinging(): Boolean {
        stopRingingInternal()
        return false
    }

    fun isActive(): Boolean = _isRinging.value

    private fun stopRingingInternal() {
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null

        runCatching {
            mediaPlayer?.apply {
                if (isPlaying) stop()
                release()
            }
        }
        mediaPlayer = null

        stopVibration()
        cancelNotification()
        _isRinging.value = false
    }

    private fun startVibration() {
        val pattern = longArrayOf(0L, 600L, 350L)
        val effect = VibrationEffect.createWaveform(pattern, 0)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ALARM)
                    .build()
                manager.defaultVibrator.vibrate(effect, attrs)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                @Suppress("DEPRECATION")
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .build()
                @Suppress("DEPRECATION")
                manager.defaultVibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                @Suppress("DEPRECATION")
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, attrs)
            }
        }
    }

    private fun stopVibration() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                manager.defaultVibrator.cancel()
            } else {
                @Suppress("DEPRECATION")
                val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                vibrator.cancel()
            }
        }
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_find_phone_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.notification_channel_find_phone_desc)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun showRingingNotification() {
        val stopIntent = Intent(context, FindPhoneStopReceiver::class.java)
        val stopPendingIntent = PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("PC から「スマホを探す」が実行されました")
            .setContentText("タップまたは「停止」を押してアラームを止めます（最大 30 秒）")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setContentIntent(stopPendingIntent)
            .addAction(0, "停止", stopPendingIntent)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun cancelNotification() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            manager.cancel(NOTIFICATION_ID)
        }
    }
}
