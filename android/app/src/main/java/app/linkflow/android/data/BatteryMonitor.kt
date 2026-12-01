package app.linkflow.android.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 端末の電池残量（0..100）と充電状態を監視するモニター。
 */
class BatteryMonitor(private val context: Context) {

    data class BatteryStatus(
        val level: Int = -1,
        val isCharging: Boolean = false,
    ) {
        val isValid: Boolean get() = level in 0..100
    }

    private val _status = MutableStateFlow(BatteryStatus())
    val status: StateFlow<BatteryStatus> = _status.asStateFlow()

    private var receiver: BroadcastReceiver? = null
    private var onChangedListener: ((BatteryStatus) -> Unit)? = null

    fun start(onChanged: ((BatteryStatus) -> Unit)? = null) {
        onChangedListener = onChanged
        if (receiver != null) {
            refreshFromSticky()
            return
        }

        val br = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent != null) {
                    updateFromIntent(intent, notify = true)
                }
            }
        }
        receiver = br
        val sticky = runCatching {
            context.registerReceiver(br, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (sticky != null) {
            updateFromIntent(sticky, notify = false)
        }
    }

    fun stop() {
        val br = receiver ?: return
        receiver = null
        onChangedListener = null
        runCatching {
            context.unregisterReceiver(br)
        }
    }

    fun refreshFromSticky(): BatteryStatus {
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (sticky != null) {
            updateFromIntent(sticky, notify = false)
        }
        return _status.value
    }

    private fun updateFromIntent(intent: Intent, notify: Boolean) {
        val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val rawScale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).takeIf { it > 0 } ?: 100
        if (rawLevel < 0) return

        val percent = ((rawLevel * 100f) / rawScale).toInt().coerceIn(0, 100)
        val statusExtra = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val pluggedExtra = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val isCharging = statusExtra == BatteryManager.BATTERY_STATUS_CHARGING ||
            statusExtra == BatteryManager.BATTERY_STATUS_FULL ||
            pluggedExtra != 0

        val next = BatteryStatus(level = percent, isCharging = isCharging)
        val prev = _status.value
        if (next != prev) {
            _status.value = next
            if (notify) {
                onChangedListener?.invoke(next)
            }
        }
    }
}
