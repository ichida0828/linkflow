package app.linkflow.android.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/**
 * スマホの向きの変化を読み、レーザーポインターの移動量（画面の幅・高さに対する割合）にして渡す。
 * センサーは start() から stop() までの間だけ登録する（電池のため）。
 * 優先は GAME_ROTATION_VECTOR、無ければ GYROSCOPE で代用する。
 */
class LaserPointerTracker(
    context: Context,
    private val onMove: (dx: Float, dy: Float) -> Unit,
) : SensorEventListener {

    enum class Mode { ROTATION_VECTOR, GYROSCOPE, NONE }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    val mode: Mode = when {
        rotationSensor != null -> Mode.ROTATION_VECTOR
        gyroSensor != null -> Mode.GYROSCOPE
        else -> Mode.NONE
    }
    val isSupported: Boolean get() = mode != Mode.NONE

    private var core = LaserMotionCore()
    private val rotationMatrix = FloatArray(9)
    private var running = false
    private var lastEventNs = 0L
    private var lastEmitNs = 0L

    fun start(sensitivityDeg: Float) {
        if (running || !isSupported) return
        val sensor = if (mode == Mode.ROTATION_VECTOR) rotationSensor else gyroSensor
        core = LaserMotionCore(sensitivityDeg)
        lastEventNs = 0L
        lastEmitNs = 0L
        running = sensorManager?.registerListener(this, sensor, SAMPLING_PERIOD_US) == true
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        val tNs = event.timestamp
        val tSec = tNs / 1_000_000_000.0
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                val aim = LaserMath.aimFromRotationMatrix(rotationMatrix)
                core.onAim(aim.azimuthRad, aim.elevationRad, tSec)
            }
            Sensor.TYPE_GYROSCOPE -> {
                val dt = if (lastEventNs == 0L) 0.0 else (tNs - lastEventNs) / 1_000_000_000.0
                core.onGyro(
                    event.values[0].toDouble(),
                    event.values[1].toDouble(),
                    event.values[2].toDouble(),
                    dt,
                    tSec,
                )
            }
            else -> return
        }
        lastEventNs = tNs
        // 端末が頼んだより速く届けてきたときだけ、まとめて送る（間の差分は合計される）
        if (lastEmitNs == 0L) lastEmitNs = tNs
        if (tNs - lastEmitNs >= EMIT_INTERVAL_NS) {
            lastEmitNs = tNs
            val (dx, dy) = core.drain()
            if (dx != 0f || dy != 0f) onMove(dx, dy)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private companion object {
        /**
         * 向きを読む間隔（10ms = 1 秒に約 100 回）。60Hz の画面の 1 コマに 1 回以上届くようにする。
         * 200Hz を超えないので HIGH_SAMPLING_RATE_SENSORS の権限は要らない。
         */
        const val SAMPLING_PERIOD_US = 10_000

        /** 送る間隔の下限。読む間隔の揺れで 1 回おきに抜けないよう、10ms より少し短くする */
        const val EMIT_INTERVAL_NS = 8_000_000L
    }
}
