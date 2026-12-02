package app.linkflow.android.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardLoopGuardTest {

    @Test
    fun ignoresMatchingHashWithinCooldownAndAllowsAfterThreeSeconds() {
        var nowMs = 10_000L
        val guard = ClipboardLoopGuard(cooldownMs = 3_000L, timeProvider = { nowMs })
        val hashA = Protocol.sha256Hex("hello from pc")
        val hashB = Protocol.sha256Hex("different text")

        guard.recordAppliedFromRemote(hashA)

        // 0ms 時点: 同一ハッシュは無視、異なるハッシュは通過
        assertTrue(guard.shouldIgnoreLocalChange(hashA))
        assertFalse(guard.shouldIgnoreLocalChange(hashB))

        // 2999ms 時点: まだ 3 秒未満なので無視
        nowMs = 12_999L
        assertTrue(guard.shouldIgnoreLocalChange(hashA))

        // 3000ms 時点: クールダウン終了で通過
        nowMs = 13_000L
        assertFalse(guard.shouldIgnoreLocalChange(hashA))
    }

    @Test
    fun autoSendSuppressesRepeatedSameHashUntilChanged() {
        var nowMs = 1_000L
        val guard = ClipboardLoopGuard(cooldownMs = 3_000L, timeProvider = { nowMs })
        val hashA = Protocol.sha256Hex("clip-a")
        val hashB = Protocol.sha256Hex("clip-b")

        assertFalse(guard.shouldSuppressAutoSend(hashA))
        guard.recordSent(hashA)
        assertTrue(guard.shouldSuppressAutoSend(hashA))
        assertFalse(guard.shouldSuppressAutoSend(hashB))
    }

    @Test
    fun remembersLastSentHashAcrossRestart() {
        val saved = mutableListOf<String>()
        val hashA = Protocol.sha256Hex("clip-a")
        val hashB = Protocol.sha256Hex("from-pc")

        val first = ClipboardLoopGuard(onSentHashChanged = { saved.add(it) })
        first.recordSent(hashA)
        first.recordSent(hashA)
        // 同じ内容では書き出しは 1 回だけ
        assertTrue(saved == listOf(hashA))

        // アプリが終了されて開き直しても、保存しておいたハッシュで同じ内容の再送を止める
        val restarted = ClipboardLoopGuard(initialSentHash = saved.last())
        assertTrue(restarted.shouldSuppressAutoSend(hashA))

        // PC から受け取った内容も保存される（開き直したときに PC へ送り返さない）
        restarted.recordAppliedFromRemote(hashB)
        val restartedAgain = ClipboardLoopGuard(initialSentHash = hashB)
        assertTrue(restartedAgain.shouldSuppressAutoSend(hashB))
        assertFalse(restartedAgain.shouldSuppressAutoSend(hashA))
    }
}
