package app.linkflow.android.data

import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhotoSendTrackerTest {

    @Test
    fun 成功すると送信済みになる() = runTest {
        val tracker = PhotoSendTracker(this)
        tracker.enqueue("a") { onProgress ->
            onProgress(0.5f)
            Result.success(Unit)
        }
        advanceUntilIdle()
        assertEquals(PhotoSendTracker.State.SENT, tracker.statuses.value["a"]?.state)
    }

    @Test
    fun 進み具合は1パーセント単位で変わったときだけ知らせる() = runTest {
        val tracker = PhotoSendTracker(this)
        val seen = mutableListOf<Float?>()
        tracker.enqueue("a") { onProgress ->
            for (p in listOf(0.500f, 0.501f, 0.509f, 0.52f, 1f)) {
                onProgress(p)
                seen += tracker.statuses.value["a"]?.progress
            }
            Result.success(Unit)
        }
        advanceUntilIdle()
        assertEquals(listOf<Float?>(0.500f, 0.500f, 0.500f, 0.52f, 1f), seen)
    }

    @Test
    fun 失敗すると理由つきで失敗になる() = runTest {
        val tracker = PhotoSendTracker(this)
        tracker.enqueue("a") { Result.failure<Unit>(IOException("つながりません")) }
        advanceUntilIdle()
        val s = tracker.statuses.value["a"]!!
        assertEquals(PhotoSendTracker.State.FAILED, s.state)
        assertEquals("つながりません", s.error)
        assertEquals(1, tracker.failedCount())
        tracker.dismiss("a")
        assertNull(tracker.statuses.value["a"])
    }

    @Test
    fun 送信中は1枚ずつで_後ろは順番待ち() = runTest {
        val tracker = PhotoSendTracker(this)
        val gate = CompletableDeferred<Unit>()
        tracker.enqueue("a") { gate.await(); Result.success(Unit) }
        tracker.enqueue("b") { Result.success(Unit) }
        advanceUntilIdle()
        assertEquals(PhotoSendTracker.State.SENDING, tracker.statuses.value["a"]?.state)
        assertEquals(PhotoSendTracker.State.QUEUED, tracker.statuses.value["b"]?.state)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(PhotoSendTracker.State.SENT, tracker.statuses.value["a"]?.state)
        assertEquals(PhotoSendTracker.State.SENT, tracker.statuses.value["b"]?.state)
    }

    @Test
    fun 送信中の1枚だけを止められる() = runTest {
        val tracker = PhotoSendTracker(this)
        val gate = CompletableDeferred<Unit>()
        tracker.enqueue("a") { gate.await(); Result.success(Unit) }
        tracker.enqueue("b") { Result.success(Unit) }
        advanceUntilIdle()
        tracker.cancel("a")
        advanceUntilIdle()
        assertNull(tracker.statuses.value["a"])
        // 止めたあと、順番待ちだった b は送られる
        assertEquals(PhotoSendTracker.State.SENT, tracker.statuses.value["b"]?.state)
    }

    @Test
    fun 順番待ちの1枚を止めても_ほかは送られる() = runTest {
        val tracker = PhotoSendTracker(this)
        val gate = CompletableDeferred<Unit>()
        tracker.enqueue("a") { gate.await(); Result.success(Unit) }
        tracker.enqueue("b") { Result.success(Unit) }
        advanceUntilIdle()
        tracker.cancel("b")
        advanceUntilIdle()
        assertNull(tracker.statuses.value["b"])
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(PhotoSendTracker.State.SENT, tracker.statuses.value["a"]?.state)
    }

    @Test
    fun 送信中の写真をもう一度入れても二重にならない() = runTest {
        val tracker = PhotoSendTracker(this)
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        tracker.enqueue("a") { calls++; gate.await(); Result.success(Unit) }
        tracker.enqueue("a") { calls++; Result.success(Unit) }
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, calls)
    }

    @Test
    fun 進み具合は0から1にそろえる() {
        assertEquals(0.5f, uploadProgressFraction(50, 100)!!, 0.001f)
        assertEquals(1f, uploadProgressFraction(200, 100)!!, 0.001f)
        assertNull(uploadProgressFraction(10, 0))
    }

    @Test
    fun 失敗のお知らせ() {
        assertEquals("PC が見つかりません", sendFailureNotice(null))
        assertEquals("PC が見つかりません", sendFailureNotice("PC のアドレスが不明です"))
        assertEquals("PC が見つかりません", sendFailureNotice("Failed to connect to /192.168.0.2:8080"))
        assertEquals("送信できませんでした：容量が足りません", sendFailureNotice("容量が足りません"))
    }

    @Test
    fun 読んだ量が進み具合として届く() {
        val seen = mutableListOf<Pair<Long, Long>>()
        val stream = ProgressInputStream(ByteArrayInputStream(ByteArray(10)), 10, null) { s, t -> seen += s to t }
        val buf = ByteArray(4)
        stream.read(buf, 0, 4)
        stream.read(buf, 0, 4)
        assertEquals(listOf(4L to 10L, 8L to 10L), seen)
    }

    @Test
    fun 取り消されたあとの読み込みは止まる() {
        val job = Job()
        val stream = ProgressInputStream(ByteArrayInputStream(ByteArray(10)), 10, job, null)
        stream.read()
        job.cancel()
        try {
            stream.read()
            fail("取り消し後は読めないはず")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertTrue(true)
        }
    }
}
