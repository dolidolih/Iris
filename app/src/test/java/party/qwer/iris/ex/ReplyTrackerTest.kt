package party.qwer.iris.ex

import android.content.ComponentName
import android.database.Cursor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 움직일 수 있는 시계. */
internal class FakeClock(var now: Long = 1_800_000_000_000L) : () -> Long {
    override fun invoke(): Long = now
    fun advance(ms: Long) {
        now += ms
    }
}

internal const val BOT_ID = 9000000001L
internal const val CHAT = "18400000000000001"

/** 가짜 전송·가짜 DB 로 쓰는 추적기. 주기 타이머는 걸지 않는다 — 테스트가 [ReplyTracker.sweep] 을 부른다. */
internal fun testTracker(
    clock: () -> Long = FakeClock(),
    settings: ReplySettings = ReplySettings(),
    botId: () -> Long = { BOT_ID },
    decrypt: (Int, String, Long) -> String = { _, text, _ -> text },
    queue: Long = 0,
    schedule: (Runnable) -> Unit = {}
) = ReplyTracker(settings, clock, botId, decrypt, { queue }, schedule)

/** 봇이 보낸 `chat_logs` 행 (카카오톡이 전송 뒤 남기는 것). */
internal fun botRow(
    message: String,
    createdAtMs: Long,
    chat: String = CHAT,
    type: String = "1",
    v: String = """{"enc":0,"origin":"WRITE","isMine":true}""",
    user: String = BOT_ID.toString(),
    id: String = "3712345678901234567"
): (String) -> String? = mapOf(
    "chat_id" to chat,
    "user_id" to user,
    "type" to type,
    "created_at" to (createdAtMs / 1000).toString(),
    "v" to v,
    "message" to message,
    "id" to id
)::get

class ReplyTrackerTest {
    private val clock = FakeClock()

    /** `/reply` 로 받고, [send] 면 Replier 가 큐에서 꺼내 보내기 시작한 것까지. */
    private fun ReplyTracker.text(text: String, room: String = CHAT, send: Boolean = true): TrackedReply =
        begin("text", room, JsonPrimitive(text))!!.also {
            accepted(it)
            if (send) textAttempt(room.toLong(), text)
        }

    private fun ReplyTracker.media(type: String = "image", room: String = CHAT, send: Boolean = true): TrackedReply =
        begin(type, room, JsonPrimitive("aGVsbG8="))!!.also {
            accepted(it)
            if (send) mediaAttempt(room.toLong())
        }

    private fun ReplyTracker.state(entry: TrackedReply): String? = status(entry.id)?.state

    @Test
    fun acceptedButNeverDeliveredTimesOutAndDegradesTheTextPath() {
        // 운영 사례: "Enqueued" 로 답했지만 방에는 하나도 나가지 않음. 서비스는 받아들였고(ComponentName) 예외도 없다.
        val tracker = testTracker(clock)
        val sent = (1..3).map { n ->
            tracker.beforeSend()
            val entry = tracker.text("답장 $n")
            tracker.serviceResult(ComponentName("com.kakao.talk", "x"))
            entry
        }
        assertFalse(tracker.degraded())
        assertEquals(3, tracker.info().text.pending)

        clock.advance(9_999)
        assertEquals("pending", tracker.state(sent[0]))
        clock.advance(1)
        tracker.sweep()

        assertTrue(sent.all { tracker.state(it) == "timeout" })
        assertEquals("no matching message in the chat within 10s of sending", tracker.status(sent[0].id)!!.error)
        val info = tracker.info()
        assertEquals("degraded", info.text.status)
        assertEquals(3, info.text.consecutive_timeouts)
        assertEquals(3L, info.text.timeouts)
        assertEquals(0, info.text.pending)
        assertEquals(clock.now, info.text.last_error_at_ms)
        assertNull(info.text.last_delivered_at_ms)
        assertEquals("ok", info.media.status)
        assertTrue(tracker.degraded())

        // 경로가 되살아나면(확인된 전송 하나) 연속 수가 0 으로 돌아간다.
        val next = tracker.text("다시")
        tracker.observe(botRow("다시", clock.now))
        assertEquals("delivered", tracker.state(next))
        assertEquals("ok", tracker.info().text.status)
        assertEquals(0, tracker.info().text.consecutive_timeouts)
        assertFalse(tracker.degraded())
    }

