package party.qwer.iris.ex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class RealtimeTest {
    @Test
    fun watchesOnlyTheMessageDatabaseFiles() {
        assertTrue(ChangeFilter.isRelevant("KakaoTalk.db"))
        assertTrue(ChangeFilter.isRelevant("KakaoTalk.db-wal"))
        assertTrue(ChangeFilter.isRelevant("KakaoTalk.db-journal"))
        assertFalse(ChangeFilter.isRelevant("KakaoTalk.db-shm"))
        assertFalse(ChangeFilter.isRelevant("KakaoTalk2.db-wal"))
        assertFalse(ChangeFilter.isRelevant(null))
    }

    @Test
    fun burstOfSignalsBecomesOneQueuedRun() {
        val queue = ArrayList<Runnable>()
        var runs = 0
        val coalescer = Coalescer({ queue.add(it) }, Runnable { runs++ })

        assertTrue(coalescer.signal())
        assertFalse(coalescer.signal())
        assertFalse(coalescer.signal())
        assertEquals(1, queue.size)

        queue.removeAt(0).run()
        assertEquals(1, runs)
    }

    @Test
    fun signalDuringARunSchedulesOneMore() {
        val queue = ArrayList<Runnable>()
        var runs = 0
        lateinit var coalescer: Coalescer
        coalescer = Coalescer({ queue.add(it) }, Runnable {
            runs++
            // 실행 중에 온 변경은 놓치면 안 된다 — 한 번 더 예약되어야 한다.
            if (runs == 1) assertTrue(coalescer.signal())
        })

        coalescer.signal()
        queue.removeAt(0).run()
        assertEquals(1, queue.size)
        queue.removeAt(0).run()
        assertEquals(2, runs)
        assertTrue(queue.isEmpty())
    }

    @Test
    fun rejectedSubmitDoesNotStayPending() {
        var accept = false
        val queue = ArrayList<Runnable>()
        val coalescer = Coalescer({ if (!accept) throw IllegalStateException("shut down") else queue.add(it) }, Runnable {})

        assertFalse(coalescer.signal())
        accept = true
        assertTrue(coalescer.signal())
        assertEquals(1, queue.size)
    }

    @Test
    fun realtimeIsOnUnlessTurnedOff() {
        assertTrue(RealtimePolicy.parseEnabled(null))
        assertTrue(RealtimePolicy.parseEnabled(""))
        assertTrue(RealtimePolicy.parseEnabled("on"))
        assertFalse(RealtimePolicy.parseEnabled("off"))
        assertFalse(RealtimePolicy.parseEnabled(" OFF "))
    }

    @Test
    fun fallbackIntervalHasAFloor() {
        assertEquals(1000L, RealtimePolicy.parseFallbackMs(null))
        assertEquals(1000L, RealtimePolicy.parseFallbackMs("abc"))
        assertEquals(1000L, RealtimePolicy.parseFallbackMs("49"))
        assertEquals(1000L, RealtimePolicy.parseFallbackMs("-5"))
        assertEquals(50L, RealtimePolicy.parseFallbackMs("50"))
        assertEquals(5000L, RealtimePolicy.parseFallbackMs(" 5000 "))
    }

    @Test
    fun pollingSlowsDownOnlyWhileTheWatchIsAlive() {
        // 감시가 죽어 있으면 upstream 과 같은 간격.
        assertEquals(100L, RealtimePolicy.delay(active = false, configured = 100, fallbackMs = 1000))
        // 살아 있으면 안전망 간격으로 늦춘다 — 설정값이 더 느리면 설정값을 지킨다.
        assertEquals(1000L, RealtimePolicy.delay(active = true, configured = 100, fallbackMs = 1000))
        assertEquals(3000L, RealtimePolicy.delay(active = true, configured = 3000, fallbackMs = 1000))
    }

    @Test
    fun modeNamesTheActualSource() {
        assertEquals("polling (realtime off)", RealtimePolicy.mode(enabled = false, active = false))
        assertEquals("polling (realtime off)", RealtimePolicy.mode(enabled = false, active = true))
        assertEquals("inotify", RealtimePolicy.mode(enabled = true, active = true))
        assertEquals("polling (watch failed)", RealtimePolicy.mode(enabled = true, active = false))
    }

    @Test
    fun startOnAMissingDirectoryFallsBackToPolling() {
        assumeTrue(Realtime.enabled)
        var called = 0

        assertFalse(Realtime.start("/nonexistent/iris-ex-test") { called++ })
        assertFalse(Realtime.active)
        assertTrue(Realtime.lastError!!.startsWith("not a directory"))
        assertEquals("polling (watch failed)", Realtime.mode())
        assertEquals(100L, Realtime.effectiveDelay(100))
        assertEquals(0, called)
    }

    @Test
    fun startNeverThrowsWhenTheWatchCannotBeCreated() {
        // JVM 단위 테스트에는 android.os.FileObserver 의 구현이 없다(스텁이 예외를 던진다).
        // 기기에서 inotify 가 실패했을 때와 같은 경로 — 예외가 새지 않고 폴링으로 남아야 한다.
        assumeTrue(Realtime.enabled)
        val dir = tempDir("realtime")

        assertFalse(Realtime.start(dir.path) {})
        assertFalse(Realtime.active)
        assertTrue(Realtime.lastError != null)
        assertEquals("polling (watch failed)", Realtime.mode())
        Realtime.stop()
    }
}
