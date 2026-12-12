package app.linkflow.android.data

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2

/**
 * 発表モード（レーザーポインター）の角度計算。Android API に依存しない純粋な処理だけを置く。
 */
object LaserMath {

    /** 感度（左右何度で画面の幅か）の既定・範囲 */
    const val DEFAULT_SENSITIVITY_DEG = 30f
    const val MIN_SENSITIVITY_DEG = 15f
    const val MAX_SENSITIVITY_DEG = 60f

    /** 縦の感度は画面の縦横比（16:9）を考慮して、横の 9/16 の角度で画面の高さに相当させる */
    const val VERTICAL_ASPECT = 9.0 / 16.0

    /** 仰角がこれを超える向き（真上・真下に近い）では方位角が不安定なので水平の移動を 0 にする */
    const val EXTREME_ELEVATION_RAD = 80.0 * PI / 180.0

    /** 角度を -π〜π に巻き戻す（方位角の差が ±π をまたいだときの飛びを防ぐ） */
    fun wrapAngle(rad: Double): Double {
        var a = rad % (2 * PI)
        if (a > PI) a -= 2 * PI
        if (a < -PI) a += 2 * PI
        return a
    }

    fun clampSensitivity(deg: Float): Float = deg.coerceIn(MIN_SENSITIVITY_DEG, MAX_SENSITIVITY_DEG)

    /** 方位角の差（ラジアン、右へ振ると正）→ 画面幅に対する割合 */
    fun horizontalRatio(deltaAzimuthRad: Double, sensitivityDeg: Float): Double =
        deltaAzimuthRad / Math.toRadians(clampSensitivity(sensitivityDeg).toDouble())

    /** 仰角の差（ラジアン、上へ振ると正）→ 画面高さに対する割合（上に振ると点は上 = 負） */
    fun verticalRatio(deltaElevationRad: Double, sensitivityDeg: Float): Double =
        -deltaElevationRad /
            (Math.toRadians(clampSensitivity(sensitivityDeg).toDouble()) * VERTICAL_ASPECT)

    /** 端末の「上端が指す方向」の方位角（北基準で時計回りが正）と仰角 */
    data class Aim(val azimuthRad: Double, val elevationRad: Double)

    /**
     * getRotationMatrixFromVector の 3x3 行列（行優先、端末座標→世界座標）から、
     * 端末の +Y 軸（上端）が世界座標で指す方向を求める。
     */
    fun aimFromRotationMatrix(r: FloatArray): Aim {
        val vx = r[1].toDouble()
        val vy = r[4].toDouble()
        val vz = r[7].toDouble()
        return Aim(
            azimuthRad = atan2(vx, vy),
            elevationRad = asin(vz.coerceIn(-1.0, 1.0)),
        )
    }
}

/**
 * 1€ フィルター（One Euro Filter）。手ぶれはゆっくり動くときだけ強く抑え、速く動かすときは遅れさせない。
 * 参考: Casiez et al. 2012。
 */
class OneEuroFilter(
    private val minCutoffHz: Double = LaserMotionCore.MIN_CUTOFF_HZ,
    private val beta: Double = LaserMotionCore.BETA,
    private val derivativeCutoffHz: Double = LaserMotionCore.DERIVATIVE_CUTOFF_HZ,
) {
    private var hasPrev = false
    private var prevTime = 0.0
    private var prevRaw = 0.0
    private var prevFiltered = 0.0
    private var prevDerivative = 0.0

    fun reset() {
        hasPrev = false
    }

    private fun alpha(cutoffHz: Double, dt: Double): Double {
        val tau = 1.0 / (2.0 * PI * cutoffHz)
        return 1.0 / (1.0 + tau / dt)
    }

    fun filter(value: Double, timeSec: Double): Double {
        if (!hasPrev) {
            hasPrev = true
            prevTime = timeSec
            prevRaw = value
            prevFiltered = value
            prevDerivative = 0.0
            return value
        }
        val dt = (timeSec - prevTime).coerceAtLeast(1e-4)
        val rawDerivative = (value - prevRaw) / dt
        val derivative = prevDerivative + alpha(derivativeCutoffHz, dt) * (rawDerivative - prevDerivative)
        val cutoff = minCutoffHz + beta * abs(derivative)
        val filtered = prevFiltered + alpha(cutoff, dt) * (value - prevFiltered)
        prevTime = timeSec
        prevRaw = value
        prevDerivative = derivative
        prevFiltered = filtered
        return filtered
    }
}