    @Test
    fun theBotsOwnRowConfirmsDelivery() {
        val tracker = testTracker(clock)
        val sub = tracker.events.subscribe()
        val entry = tracker.begin("text", CHAT, JsonPrimitive("안녕하세요\r\n"))!!
        val response = tracker.accepted(entry)

        // upstream 응답 그대로에 ex_request_id 만 더한다.
        assertEquals(setOf("success", "message", "ex_request_id"), response.keys)
        assertEquals("true", response["success"]!!.jsonPrimitive.content)
        assertEquals("Enqueued", response["message"]!!.jsonPrimitive.content)
        assertEquals(entry.id, response["ex_request_id"]!!.jsonPrimitive.content)

        tracker.textAttempt(CHAT.toLong(), "안녕하세요\r\n")
        clock.advance(300)
        tracker.observe(botRow("안녕하세요", clock.now, id = "42"))

        val status = tracker.status(entry.id)!!
        assertEquals("delivered", status.state)
        assertEquals("42", status.log_id)
        assertEquals(clock.now - 300, status.attempted_at_ms)
        assertEquals(clock.now, status.resolved_at_ms)
        assertFalse(status.late)
        assertNull(status.error)
        assertEquals(ReplyState.DELIVERED, entry.state)
        assertEquals(clock.now, tracker.info().text.last_delivered_at_ms)
        assertEquals(1L, tracker.info().text.delivered)

        val event = Json.parseToJsonElement(sub.channel.tryReceive().getOrThrow()).jsonObject
        assertEquals("reply", event["ex_event"]!!.jsonPrimitive.content)
        assertEquals("delivered", event["reply"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        // 본문은 이벤트에도 응답에도 나가지 않는다.
        assertFalse(event.toString().contains("안녕하세요"))
    }

    @Test
    fun rowsThatAreNotTheReplyDoNotConfirmIt() {
        val tracker = testTracker(clock)
        val entry = tracker.text("확인할 답장")
        val now = clock.now
        val misses = listOf(
            botRow("확인할 답장", now, chat = "18400000000000002"),            // 다른 방
            botRow("확인할 답장", now - 2_000),                                 // 요청보다 먼저 생긴 행
            botRow("다른 답장", now),                                           // 다른 본문
            botRow("확인할 답장", now, v = """{"enc":0}""", user = "400000001"), // 다른 사람
            botRow("확인할 답장", now, v = """{"isMine":{}}""", user = "400000001"),
            botRow("확인할 답장", now, v = """{"isMine":false}""", user = "x")
        )
        for (row in misses) tracker.observe(row)
        assertEquals("pending", tracker.state(entry))

        // 1초 앞까지는 받아 준다 (created_at 은 초 단위).
        tracker.observe(botRow("확인할 답장", now - 1_000))
        assertEquals("delivered", tracker.state(entry))
    }

    @Test
    fun theBotIdAloneIsEnoughAndAnUnknownBotIdNeedsIsMine() {
        val known = testTracker(clock)
        val a = known.text("hello")
        known.observe(botRow("hello", clock.now, v = "not json"))
        assertEquals("delivered", known.state(a))

        val unknown = testTracker(clock, botId = { 0L })
        val b = unknown.text("hello")
        unknown.observe(botRow("hello", clock.now, v = "[]", user = "0"))
        assertEquals("pending", unknown.state(b))
        unknown.observe(botRow("hello", clock.now, v = """{"isMine":true}""", user = "0"))
        assertEquals("delivered", unknown.state(b))
    }

    @Test
    fun missingColumnsAreTolerated() {
        val tracker = testTracker(clock)
        val entry = tracker.text("")
        // created_at·message·user_id·type·v 가 없는 행: 새 행으로 보고, 본문은 빈 문자열.
        tracker.observe(mapOf("chat_id" to CHAT, "v" to """{"isMine":true}""")::get)
        assertEquals("delivered", tracker.state(entry))
        assertNull(tracker.status(entry.id)!!.log_id)
    }

    @Test
    fun longMessagesMatchByPrefix() {
        val long = "가".repeat(300)
        assertTrue(TextPrint.of(long).matches("가".repeat(150)))           // 앞부분만 저장된 긴 메시지
        assertFalse(TextPrint.of(long).matches("가".repeat(50)))           // 너무 짧은 앞부분은 믿지 않는다
        assertFalse(TextPrint.of(long).matches("나".repeat(150)))
        assertFalse(TextPrint.of("가".repeat(120)).matches("가".repeat(150))) // 보낸 것보다 긴 행
        assertFalse(TextPrint.of("abc").matches("abd"))
        assertTrue(TextPrint.of(" a\r\nb ").matches("a\nb"))
        assertTrue(TextPrint.of("x").sameAs(TextPrint.of("x\n")))
        assertFalse(TextPrint.of("x").sameAs(TextPrint.of("y")))
        assertEquals(3, TextPrint.of(" abc ").length)
    }

    @Test
    fun aTimedOutReplyThatArrivesLateBecomesDeliveredAndLate() {
        val tracker = testTracker(clock)
        val entry = tracker.text("늦게")
        clock.advance(10_000)
        tracker.sweep()
        assertEquals("timeout", tracker.state(entry))
        assertEquals(1, tracker.info().text.consecutive_timeouts)

        clock.advance(5_000)
        tracker.observe(botRow("늦게", clock.now))
        val status = tracker.status(entry.id)!!
        assertEquals("delivered", status.state)
        assertTrue(status.late)
        assertEquals(0, tracker.info().text.consecutive_timeouts)
    }

    @Test
    fun aReplyThatNeverLeavesTheQueueTimesOutOnTheQueueClock() {
        val tracker = testTracker(clock, ReplySettings(confirmMs = 10_000, queueTimeoutMs = 60_000))
        val entry = tracker.text("큐에 갇힘", send = false)
        // 보내기 전에는 같은 내용의 행이 생겨도 확인하지 않는다 (예: 봇 계정으로 직접 보낸 같은 말).
        tracker.observe(botRow("큐에 갇힘", clock.now))
        clock.advance(10_000)
        tracker.sweep()
        assertEquals("pending", tracker.state(entry))
        clock.advance(50_000)
        assertEquals("timeout", tracker.state(entry))
        assertEquals("not sent within 60s (send queue stuck?)", tracker.status(entry.id)!!.error)
        assertEquals(1, tracker.info().text.consecutive_timeouts)

        // 큐가 풀려 늦게라도 나가면 그 요청에 묶이고, 도착하면 delivered + late.
        val newer = tracker.text("큐에 갇힘", send = false)
        tracker.textAttempt(CHAT.toLong(), "큐에 갇힘")
        assertEquals(clock.now, tracker.status(entry.id)!!.attempted_at_ms)
        assertNull(tracker.status(newer.id)!!.attempted_at_ms)
        tracker.observe(botRow("큐에 갇힘", clock.now))
        assertEquals("delivered", tracker.state(entry))
        assertTrue(tracker.status(entry.id)!!.late)
        assertEquals("pending", tracker.state(newer))
    }

    @Test
    fun mediaRepliesMatchANewBotMediaRow() {
        val tracker = testTracker(clock)
        val photo = tracker.media("image")
        tracker.observe(botRow("", clock.now, type = "1"))           // 사진 요청에 텍스트 행
        tracker.observe(botRow("", clock.now, type = "3"))           // 사진 요청에 동영상 행
        assertEquals("pending", tracker.state(photo))
        tracker.observe(botRow("", clock.now, type = "16386"))       // 오픈채팅의 사진 (2 + 16384)
        assertEquals("delivered", tracker.state(photo))
        assertEquals(1L, tracker.info().media.delivered)

        val file = tracker.media("file")
        tracker.observe(botRow("", clock.now, type = "1"))
        assertEquals("pending", tracker.state(file))
        tracker.observe(botRow("", clock.now, type = "6"))
        assertEquals("delivered", tracker.state(file))

        // 사진 묶음도 사진이다.
        val many = tracker.media("image_multiple")
        tracker.observe(botRow("", clock.now, type = "27"))
        assertEquals("delivered", tracker.state(many))
        assertEquals("ok", tracker.info().media.status)
    }

    @Test
    fun startServiceRefusalsAreFailures() {
        assertEquals("startService returned null (service not found or disabled)", StartServiceCheck.refusal(null))
        assertNull(StartServiceCheck.refusal("something else"))
        // 단위 테스트의 android.jar 스텁은 packageName 으로 null 을 준다 — 받아들인 것으로 본다.
        assertNull(StartServiceCheck.refusal(ComponentName("com.kakao.talk", "svc")))
        assertEquals("startService refused \"!\" (no permission to start svc)", StartServiceCheck.refusal("!", "svc"))
        assertEquals("startService refused \"!!\" (unable to start svc)", StartServiceCheck.refusal("!!", "svc"))
        assertEquals("startService refused \"?\" (not allowed to start svc)", StartServiceCheck.refusal("?", "svc"))
        assertNull(StartServiceCheck.refusal("com.kakao.talk", "svc"))
        assertNull(StartServiceCheck.refusal(null, null))

        val tracker = testTracker(clock, ReplySettings(degradedAfter = 2))
        val entry = tracker.text("거절될 답장", send = false)
        tracker.beforeSend()
        tracker.textAttempt(CHAT.toLong(), "거절될 답장")
        tracker.serviceResult(null)
        val status = tracker.status(entry.id)!!
        assertEquals("failed", status.state)
        assertEquals("startService returned null (service not found or disabled)", status.error)
        assertEquals(1, tracker.info().text.consecutive_failures)
        assertEquals("ok", tracker.info().text.status)

        // 추적하지 않는 전송이 거절돼도 경로에는 센다. 두 번째 연속 실패 → degraded.
        tracker.serviceResult(null)
        val info = tracker.info()
        assertEquals(2L, info.text.failures)
        assertEquals("degraded", info.text.status)
        assertTrue(tracker.degraded())
        // 거절된 요청은 그 뒤에 같은 내용의 행이 생겨도 바뀌지 않는다.
        tracker.observe(botRow("거절될 답장", clock.now))
        assertEquals("failed", tracker.state(entry))
    }

    @Test
    fun exceptionsFromTheSenderAreAttributedToTheSendInProgress() {
        val tracker = testTracker(clock)
        val photo = tracker.media("image", send = false)
        tracker.beforeSend()
        tracker.mediaAttempt(CHAT.toLong())
        tracker.sendFailed(IOException("image dir not writable"))
        assertEquals("failed", tracker.state(photo))
        assertEquals("IOException: image dir not writable", tracker.status(photo.id)!!.error)
        assertEquals(1L, tracker.info().media.failures)
        assertEquals("IOException: image dir not writable", tracker.info().media.last_error)

        // 전송이 시작되기 전(예: base64 해석)에 난 예외는 어느 경로인지 모른다.
        tracker.beforeSend()
        tracker.sendFailed(IllegalArgumentException("bad base-64"))
        val info = tracker.info()
        assertEquals(1L, info.unattributed_failures)
        assertEquals("IllegalArgumentException: bad base-64", info.last_unattributed_error)
        assertEquals(1L, info.media.failures)

        // 추적하지 않는 방으로 보내다 난 예외도 그 경로의 실패다. 다른 방의 대기 요청에는 묶이지 않는다.
        val elsewhere = tracker.media("image", send = false)
        tracker.beforeSend()
        tracker.mediaAttempt(555L)
        assertNull(tracker.status(elsewhere.id)!!.attempted_at_ms)
        tracker.sendFailed(IllegalStateException("startActivity unavailable"))
        assertEquals(2L, tracker.info().media.failures)
        assertEquals("pending", tracker.state(elsewhere))
    }

    @Test
    fun attemptsBindToTheOldestMatchingPendingRequest() {
        val tracker = testTracker(clock)
        val media = tracker.media("image", send = false)
        val failed = tracker.text("같은 말")
        tracker.serviceResult(null)                          // failed 가 됨
        val badRoom = tracker.text("같은 말", room = "0", send = false)   // 바로 failed, 보내지 않음
        val first = tracker.text("같은 말", send = false)
        val second = tracker.text("같은 말", send = false)
        val other = tracker.text("같은 말", room = "18400000000000009", send = false)
        val notAccepted = tracker.begin("text", CHAT, JsonPrimitive("같은 말"))!!

        clock.advance(1_000)
        tracker.textAttempt(CHAT.toLong(), "같은 말")
        clock.advance(1_000)
        tracker.textAttempt(CHAT.toLong(), "같은 말")
        clock.advance(1_000)
        tracker.textAttempt(CHAT.toLong(), "다른 말")

        assertEquals(clock.now - 2_000, tracker.status(first.id)!!.attempted_at_ms)
        assertEquals(clock.now - 1_000, tracker.status(second.id)!!.attempted_at_ms)
        assertNull(tracker.status(other.id)!!.attempted_at_ms)
        assertNull(tracker.status(media.id)!!.attempted_at_ms)
        assertEquals("failed", tracker.state(failed))
        assertNull(tracker.status(badRoom.id)!!.attempted_at_ms)
        assertNull(tracker.status(notAccepted.id))
        // 받아들이지 않은 채 남은 요청(형식 오류로 거절)은 RACE_MS 가 지나면 전송에 묶이지 않는다.
        tracker.textAttempt(CHAT.toLong(), "같은 말")
        tracker.accepted(notAccepted)
        assertNull(tracker.status(notAccepted.id)!!.attempted_at_ms)

        // 받아들이기 직전에 전송이 먼저 시작되는 경합은 묶인다. 받아들인 요청이 있으면 그쪽이 먼저다.
        val racing = tracker.begin("text", CHAT, JsonPrimitive("경합"))!!
        tracker.textAttempt(CHAT.toLong(), "경합")
        tracker.observe(botRow("경합", clock.now))
        tracker.accepted(racing)
        assertEquals("delivered", tracker.state(racing))
        val stale = tracker.begin("text", CHAT, JsonPrimitive("순서"))!!
        val accepted = tracker.text("순서", send = false)
        tracker.textAttempt(CHAT.toLong(), "순서")
        assertEquals(clock.now, tracker.status(accepted.id)!!.attempted_at_ms)
        tracker.accepted(stale)
        assertNull(tracker.status(stale.id)!!.attempted_at_ms)
    }

    @Test
    fun aRoomThatIsNotAChatIdFailsAtOnceWithoutTouchingHealth() {
        val tracker = testTracker(clock)
        val sub = tracker.events.subscribe()
        val entry = tracker.text("x", room = "not-a-number", send = false)
        assertEquals("failed", tracker.state(entry))
        assertEquals("room is not a numeric chat id — not sent", tracker.status(entry.id)!!.error)
        assertEquals(0L, tracker.info().text.failures)
        assertTrue(sub.channel.tryReceive().isSuccess)
        assertEquals("failed", tracker.state(tracker.text("x", room = "0", send = false)))
    }

    @Test
    fun unknownTypesAndBrokenTrackingStillAnswerLikeUpstream() {
        val tracker = testTracker(clock)
        assertNull(tracker.begin("sticker", CHAT, JsonPrimitive("x")))
        assertEquals(
            JsonObject(mapOf("success" to JsonPrimitive(true), "message" to JsonPrimitive("Enqueued"))),
            tracker.accepted(null)
        )
        // 텍스트인데 data 가 문자열이 아니면 upstream 이 오류로 답한다 — 항목은 받아들여지지 않은 채 남는다.
        assertNotNull(tracker.begin("text", CHAT, JsonObject(emptyMap())))

        val broken = testTracker(clock = { error("clock broke") })
        assertNull(broken.begin("text", CHAT, JsonPrimitive("x")))
    }

    @Test
    fun everyUpstreamReplyTypeHasAPath() {
        assertEquals(SendPath.TEXT, ReplyTracker.pathOf("text"))
        for (type in listOf("image", "image_multiple", "media", "video", "audio", "file")) {
            assertEquals(type, SendPath.MEDIA, ReplyTracker.pathOf(type))
        }
        assertNull(ReplyTracker.pathOf("unknown"))
        assertEquals(listOf("text", "media"), SendPath.values().map { it.key })
        assertEquals(
            listOf("pending", "delivered", "timeout", "failed"),
            ReplyState.values().map { it.wire }
        )
    }

    @Test
    fun memoryIsBoundedByCountAndAge() {
        val tracker = testTracker(clock, ReplySettings(capacity = 2, retainMs = 60_000))
        val a = tracker.text("a")
        val b = tracker.text("b")
        val c = tracker.text("c")
        assertNull(tracker.status(a.id))
        assertNotNull(tracker.status(b.id))
        assertNotNull(tracker.status(c.id))

        val aged = testTracker(clock, ReplySettings(confirmMs = 1_000, queueTimeoutMs = 1_000, retainMs = 60_000))
        val done = aged.text("done")
        val dropped = aged.begin("image", CHAT, JsonPrimitive("x"))!!   // 형식 오류로 거절된 요청
        aged.observe(botRow("done", clock.now))
        val waiting = aged.text("waiting", send = false)
        clock.advance(59_999)
        aged.sweep()
        assertEquals("delivered", aged.state(done))
        assertEquals("timeout", aged.state(waiting))
        clock.advance(1)
        assertNull(aged.status(done.id))
        assertNull(aged.status(dropped.id))
        assertNotNull(aged.status(waiting.id))   // timeout 은 그때부터 retainMs 동안 남는다 (늦은 도착)
        clock.advance(59_998)
        assertNotNull(aged.status(waiting.id))
        clock.advance(1)
        assertNull(aged.status(waiting.id))
        assertNull(aged.status("no-such-id"))
    }

    @Test
    fun pendingCountsOnlyAcceptedUnresolvedRequestsOfThatPath() {
        val tracker = testTracker(clock, queue = 4)
        tracker.begin("text", CHAT, JsonPrimitive("not accepted"))
        tracker.text("one")
        tracker.text("two")
        tracker.media("video")
        val done = tracker.text("three")
        tracker.observe(botRow("three", clock.now))
        assertEquals("delivered", tracker.state(done))

        val info = tracker.info()
        assertEquals(2, info.text.pending)
        assertEquals(1, info.media.pending)
        assertEquals(4L, info.queue_length)
        assertEquals(10_000L, info.confirm_timeout_ms)
        assertEquals(60_000L, info.queue_timeout_ms)
        assertEquals(3, info.degraded_after)
        assertEquals(0L, info.unattributed_failures)
        assertNull(info.last_unattributed_error)
    }

    @Test
    fun theDatabaseWatchIsNeverStoppedByTheTracker() {
        val tracker = testTracker(clock, botId = { error("config unreadable") })
        val entry = tracker.text("x")
        tracker.observe(botRow("x", clock.now))     // 예외를 삼키고 넘어간다
        assertEquals("pending", tracker.state(entry))

        // 기다리는 요청이 없으면 행을 읽지도 않는다.
        var reads = 0
        testTracker(clock).observe { reads++; null }
        assertEquals(0, reads)
    }

    @Test
    fun rowsAreReadThroughTheObserversCursor() {
        val values = mapOf("chat_id" to CHAT, "v" to """{"enc":31,"isMine":true}""", "message" to "ENC", "user_id" to "5")
        val columns = arrayOf("_id", "chat_id", "v", "message", "user_id")
        val cursor = Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
            if (method.name == "getString") values[columns[args[0] as Int]] else null
        } as Cursor
        var decrypted: Triple<Int, String, Long>? = null
        val tracker = testTracker(clock, decrypt = { enc, text, user ->
            decrypted = Triple(enc, text, user)
            "보낸 말"
        })
        val entry = tracker.text("보낸 말")
        tracker.observe(cursor, columns)
        assertEquals("delivered", tracker.state(entry))
        assertEquals(Triple(31, "ENC", 5L), decrypted)
    }

    @Test
    fun undecryptableRowsDoNotMatch() {
        val tracker = testTracker(clock, decrypt = { _, _, _ -> error("bad key") })
        val entry = tracker.text("x")
        tracker.observe(botRow("x", clock.now))
        assertEquals("pending", tracker.state(entry))
    }

    @Test
    fun rowParsingHelpers() {
        assertEquals(7L, ObservedRow.number("7", 0))
        assertEquals(3L, ObservedRow.number("x", 3))
        assertEquals(3L, ObservedRow.number(null, 3))
        assertEquals(JsonObject(emptyMap()), ObservedRow.objectOf(null))
        assertEquals(JsonObject(emptyMap()), ObservedRow.objectOf("[1]"))
        assertEquals(JsonObject(emptyMap()), ObservedRow.objectOf("{"))
        assertEquals(JsonPrimitive(1), ObservedRow.objectOf("""{"a":1}""")["a"])
        assertEquals(setOf(2, 11, 18, 27), ObservedRow.IMAGE_TYPES)
    }

    @Test
    fun settingsComeFromTheEnvironment() {
        val defaults = ReplySettings.from(envOf())
        assertEquals(10_000L, defaults.confirmMs)
        assertEquals(60_000L, defaults.queueTimeoutMs)
        assertEquals(3, defaults.degradedAfter)
        assertEquals(1000, defaults.capacity)
        assertEquals(600_000L, defaults.retainMs)

        val custom = ReplySettings.from(
            envOf("IRIS_REPLY_CONFIRM_S" to " 5 ", "IRIS_REPLY_QUEUE_TIMEOUT_S" to "120", "IRIS_REPLY_DEGRADED_AFTER" to "1")
        )
        assertEquals(5_000L, custom.confirmMs)
        assertEquals(120_000L, custom.queueTimeoutMs)
        assertEquals(1, custom.degradedAfter)

        for (bad in listOf("0", "-1", "x", "", "86401")) {
            assertEquals(bad, 10L, ReplySettings.positive(bad, 10))
        }
        assertEquals(86_400L, ReplySettings.positive("86400", 10))
    }

    @Test
    fun theScheduledSweepTimesRepliesOutWithoutAnyRequest() {
        var task: Runnable? = null
        val tracker = testTracker(clock, schedule = { task = it })
        tracker.text("x")
        val entry = tracker.text("y")
        clock.advance(10_000)
        task!!.run()
        assertEquals(ReplyState.TIMEOUT, entry.state)
    }

    @Test
    fun sweepTimerRunsTheTaskRepeatedly() {
        val ticks = CountDownLatch(2)
        SweepTimer(5).invoke(Runnable { ticks.countDown() })
        assertTrue(ticks.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun responseShapesRoundTripAndOptionalFieldsMayBeAbsent() {
        val status = ReplyStatus(id = "r1", type = "text", room = CHAT, state = "pending", requested_at_ms = 1)
        assertEquals(
            """{"id":"r1","type":"text","room":"$CHAT","state":"pending","requested_at_ms":1}""",
            Json.encodeToString(ReplyStatus.serializer(), status)
        )
        assertEquals(status, Json.decodeFromString(ReplyStatus.serializer(), Json.encodeToString(ReplyStatus.serializer(), status)))
        assertFalse(status.late)

        val path = ExSendPathInfo(
            status = "ok", pending = 0, consecutive_timeouts = 0, consecutive_failures = 0,
            delivered = 0, timeouts = 0, failures = 0
        )
        assertNull(path.last_error)
        val send = ExSendInfo(
            confirm_timeout_ms = 10_000, queue_timeout_ms = 60_000, degraded_after = 3, queue_length = 0,
            text = path, media = path, unattributed_failures = 0
        )
        assertEquals(send, testTracker(clock).info())
        assertEquals(send, Json.decodeFromString(ExSendInfo.serializer(), Json.encodeToString(ExSendInfo.serializer(), send)))
        assertEquals(
            ReplyEvent("reply", status),
            Json.decodeFromString(ReplyEvent.serializer(), """{"ex_event":"reply","reply":{"id":"r1","type":"text","room":"$CHAT","state":"pending","requested_at_ms":1}}""")
        )
    }

    @Test
    fun onlySentOpenRequestsAreConfirmedByARow() {
        val tracker = testTracker(clock)
        val done = tracker.text("하나")
        tracker.observe(botRow("하나", clock.now))
        assertEquals("delivered", tracker.state(done))
        val unsent = tracker.text("둘", send = false)
        val sent = tracker.text("셋")
        tracker.observe(botRow("둘", clock.now))
        tracker.observe(botRow("셋", clock.now))
        assertEquals("pending", tracker.state(unsent))
        assertEquals("delivered", tracker.state(sent))
        // 이미 확인된 요청은 같은 행이 또 와도 다시 세지 않는다.
        tracker.observe(botRow("하나", clock.now))
        assertEquals(2L, tracker.info().text.delivered)
    }

    @Test
    fun stoppingTheSenderIsNotASendFailure() {
        val tracker = testTracker(clock)
        val entry = tracker.text("x")
        // 전송 뒤의 간격(delay)에서 취소됨 — Replier.stop()/restart
        tracker.sendFailed(CancellationException("sender stopped"))
        assertEquals("pending", tracker.state(entry))
        assertEquals(0L, tracker.info().text.failures)
        assertEquals(0L, tracker.info().unattributed_failures)

        // 이미 확인된 요청은 그 뒤의 예외로 failed 가 되지 않는다.
        tracker.observe(botRow("x", clock.now))
        tracker.sendFailed(IOException("late"))
        assertEquals("delivered", tracker.state(entry))
    }
}
