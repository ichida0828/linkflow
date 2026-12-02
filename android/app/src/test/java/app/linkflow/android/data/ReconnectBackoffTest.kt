package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectBackoffTest {
    @Test
    fun 待機時間は1_2_4_8_15_30_60秒と伸びる() {
        var ms = 1_000L
        val seq = mutableListOf(ms)
        repeat(6) {
            ms = nextReconnectBackoffMs(ms)
            seq.add(ms)
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L), seq)
    }

    @Test
    fun 上限の60秒で頭打ちになる() {
        assertEquals(60_000L, nextReconnectBackoffMs(60_000L))
        assertEquals(60_000L, nextReconnectBackoffMs(45_000L))
    }
}
