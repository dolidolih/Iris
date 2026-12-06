package party.qwer.iris.ex

import android.os.FileObserver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    // ── RealtimeWatch: 가짜 감시기로 확인하는 상태와 판단 ─────────────────────────

    @Test
    fun offNeverTouchesTheWatcher() {
        val watchers = FakeWatchers()
        val realtime = RealtimeWatch(envOf("IRIS_REALTIME" to "off"), watchers::watch)

        assertFalse(realtime.enabled)
        assertFalse(realtime.start(tempDir("realtime").path) {})
        assertFalse(realtime.active)
        assertTrue(watchers.created.isEmpty())
        assertEquals("polling (realtime off)", realtime.mode())
        // upstream 과 같은 간격 그대로.
        assertEquals(100L, realtime.effectiveDelay(100))
    }

    @Test
    fun startOnAMissingDirectoryFallsBackToPolling() {
        val watchers = FakeWatchers()
        val realtime = RealtimeWatch(envOf(), watchers::watch)
        var called = 0

        assertFalse(realtime.start("/nonexistent/iris-ex-test") { called++ })
        assertFalse(realtime.active)
        assertTrue(realtime.lastError!!.startsWith("not a directory"))
        assertEquals("polling (watch failed)", realtime.mode())
        assertEquals(100L, realtime.effectiveDelay(100))
        assertEquals(0, called)
        assertTrue(watchers.created.isEmpty())
    }

    @Test
    fun startNeverThrowsWhenTheWatchCannotBeCreated() {
        // 기기에서 inotify 가 실패했을 때(감시 한도 초과 등) — 예외가 새지 않고 폴링으로 남아야 한다.
        val realtime = RealtimeWatch(envOf()) { _, _ -> throw IllegalStateException("inotify limit reached") }

        assertFalse(realtime.start(tempDir("realtime").path) {})
        assertFalse(realtime.active)
        assertEquals("IllegalStateException: inotify limit reached", realtime.lastError)
        assertNull(realtime.watchedDir)
        assertEquals("polling (watch failed)", realtime.mode())
        assertEquals(100L, realtime.effectiveDelay(100))
    }

    @Test
    fun aLiveWatchSlowsPollingDownToTheFallbackInterval() {
        val watchers = FakeWatchers()
        val dir = tempDir("realtime")
        val realtime = RealtimeWatch(envOf("IRIS_REALTIME_FALLBACK_MS" to "2500"), watchers::watch)

        assertTrue(realtime.enabled)
        assertFalse(realtime.active)
        assertTrue(realtime.start(dir.path) {})

        assertTrue(realtime.active)
        assertEquals(dir.path, realtime.watchedDir)
        assertEquals(dir, watchers.created.single().dir)
        assertNull(realtime.lastError)
        assertEquals("inotify", realtime.mode())
        assertEquals(2500L, realtime.effectiveDelay(100))
        assertEquals(4000L, realtime.effectiveDelay(4000))
        // 기본 안전망 간격은 1초.
        val byDefault = RealtimeWatch(envOf(), watchers::watch)
        assertTrue(byDefault.start(dir.path) {})
        assertEquals(RealtimePolicy.DEFAULT_FALLBACK_MS, byDefault.effectiveDelay(100))
    }

    @Test
    fun onlyMessageDatabaseChangesAreCountedAndForwarded() {
        val watchers = FakeWatchers()
        val realtime = RealtimeWatch(envOf(), watchers::watch)
        var called = 0
        assertTrue(realtime.start(tempDir("realtime").path) { called++ })
        val watcher = watchers.created.single()
        assertEquals(0L, realtime.lastEventAtMs)

        watcher.onFile("KakaoTalk.db-shm")
        watcher.onFile("other.db")
        watcher.onFile(null)
        assertEquals(0, called)
        assertEquals(0L, realtime.events.get())
        assertEquals(0L, realtime.lastEventAtMs)

        val before = System.currentTimeMillis()
        watcher.onFile("KakaoTalk.db-wal")
        watcher.onFile("KakaoTalk.db")
        assertEquals(2, called)
        assertEquals(2L, realtime.events.get())
        assertTrue(realtime.lastEventAtMs >= before)
    }

    @Test
    fun aFailingCallbackDoesNotBreakTheWatch() {
        val watchers = FakeWatchers()
        val realtime = RealtimeWatch(envOf(), watchers::watch)
        assertTrue(realtime.start(tempDir("realtime").path) { throw IllegalStateException("scheduler is gone") })

        // inotify 스레드로 예외가 올라가면 감시가 죽는다 — 삼키고 계속 센다.
        watchers.created.single().onFile("KakaoTalk.db-wal")
        watchers.created.single().onFile("KakaoTalk.db-wal")

        assertEquals(2L, realtime.events.get())
        assertTrue(realtime.active)
    }

    @Test
    fun startingAgainReplacesTheWatch() {
        val watchers = FakeWatchers()
        val realtime = RealtimeWatch(envOf(), watchers::watch)
        val first = tempDir("realtime")
        val second = tempDir("realtime")

        assertTrue(realtime.start(first.path) {})
        assertTrue(realtime.start(second.path) {})

        assertEquals(listOf(first, second), watchers.created.map { it.dir })
        assertEquals(1, watchers.created[0].stops)
        assertEquals(0, watchers.created[1].stops)
        assertEquals(second.path, realtime.watchedDir)

        // 바꿔 걸다 실패하면 앞의 감시는 이미 풀렸으므로 폴링으로 돌아간다.
        assertFalse(realtime.start("/nonexistent/iris-ex-test") {})
        assertEquals(1, watchers.created[1].stops)
        assertFalse(realtime.active)
    }

    @Test
    fun stopReleasesTheWatchAndIsSafeToRepeat() {
        val watchers = FakeWatchers()
        val realtime = RealtimeWatch(envOf(), watchers::watch)

        realtime.stop() // 시작한 적이 없어도 괜찮다
        assertTrue(realtime.start(tempDir("realtime").path) {})
        realtime.stop()
        realtime.stop()

        assertEquals(1, watchers.created.single().stops)
        assertFalse(realtime.active)
        assertEquals("polling (watch failed)", realtime.mode())
        assertEquals(100L, realtime.effectiveDelay(100))
    }

    @Test
    fun stopSwallowsAWatcherThatFailsToStop() {
        val realtime = RealtimeWatch(envOf()) { _, _ -> DirWatcher { throw IllegalStateException("already closed") } }
        assertTrue(realtime.start(tempDir("realtime").path) {})

        realtime.stop()

        assertFalse(realtime.active)
    }

    // ── 파일 변경 뒤의 다시 확인 ─────────────────────────────────────────
    //
    // inotify 는 write() 직후에 오고 커밋은 그 뒤(fsync 뒤)에 보인다 — 한 번만 읽으면 놓친다 (docs/VERIFICATION.md).

    @Test
    fun aChangeIsCheckedAgainAfterTheWriteBecauseTheCommitLandsLater() {
        val watchers = FakeWatchers()
        val timer = FakeTimer()
        val realtime = RealtimeWatch(envOf(), watchers::watch, timer::schedule)
        var called = 0
        assertEquals(RealtimePolicy.DEFAULT_RECHECK_MS, realtime.recheckDelaysMs)
        assertTrue(realtime.start(tempDir("realtime").path) { called++ })

        watchers.created.single().onFile("KakaoTalk.db-wal")

        // 바로 한 번, 그리고 예약된 시점마다 한 번씩.
        assertEquals(1, called)
        assertEquals(RealtimePolicy.DEFAULT_RECHECK_MS, timer.scheduled.map { it.delayMs })
        timer.scheduled.forEach { it.task.run() }
        assertEquals(1 + RealtimePolicy.DEFAULT_RECHECK_MS.size, called)
        assertEquals(1L, realtime.events.get())
    }

    @Test
    fun aNewChangeReplacesTheChecksScheduledByTheOneBefore() {
        val watchers = FakeWatchers()
        val timer = FakeTimer()
        val realtime = RealtimeWatch(envOf("IRIS_REALTIME_RECHECK_MS" to "10,40"), watchers::watch, timer::schedule)
        assertTrue(realtime.start(tempDir("realtime").path) {})
        val watcher = watchers.created.single()

        watcher.onFile("KakaoTalk.db-wal")
        watcher.onFile("KakaoTalk.db-shm") // 보지 않는 파일은 예약을 건드리지 않는다
        assertEquals(listOf(10L, 40L), timer.scheduled.map { it.delayMs })
        assertEquals(0, timer.scheduled.count { it.cancelled })

        watcher.onFile("KakaoTalk.db-wal")
        assertEquals(listOf(10L, 40L, 10L, 40L), timer.scheduled.map { it.delayMs })
        assertEquals(listOf(true, true, false, false), timer.scheduled.map { it.cancelled })
    }

    @Test
    fun stopCancelsTheScheduledChecks() {
        val watchers = FakeWatchers()
        val timer = FakeTimer()
        val realtime = RealtimeWatch(envOf("IRIS_REALTIME_RECHECK_MS" to "10"), watchers::watch, timer::schedule)
        assertTrue(realtime.start(tempDir("realtime").path) {})
        watchers.created.single().onFile("KakaoTalk.db")

        realtime.stop()

        assertTrue(timer.scheduled.single().cancelled)
    }

    @Test
    fun aFailingRecheckDoesNotEscapeTheTimerThread() {
        val watchers = FakeWatchers()
        val timer = FakeTimer()
        val realtime = RealtimeWatch(envOf("IRIS_REALTIME_RECHECK_MS" to "10"), watchers::watch, timer::schedule)
        assertTrue(realtime.start(tempDir("realtime").path) { throw IllegalStateException("scheduler is gone") })
        watchers.created.single().onFile("KakaoTalk.db-wal")

        timer.scheduled.single().task.run() // 예외가 올라오면 이 테스트가 실패한다

        assertEquals(1L, realtime.events.get())
    }

    @Test
    fun recheckOffSchedulesNothing() {
        val watchers = FakeWatchers()
        val timer = FakeTimer()
        val realtime = RealtimeWatch(envOf("IRIS_REALTIME_RECHECK_MS" to "off"), watchers::watch, timer::schedule)
        var called = 0
        assertTrue(realtime.start(tempDir("realtime").path) { called++ })

        watchers.created.single().onFile("KakaoTalk.db-wal")

        assertEquals(1, called)
        assertTrue(realtime.recheckDelaysMs.isEmpty())
        assertTrue(timer.scheduled.isEmpty())
    }

    @Test
    fun recheckTimesComeFromACommaSeparatedList() {
        val byDefault = RealtimePolicy.DEFAULT_RECHECK_MS
        assertEquals(byDefault, RealtimePolicy.parseRecheckMs(null))
        assertEquals(emptyList<Long>(), RealtimePolicy.parseRecheckMs(" OFF "))
        assertEquals(listOf(1L, 5L, 20L), RealtimePolicy.parseRecheckMs(" 5, 1,20,5 "))
        assertEquals(listOf(RealtimePolicy.MAX_RECHECK_MS), RealtimePolicy.parseRecheckMs("10000"))
        // 하나라도 읽을 수 없거나 범위를 벗어나면 통째로 기본값.
        assertEquals(byDefault, RealtimePolicy.parseRecheckMs(""))
        assertEquals(byDefault, RealtimePolicy.parseRecheckMs("3,,4"))
        assertEquals(byDefault, RealtimePolicy.parseRecheckMs("3,soon"))
        assertEquals(byDefault, RealtimePolicy.parseRecheckMs("0"))
        assertEquals(byDefault, RealtimePolicy.parseRecheckMs("10001"))
        assertTrue(byDefault.isNotEmpty() && byDefault == byDefault.sorted())
    }

    @Test
    fun trailingChecksCancelWhatTheyScheduled() {
        val timer = FakeTimer()
        val checks = TrailingChecks(listOf(3, 9), timer::schedule)
        var ran = 0

        checks.cancel() // 예약한 적이 없어도 괜찮다
        checks.arm { ran++ }
        checks.cancel()
        checks.cancel()

        assertEquals(listOf(3L, 9L), timer.scheduled.map { it.delayMs })
        assertTrue(timer.scheduled.all { it.cancelled })
        assertEquals(0, ran)
    }

    @Test
    fun theRealTimerRunsLaterAndCanBeCancelled() {
        val timer = RecheckTimer()
        val ran = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)

        val far = timer(60_000, Runnable { cancelled.set(true) })
        far.run()
        timer(1, Runnable { ran.countDown() })

        assertTrue(ran.await(10, TimeUnit.SECONDS))
        assertFalse(cancelled.get())
    }

    // ── 실제 구현: android.os.FileObserver ────────────────────────────────
    //
    // 단위 테스트의 android.jar 는 구현이 빈 스텁이다(gradle/ex-coverage.gradle.kts 의 isReturnDefaultValues).
    // 여기서 확인하는 것은 우리 쪽 연결뿐이다 — 이벤트의 파일 이름이 그대로 넘어오는지, 마스크가 맞는지.
    // inotify 가 실제로 이벤트를 주는지는 기기·redroid 에서 확인한다 (docs/ROADMAP.md).

    @Test
    fun inotifyWatcherForwardsTheChangedFileName() {
        val seen = ArrayList<String?>()
        val watcher = InotifyWatcher(tempDir("realtime")) { seen += it }

        watcher.onEvent(FileObserver.MODIFY, "KakaoTalk.db-wal")
        watcher.onEvent(FileObserver.CLOSE_WRITE, null)
        watcher.stop()

        assertEquals(listOf("KakaoTalk.db-wal", null), seen)
    }

    @Test
    fun inotifyMaskCoversWritesAndNewFiles() {
        assertEquals(
            FileObserver.MODIFY or FileObserver.CLOSE_WRITE or FileObserver.CREATE or FileObserver.MOVED_TO,
            INOTIFY_MASK
        )
        // 읽기만 해도 오는 이벤트(ACCESS, OPEN)는 보지 않는다 — -shm 처럼 조회 때마다 폴링을 깨우게 된다.
        assertEquals(0, INOTIFY_MASK and (FileObserver.ACCESS or FileObserver.OPEN))
    }

    @Test
    fun theDaemonInstanceUsesTheProcessEnvironmentAndInotify() {
        assertEquals(RealtimePolicy.parseEnabled(System.getenv("IRIS_REALTIME")), Realtime.enabled)
        var called = 0
        try {
            assertEquals(Realtime.enabled, Realtime.start(tempDir("realtime").path) { called++ })
            assertEquals(Realtime.enabled, Realtime.active)
            assertEquals(0, called)
        } finally {
            Realtime.stop()
        }
        assertFalse(Realtime.active)
    }

    /** 예약을 기록만 하는 가짜 타이머 — 테스트가 [Scheduled.task] 를 직접 돌린다. */
    private class FakeTimer {
        class Scheduled(val delayMs: Long, val task: Runnable) {
            var cancelled = false
        }

        val scheduled = ArrayList<Scheduled>()

        fun schedule(delayMs: Long, task: Runnable): Runnable {
            val entry = Scheduled(delayMs, task)
            scheduled += entry
            return Runnable { entry.cancelled = true }
        }
    }

    /** 감시를 거는 대신 기록만 하는 가짜 — 테스트가 [Watch.onFile] 로 파일 변경을 흉내 낸다. */
    private class FakeWatchers {
        class Watch(val dir: File, val onFile: (String?) -> Unit) : DirWatcher {
            var stops = 0
            override fun stop() {
                stops++
            }
        }

        val created = ArrayList<Watch>()

        fun watch(dir: File, onFile: (String?) -> Unit): DirWatcher = Watch(dir, onFile).also { created += it }
    }
}
