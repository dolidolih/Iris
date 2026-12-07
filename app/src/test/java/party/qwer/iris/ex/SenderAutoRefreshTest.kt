package party.qwer.iris.ex

import android.content.ComponentName
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SenderAutoRefreshTest {
    private val clock = FakeClock()

    // ── ReplyTracker 가 언제 알리는가 ──

    private fun trackerWith(seen: MutableList<ReplyState>, settings: ReplySettings = ReplySettings()) =
        ReplyTracker(settings, clock, { BOT_ID }, { _, text, _ -> text }, { 0 }, {}, { seen.add(it) })

    private fun ReplyTracker.sendText(text: String, room: String = CHAT): TrackedReply =
        begin("text", room, JsonPrimitive(text))!!.also {
            accepted(it)
            beforeSend()
            textAttempt(room.toLong(), text)
        }

    @Test
    fun aSentTextThatIsNeverConfirmedReportsTimeout() {
        val seen = mutableListOf<ReplyState>()
        val tracker = trackerWith(seen)
        val entry = tracker.sendText("확인 안 될 답장")
        tracker.serviceResult(ComponentName("com.kakao.talk", "svc")) // 서비스는 받아들임
        clock.advance(10_000)
        tracker.sweep()
        assertEquals("timeout", tracker.status(entry.id)!!.state)
        assertEquals(listOf(ReplyState.TIMEOUT), seen)
        // 다시 sweep 해도 같은 요청으로 또 알리지 않는다
        tracker.sweep()
        assertEquals(1, seen.size)
    }

    @Test
    fun aRefusedOrThrowingTextSendReportsFailed() {
        val seen = mutableListOf<ReplyState>()
        val tracker = trackerWith(seen)
        tracker.sendText("거절될 답장")
        tracker.serviceResult(null)
        tracker.sendText("예외 날 답장")
        tracker.sendFailed(IOException("binder"))
        assertEquals(listOf(ReplyState.FAILED, ReplyState.FAILED), seen)
    }

    @Test
    fun deliveredTextQueueTimeoutsMediaAndBadRoomsDoNotReport() {
        val seen = mutableListOf<ReplyState>()
        val tracker = trackerWith(seen)
        // 확인된 텍스트
        tracker.sendText("나간 답장")
        tracker.observe(botRow("나간 답장", clock.now))
        // 큐에서 나가지 못한 텍스트 — 보내지 않았으니 답장에 쓰는 값과 상관없다
        val queued = tracker.begin("text", CHAT, JsonPrimitive("큐에 남은 답장"))!!
        tracker.accepted(queued)
        // 숫자가 아닌 방 — 요청이 잘못됐다
        tracker.accepted(tracker.begin("text", "not-a-room", JsonPrimitive("x")))
        // 미디어 실패·timeout
        val media = tracker.begin("image", CHAT, JsonPrimitive("aGVsbG8="))!!
        tracker.accepted(media)
        tracker.beforeSend()
        tracker.mediaAttempt(CHAT.toLong())
        tracker.sendFailed(IOException("image dir not writable"))
        tracker.accepted(tracker.begin("image", CHAT, JsonPrimitive("aGVsbG8=")))
        tracker.mediaAttempt(CHAT.toLong())
        clock.advance(60_000)
        tracker.sweep()
        assertEquals("timeout", tracker.status(queued.id)!!.state)
        assertEquals("failed", tracker.status(media.id)!!.state)
        assertEquals(emptyList<ReplyState>(), seen)
    }

    @Test
    fun aFailingCallbackDoesNotBreakTracking() {
        val err = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured, true))
        try {
            val tracker = ReplyTracker(ReplySettings(), clock, { BOT_ID }, { _, t, _ -> t }, { 0 }, {}) {
                throw IllegalStateException("boom")
            }
            val entry = tracker.sendText("답장")
            tracker.serviceResult(null)
            assertEquals("failed", tracker.status(entry.id)!!.state)
            assertEquals(1L, tracker.info().text.failures)
        } finally {
            System.setErr(err)
        }
        assertTrue(captured.toString().contains("Replies: unconfirmed-text callback failed (IllegalStateException)"))
    }

    // ── AutoRefresher: 30초에 한 번 ──

    private val logs = mutableListOf<String>()
    private val reasons = mutableListOf<String>()
    private fun refresher(refresh: (String) -> Unit = { reasons.add(it) }) =
        AutoRefresher(refresh, { it.run() }, clock, { logs.add(it) })

    @Test
    fun refreshesAtMostOncePerThirtySeconds() {
        val auto = refresher()
        assertEquals(30_000L, auto.minIntervalMs)
        val first = clock.now
        assertTrue(auto.onTextUnconfirmed(ReplyState.TIMEOUT))
        clock.advance(29_999)
        assertFalse(auto.onTextUnconfirmed(ReplyState.FAILED))
        assertFalse(auto.onTextUnconfirmed(ReplyState.TIMEOUT))
        assertEquals(listOf("reply:timeout"), reasons)

        var info = auto.info()
        assertEquals(1L, info.triggered)
        assertEquals(first, info.last_at_ms)
        assertEquals("reply:timeout", info.last_reason)
        assertEquals(2L, info.skipped)
        assertEquals(clock.now, info.last_skipped_at_ms)

        clock.advance(1)
        assertTrue(auto.onTextUnconfirmed(ReplyState.FAILED))
        assertEquals(listOf("reply:timeout", "reply:failed"), reasons)
        info = auto.info()
        assertEquals(2L, info.triggered)
        assertEquals("reply:failed", info.last_reason)
        assertEquals(0L, info.failures)
        assertNull(info.last_error)
        assertEquals(
            "SenderAutoRefresh: text reply failed — refreshing sender state (reply:failed, skipped so far 2)",
            logs.last()
        )
    }

    @Test
    fun aClockThatWentBackwardsDoesNotBlockRefreshes() {
        val auto = refresher()
        assertTrue(auto.onTextUnconfirmed(ReplyState.TIMEOUT))
        clock.advance(-3_600_000)
        assertTrue(auto.onTextUnconfirmed(ReplyState.TIMEOUT))
        assertEquals(2, reasons.size)
    }

    @Test
    fun aFailedRefreshIsRecordedAndLogged() {
        val auto = refresher { throw IOException("db closed") }
        assertTrue(auto.onTextUnconfirmed(ReplyState.TIMEOUT))
        val info = auto.info()
        assertEquals(1L, info.failures)
        assertEquals("java.io.IOException: db closed", info.last_error)
        assertEquals("SenderAutoRefresh: refresh (reply:timeout) failed: java.io.IOException: db closed", logs.last())
    }

    @Test
    fun startRegistersTheInfoSection() {
        val auto = refresher()
        auto.onTextUnconfirmed(ReplyState.TIMEOUT)
        auto.start()
        val section = ExInfoSections.snapshot().getValue(AutoRefresher.SECTION).jsonObject
        assertEquals("reply:timeout", section.getValue("last_reason").jsonPrimitive.content)
        assertEquals(clock.now.toString(), section.getValue("last_at_ms").jsonPrimitive.content)
        assertEquals("30000", section.getValue("min_interval_ms").jsonPrimitive.content)
        ExInfoSections.unregister(AutoRefresher.SECTION)
    }

    // ── 데몬의 기본 연결 ──

    @Test
    fun runDetachedRunsOnADaemonThread() {
        val latch = CountDownLatch(1)
        var daemon = false
        var name = ""
        runDetached {
            daemon = Thread.currentThread().isDaemon
            name = Thread.currentThread().name
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertTrue(daemon)
        assertEquals("Iris-EX-SenderRefresh", name)
    }

    /**
     * Replies → SenderAutoRefresh → SenderState 싱글턴. 같은 JVM 의 다른 테스트가 30초 안에 먼저 다시 읽게 했을 수
     * 있으므로 "건너뜀"도 받는다 — 그때도 한 번은 세어져야 한다.
     */
    @Test
    fun anUnconfirmedTextReplyRefreshesTheSenderSingleton() {
        val refreshed = CountDownLatch(1)
        SenderState.addRefreshListener { if (it == "reply:failed") refreshed.countDown() }
        val before = SenderAutoRefresh.info()
        val entry = Replies.begin("text", "777000222", JsonPrimitive("auto refresh check"))!!
        Replies.accepted(entry)
        Replies.beforeSend()
        Replies.textAttempt(777000222L, "auto refresh check")
        Replies.serviceResult(null)
        assertEquals("failed", Replies.status(entry.id)!!.state)
        val after = SenderAutoRefresh.info()
        assertEquals(before.triggered + before.skipped + 1, after.triggered + after.skipped)
        if (after.triggered > before.triggered) {
            assertEquals("reply:failed", after.last_reason)
            assertTrue(refreshed.await(5, TimeUnit.SECONDS))
            assertEquals("reply:failed", SenderState.info().last_refresh_reason)
        }
    }
}
