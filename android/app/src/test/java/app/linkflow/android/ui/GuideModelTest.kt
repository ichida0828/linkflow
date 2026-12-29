package app.linkflow.android.ui

import androidx.compose.ui.geometry.Rect
import app.linkflow.android.data.PhotoSendTracker.State
import app.linkflow.android.data.PhotoSendTracker.Status
import app.linkflow.android.ui.GuidePhotoProgress.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideModelTest {

    @Test
    fun 初めて開いた人にはようこそから出す() {
        assertEquals(GuideStep.WELCOME, initialGuideStep(isPaired = false, finished = false, saved = null))
    }

    @Test
    fun ペアリング済みで使っていた人と_終えた人には自動で出さない() {
        assertNull(initialGuideStep(isPaired = true, finished = false, saved = null))
        assertNull(initialGuideStep(isPaired = true, finished = true, saved = GuideStep.PAD))
        assertNull(initialGuideStep(isPaired = false, finished = true, saved = null))
    }

    @Test
    fun 途中で閉じたら続きから始める() {
        assertEquals(GuideStep.MIRROR, initialGuideStep(true, false, GuideStep.MIRROR))
        assertEquals(GuideStep.DONE, initialGuideStep(true, false, GuideStep.DONE))
        // ペアリングが済んだところで閉じた
        assertEquals(GuideStep.PHOTO, initialGuideStep(true, false, GuideStep.CONNECT))
        // 途中でペアリングが外れたら、つなぐところから
        assertEquals(GuideStep.CONNECT, initialGuideStep(false, false, GuideStep.PAD))
    }

    @Test
    fun 設定からは写真の段か続きから始める() {
        assertEquals(GuideStep.PHOTO, guideStepFromSettings(true, finished = true, saved = null))
        assertEquals(GuideStep.PHOTO, guideStepFromSettings(true, finished = true, saved = GuideStep.PRESENT))
        assertEquals(GuideStep.PRESENT, guideStepFromSettings(true, finished = false, saved = GuideStep.PRESENT))
    }

    @Test
    fun 段は順に進み_発表の次で終わる() {
        assertEquals(
            listOf(GuideStep.CONNECT, GuideStep.PHOTO, GuideStep.PAD, GuideStep.MIRROR, GuideStep.PRESENT, GuideStep.DONE),
            generateSequence(GuideStep.WELCOME.next()) { step -> step.next().takeIf { it != step } }.toList(),
        )
        assertEquals(GUIDE_STEP_COUNT, GuideStep.PRESENT.number)
        assertNull(GuideStep.fromName(""))
        assertNull(GuideStep.fromName(null))
    }

    @Test
    fun ガイドの前に送った写真では進まない() {
        val before = mapOf("a" to Status(State.SENT))
        val start = GuidePhotoProgress.start(before)
        assertEquals(Result.WAITING, start.update(before).result)

        val sending = start.update(before + ("b" to Status(State.SENDING)))
        assertEquals(Result.SENDING, sending.result)
        val sent = sending.update(before + ("b" to Status(State.SENT)))
        assertEquals(Result.SENT, sent.result)
        // 表示が消えても、届いたことは変わらない
        assertEquals(Result.SENT, sent.update(emptyMap()).result)
    }

    @Test
    fun 前に送った写真を送り直したら進む() {
        val before = mapOf("a" to Status(State.SENT))
        val again = GuidePhotoProgress.start(before).update(mapOf("a" to Status(State.QUEUED)))
        assertEquals(Result.SENDING, again.result)
        assertEquals(Result.SENT, again.update(before).result)
    }

    @Test
    fun 失敗したら写真と理由を覚え_送り直すと消える() {
        val failed = GuidePhotoProgress.start(emptyMap()).update(mapOf("a" to Status(State.FAILED, error = "容量不足")))
        assertEquals(Result.FAILED, failed.result)
        assertEquals("a", failed.failedKey)
        assertEquals("容量不足", failed.error)
        val retry = failed.update(mapOf("a" to Status(State.QUEUED)))
        assertEquals(Result.SENDING, retry.result)
        assertNull(retry.failedKey)
        // 送るのを中止したら、最初の案内に戻る
        assertEquals(Result.WAITING, retry.update(emptyMap()).result)
    }

    private fun panel(
        step: GuideStep = GuideStep.PHOTO,
        disconnected: Boolean = false,
        cloud: Boolean = false,
        permission: Boolean = true,
        denied: Boolean = false,
        count: Int? = 5,
        result: Result = Result.WAITING,
    ) = guidePanelFor(step, disconnected, cloud, permission, denied, count, result)

    @Test
    fun 写真の段の案内() {
        assertEquals(GuidePanel.PERMISSION, panel(permission = false, count = null))
        assertEquals(GuidePanel.NO_PHOTO, panel(permission = false, denied = true, count = null))
        assertEquals(GuidePanel.NO_PHOTO, panel(count = 0))
        assertEquals(GuidePanel.PHOTO, panel(count = null))
        assertEquals(GuidePanel.PHOTO, panel(result = Result.SENDING))
        assertEquals(GuidePanel.FAILED, panel(result = Result.FAILED))
        assertEquals(GuidePanel.SENT, panel(result = Result.SENT, disconnected = true))
    }

    @Test
    fun つながっていないときは段の案内より先に出す() {
        assertEquals(GuidePanel.CUT, panel(result = Result.FAILED, disconnected = true))
        assertEquals(GuidePanel.CUT, panel(step = GuideStep.MIRROR, disconnected = true))
        assertEquals(GuidePanel.CLOUD, panel(step = GuideStep.PAD, disconnected = true, cloud = true))
        // 写真が届いた記録は、ほかの段には影響しない
        assertEquals(GuidePanel.PRESENT, panel(step = GuideStep.PRESENT, result = Result.SENT))
    }

    @Test
    fun 失敗の説明は_見つからないなら直し方_それ以外は理由() {
        assertTrue(guidePhotoFailureText(null).startsWith("PC の LinkFlow が開いているか"))
        assertTrue(guidePhotoFailureText("容量不足").contains("容量不足"))
    }

    @Test
    fun PC版の入手先は_公開版は配布ページ_Git版はリリースの一覧() {
        assertEquals("https://ichida0828.github.io/linkflow/", pcDownloadUrl(storeEdition = true))
        assertEquals("https://github.com/ichida0828/linkflow/releases", pcDownloadUrl(storeEdition = false))
    }

    @Test
    fun 明るくする場所は送信エリアから写真2段まで() {
        val band = Rect(20f, 100f, 350f, 176f)
        val recent = Rect(20f, 190f, 350f, 210f)
        val area = guidePhotoArea(band, recent, photoCount = 12, gapPx = 15f)!!
        // 1 枚 100px。写真は 225 から始まり、2 段で 440 まで
        assertEquals(Rect(20f, 100f, 350f, 440f), area.bounds)
        assertEquals(Rect(135f, 225f, 235f, 325f), area.sample)
        assertEquals(1, area.sampleIndex)

        val one = guidePhotoArea(band, recent, photoCount = 1, gapPx = 15f)!!
        assertEquals(325f, one.bounds.bottom, 0.01f)
        assertEquals(0, one.sampleIndex)
        assertNull(guidePhotoArea(band, recent, photoCount = 0, gapPx = 15f))
        assertNull(guidePhotoArea(null, recent, photoCount = 3, gapPx = 15f))
        assertFalse(GuideStep.DONE.isOverlay)
    }
}