/**
 * センサーの出力（向きの角度、または角速度）を、画面の幅・高さに対する移動の割合へ変えて溜める。
 * 手ぶれ対策として、累積位置に 1€ フィルターを掛け、その差分を出力する。
 */
class LaserMotionCore(
    private val sensitivityDeg: Float = LaserMath.DEFAULT_SENSITIVITY_DEG,
) {
    companion object {
        // 1€ フィルターの定数。位置の単位は「画面幅に対する割合」なので速度は割合/秒。
        // 実機で手ぶれの残り方・遅れ方を見て調整する想定の初期値。
        const val MIN_CUTOFF_HZ = 1.5
        const val BETA = 8.0
        const val DERIVATIVE_CUTOFF_HZ = 1.0

        /**
         * ジャイロ代用時の符号。端末 Z 軸（画面の手前向き）まわりの左回り（正）は、上から見て左へ振る動きなので
         * 方位角（時計回りが正）は減る → -1。端末 X 軸まわりの正は上端が上へ向く動きなので仰角は増える → +1。
         * 実機で逆なら、ここだけ反転する。
         */
        const val GYRO_YAW_SIGN = -1.0
        const val GYRO_PITCH_SIGN = 1.0
    }

    private val filterX = OneEuroFilter()
    private val filterY = OneEuroFilter()
    private var posX = 0.0
    private var posY = 0.0
    private var lastFilteredX = 0.0
    private var lastFilteredY = 0.0
    private var outX = 0.0
    private var outY = 0.0

    private var hasAim = false
    private var prevAzimuth = 0.0
    private var prevElevation = 0.0
    private var prevExtreme = false

    fun reset() {
        filterX.reset()
        filterY.reset()
        posX = 0.0
        posY = 0.0
        lastFilteredX = 0.0
        lastFilteredY = 0.0
        outX = 0.0
        outY = 0.0
        hasAim = false
        prevExtreme = false
    }

    /** 向き（方位角・仰角）を受け取り、前回との差を溜める */
    fun onAim(azimuthRad: Double, elevationRad: Double, timeSec: Double) {
        val extreme = abs(elevationRad) > LaserMath.EXTREME_ELEVATION_RAD
        if (!hasAim) {
            hasAim = true
            prevAzimuth = azimuthRad
            prevElevation = elevationRad
            prevExtreme = extreme
            return
        }
        // 極端な向きの間、および極端な向きから戻った直後の 1 回は、方位角が飛ぶので水平を 0 にする
        val dAz = if (extreme || prevExtreme) 0.0 else LaserMath.wrapAngle(azimuthRad - prevAzimuth)
        val dEl = elevationRad - prevElevation
        prevAzimuth = azimuthRad
        prevElevation = elevationRad
        prevExtreme = extreme
        addRatio(
            LaserMath.horizontalRatio(dAz, sensitivityDeg),
            LaserMath.verticalRatio(dEl, sensitivityDeg),
            timeSec,
        )
    }

    /** ジャイロ（端末座標の角速度 rad/s）を受け取り、経過時間を掛けて角度の差にして溜める */
    fun onGyro(wx: Double, @Suppress("UNUSED_PARAMETER") wy: Double, wz: Double, dtSec: Double, timeSec: Double) {
        if (dtSec <= 0.0) return
        val dAz = GYRO_YAW_SIGN * wz * dtSec
        val dEl = GYRO_PITCH_SIGN * wx * dtSec
        addRatio(
            LaserMath.horizontalRatio(dAz, sensitivityDeg),
            LaserMath.verticalRatio(dEl, sensitivityDeg),
            timeSec,
        )
    }

    private fun addRatio(dx: Double, dy: Double, timeSec: Double) {
        posX += dx
        posY += dy
        val fx = filterX.filter(posX, timeSec)
        val fy = filterY.filter(posY, timeSec)
        outX += fx - lastFilteredX
        outY += fy - lastFilteredY
        lastFilteredX = fx
        lastFilteredY = fy
    }

    /** 溜まった移動量（-1〜1 に収める）を取り出して空にする */
    fun drain(): Pair<Float, Float> {
        val x = outX.coerceIn(-1.0, 1.0).toFloat()
        val y = outY.coerceIn(-1.0, 1.0).toFloat()
        outX = 0.0
        outY = 0.0
        return x to y
    }
}
