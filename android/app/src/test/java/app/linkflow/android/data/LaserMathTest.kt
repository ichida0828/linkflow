package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class LaserMathTest {

    private val deg = PI / 180.0

    @Test
    fun wrapAngle_foldsIntoMinusPiToPi() {
        assertEquals(0.0, LaserMath.wrapAngle(0.0), 1e-9)
        assertEquals(-170 * deg, LaserMath.wrapAngle(190 * deg), 1e-9)
        assertEquals(170 * deg, LaserMath.wrapAngle(-190 * deg), 1e-9)
        assertEquals(10 * deg, LaserMath.wrapAngle(370 * deg), 1e-9)
        // 179° → -179° をまたぐ小さな回転は +2° になる
        assertEquals(2 * deg, LaserMath.wrapAngle(-179 * deg - 179 * deg), 1e-9)
    }

    @Test
    fun horizontalRatio_thirtyDegreesIsFullWidth() {
        assertEquals(1.0, LaserMath.horizontalRatio(30 * deg, 30f), 1e-9)
        assertEquals(-0.5, LaserMath.horizontalRatio(-15 * deg, 30f), 1e-9)
        assertEquals(0.5, LaserMath.horizontalRatio(30 * deg, 60f), 1e-9)
    }

    @Test
    fun verticalRatio_upIsNegativeAndScaledByAspect() {
        // 上に 30° × 9/16 振ると画面の高さ 1 つぶん上
        assertEquals(-1.0, LaserMath.verticalRatio(30 * deg * 9.0 / 16.0, 30f), 1e-9)
        assertEquals(1.0, LaserMath.verticalRatio(-30 * deg * 9.0 / 16.0, 30f), 1e-9)
    }

    @Test
    fun sensitivity_isClamped() {
        assertEquals(15f, LaserMath.clampSensitivity(1f), 0f)
        assertEquals(60f, LaserMath.clampSensitivity(300f), 0f)
        assertEquals(1.0, LaserMath.horizontalRatio(15 * deg, 5f), 1e-9)
    }

    @Test
    fun aimFromRotationMatrix_identityPointsNorthLevel() {
        // 単位行列: 端末の +Y が世界の +Y（北）
        val r = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val aim = LaserMath.aimFromRotationMatrix(r)
        assertEquals(0.0, aim.azimuthRad, 1e-9)
        assertEquals(0.0, aim.elevationRad, 1e-9)
    }

    @Test
    fun aimFromRotationMatrix_yawRightIsPositiveAzimuth() {
        // 上から見て時計回りに 20° 回すと +Y は東寄り（vx > 0）
        val a = 20 * deg
        val r = floatArrayOf(
            Math.cos(a).toFloat(), Math.sin(a).toFloat(), 0f,
            -Math.sin(a).toFloat(), Math.cos(a).toFloat(), 0f,
            0f, 0f, 1f,
        )
        val aim = LaserMath.aimFromRotationMatrix(r)
        assertEquals(a, aim.azimuthRad, 1e-6)
    }

    @Test
    fun aimFromRotationMatrix_tiltUpIsPositiveElevation() {
        val e = 30 * deg
        // 端末の +Y が (0, cos e, sin e)
        val r = floatArrayOf(
            1f, 0f, 0f,
            0f, Math.cos(e).toFloat(), -Math.sin(e).toFloat(),
            0f, Math.sin(e).toFloat(), Math.cos(e).toFloat(),
        )
        val aim = LaserMath.aimFromRotationMatrix(r)
        assertEquals(e, aim.elevationRad, 1e-6)
        assertEquals(0.0, aim.azimuthRad, 1e-6)
    }

    @Test
    fun oneEuroFilter_firstValuePassesThrough() {
        val f = OneEuroFilter()
        assertEquals(0.4, f.filter(0.4, 0.0), 1e-12)
    }

    @Test
    fun oneEuroFilter_smoothsJitterAroundStillPosition() {
        val f = OneEuroFilter()
        var t = 0.0
        f.filter(0.0, t)
        var maxOut = 0.0
        // 位置は動かず、±0.002 の震えだけが乗っている
        for (i in 1..200) {
            t += 0.016
            val jitter = if (i % 2 == 0) 0.002 else -0.002
            maxOut = maxOf(maxOut, abs(f.filter(jitter, t)))
        }
        assertTrue("震えが小さくなること: $maxOut", maxOut < 0.002)
    }

    @Test
    fun oneEuroFilter_followsFastMotionWithSmallLag() {
        val f = OneEuroFilter()
        var t = 0.0
        f.filter(0.0, t)
        var out = 0.0
        // 1 秒で画面の幅 1 つぶん動かす
        for (i in 1..60) {
            t += 1.0 / 60
            out = f.filter(t, t)
        }
        assertTrue("速い動きにほぼ追従: $out", out > 0.9)
        assertTrue(out <= 1.0 + 1e-9)
    }

    @Test
    fun motionCore_azimuthWrapDoesNotJump() {
        val core = LaserMotionCore(30f)
        core.onAim(179 * deg, 0.0, 0.00)
        core.onAim(-179 * deg, 0.0, 0.016) // 実際は +2° 回っただけ
        val (dx, _) = core.drain()
        assertTrue("巻き戻しで飛ばない: $dx", dx > 0f && dx < 0.2f)
    }

    @Test
    fun motionCore_extremeElevationZeroesHorizontal() {
        val core = LaserMotionCore(30f)
        core.onAim(0.0, 85 * deg, 0.00)
        core.onAim(40 * deg, 85 * deg, 0.016) // 真上近くでは方位角が飛ぶので無視
        val (dx, _) = core.drain()
        assertEquals(0f, dx, 0f)
        // 極端な向きから戻った直後の 1 回も水平は 0
        core.onAim(-100 * deg, 10 * deg, 0.032)
        assertEquals(0f, core.drain().first, 0f)
        // その次からは通常どおり
        core.onAim(-90 * deg, 10 * deg, 0.048)
        assertTrue(core.drain().first > 0f)
    }

    @Test
    fun motionCore_rightIsPositiveDxAndUpIsNegativeDy() {
        val core = LaserMotionCore(30f)
        core.onAim(0.0, 0.0, 0.0)
        core.onAim(3 * deg, 3 * deg, 0.016)
        val (dx, dy) = core.drain()
        assertTrue(dx > 0f)
        assertTrue(dy < 0f)
        // drain で空になる
        assertEquals(0f to 0f, core.drain())
    }

    @Test
    fun motionCore_drainIsClampedToUnit() {
        val core = LaserMotionCore(15f)
        core.onAim(0.0, 0.0, 0.0)
        core.onAim(100 * deg, 0.0, 0.001) // 極端に大きな 1 回の変化
        val (dx, _) = core.drain()
        assertTrue(dx <= 1f && dx >= -1f)
    }

    @Test
    fun motionCore_gyroSignsMatchAimConvention() {
        val core = LaserMotionCore(30f)
        // 端末 Z 軸まわりの左回り（正）= 左へ振る → dx は負
        core.onGyro(0.0, 0.0, 1.0, 0.016, 0.016)
        assertTrue(core.drain().first < 0f)
        core.reset()
        // 端末 X 軸まわりの正 = 上端が上へ → dy は負
        core.onGyro(1.0, 0.0, 0.0, 0.016, 0.016)
        assertTrue(core.drain().second < 0f)
    }
}
