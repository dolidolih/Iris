package party.qwer.iris.ex

import android.content.ComponentName
import android.database.Cursor
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.util.getOrFail
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.send
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import party.qwer.iris.Configurable
import party.qwer.iris.KakaoDecrypt
import party.qwer.iris.KakaoMessageType
import party.qwer.iris.Replier
import party.qwer.iris.WsFanout
import party.qwer.iris.model.CommonErrorResponse
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Replies — `/reply` 가 실제로 방에 들어갔는지 확인한다.
 *
 * upstream 의 `/reply` 는 큐에 넣자마자 `"Enqueued"` 로 답하고, 보내다 생긴 예외는 stderr 에 찍고 버린다.
 * 안드로이드가 알림 답장 서비스를 거절해도(`startService` 가 `null`·`"!"`·`"!!"`·`"?"` 를 돌려줌) 예외가 나지
 * 않는다. 그래서 "받았다고 답했는데 방에는 안 나간" 상태가 몇 시간씩 이어져도 알 수 없었다.
 *
 * 카카오톡은 보낸 메시지를 자기 DB 에 봇 자신의 행으로 남긴다. 요청마다 ID 를 주고, DB 감시가 읽는 새 행
 * 가운데 같은 방·같은 내용의 봇 행이 [ReplySettings.confirmMs] 안에 생기면 `delivered`, 생기지 않으면
 * `timeout`, 보내다 예외가 났거나 서비스가 거절했으면 `failed` 로 적는다. 경로(텍스트·미디어)마다 연속 실패를
 * 세어 [ReplySettings.degradedAfter] 번이 넘으면 `degraded` 로 보여 준다.
 * 보낸 텍스트가 `timeout`·`failed` 로 끝나면 [SenderAutoRefresh] 가 답장에 쓰는 값을 다시 읽게 한다.
 *
 * upstream 파일에는 호출 한 줄씩만 있다 (docs/UPSTREAM.md 의 연결 지점 표):
 *  - `IrisServer` `/reply`: [begin] · [accepted]
 *  - `Replier` 전송 루프: [beforeSend] · [sendFailed], 텍스트·미디어 전송 시작: [textAttempt] · [mediaAttempt]
 *  - `AndroidHiddenApi` `startService` 결과: [serviceResult]
 *  - `ObserverHelper.checkChange` 의 새 행(브로드캐스트 필터 앞): [observe]
 *
 * 데몬이 쓰는 하나뿐인 인스턴스다. 동작은 전부 [ReplyTracker] 에 있다.
 */
object Replies : ReplyTracker(
    settings = ReplySettings.from(System::getenv),
    clock = System::currentTimeMillis,
    botId = { Configurable.botId },
    decrypt = { enc, text, userId -> KakaoDecrypt.decrypt(enc, text, userId) },
    queueLength = { Replier.pendingCount },
    schedule = SweepTimer(1000),
    // 람다 안에서 찾는다 — 묶인 참조는 초기화 순서에 따라 null 을 붙잡는다.
    onTextUnconfirmed = { SenderAutoRefresh.onTextUnconfirmed(it) }
)

/** 확인 시간·판정 기준. 환경변수는 [from] 이 읽는다. */
class ReplySettings(
    /** 전송을 시작한 뒤 봇 행이 생기기를 기다리는 시간 (`IRIS_REPLY_CONFIRM_S`, 기본 10초). */
    val confirmMs: Long = 10_000,
    /** 큐에서 전송이 시작되기를 기다리는 시간 (`IRIS_REPLY_QUEUE_TIMEOUT_S`, 기본 60초). */
    val queueTimeoutMs: Long = 60_000,
    /** 경로가 `degraded` 가 되는 연속 timeout·failed 수 (`IRIS_REPLY_DEGRADED_AFTER`, 기본 3). */
    val degradedAfter: Int = 3,
    /** 기억하는 요청 수의 상한. 넘으면 오래된 것부터 잊는다. */
    val capacity: Int = 1000,
    /** 결과가 난 요청을 조회할 수 있게 남겨 두는 시간 (10분). */
    val retainMs: Long = 600_000
) {
    companion object {
        fun from(env: (String) -> String?) = ReplySettings(
            confirmMs = positive(env("IRIS_REPLY_CONFIRM_S"), 10) * 1000,
            queueTimeoutMs = positive(env("IRIS_REPLY_QUEUE_TIMEOUT_S"), 60) * 1000,
            degradedAfter = positive(env("IRIS_REPLY_DEGRADED_AFTER"), 3).toInt()
        )

        /** 1 이상의 정수. 비었거나 숫자가 아니거나 0 이하이면 [default]. */
        internal fun positive(value: String?, default: Long): Long =
            value?.trim()?.toLongOrNull()?.takeIf { it in 1..86_400 } ?: default
    }
}

/** 보내는 길. 텍스트는 알림 답장(`startService`), 미디어는 공유 인텐트(`startActivity`)다. */
enum class SendPath(val key: String) { TEXT("text"), MEDIA("media") }

/** 요청 하나의 상태 — `pending` 에서 `delivered`·`timeout`·`failed` 중 하나로 간다. */
enum class ReplyState(val wire: String) {
    PENDING("pending"), DELIVERED("delivered"), TIMEOUT("timeout"), FAILED("failed")
}

/**
 * 본문 비교용 지문. 본문 자체는 앞부분([HEAD]자)만 메모리에 두고 응답·로그에는 내보내지 않는다.
 *
 * 카카오톡은 긴 메시지를 앞부분만 `message` 에 넣고 나머지를 첨부로 돌리므로, DB 의 본문이 보낸 본문의 앞부분
 * ([MIN_PREFIX]자 이상)이어도 같은 것으로 본다.
 */
class TextPrint private constructor(val length: Int, private val digest: String, private val head: String) {
    fun sameAs(other: TextPrint): Boolean = digest == other.digest

    fun matches(rowText: String): Boolean {
        val row = normalize(rowText)
        if (row.length == length) return sha256(row) == digest
        return row.length >= MIN_PREFIX && row.length < length && head.startsWith(row)
    }

    companion object {
        const val HEAD = 1000
        const val MIN_PREFIX = 100

        fun of(text: String): TextPrint {
            val normalized = normalize(text)
            return TextPrint(normalized.length, sha256(normalized), normalized.take(HEAD))
        }

        /** 줄바꿈을 `\n` 으로 맞추고 앞뒤 공백을 뺀다 — 카카오톡이 저장하면서 바꿀 수 있는 부분. */
        fun normalize(text: String): String = text.replace("\r\n", "\n").trim()

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** 추적 중인 `/reply` 요청 하나. */
class TrackedReply internal constructor(
    val id: String,
    val type: String,
    val path: SendPath,
    val room: String,
    internal val print: TextPrint,
    val requestedAtMs: Long
) {
    /** 숫자가 아닌 방은 upstream 이 조용히 버린다 — 보내지지 않으므로 바로 `failed` 다. */
    internal val chatId: Long = room.toLongOrNull() ?: -1L
    internal val validRoom: Boolean = chatId > 0
    internal var accepted = false
    var state: ReplyState = ReplyState.PENDING
        internal set
    internal var attemptedAtMs: Long? = null
    internal var resolvedAtMs: Long? = null
    internal var logId: String? = null
    internal var late = false
    internal var error: String? = null

    /** 결과가 아직 없다 — `timeout` 도 늦게 도착하거나 늦게 보내질 수 있으므로 열린 것으로 본다. */
    internal fun open(): Boolean = state == ReplyState.PENDING || state == ReplyState.TIMEOUT

    /** 보내기 시작했고 봇 행을 기다리는가. 보내기 전의 요청은 같은 내용의 다른 행으로 확인하지 않는다. */
    internal fun awaiting(): Boolean = attemptedAtMs != null && open()

    /** 이 행이 이 요청의 결과인가. 보내기 시작한 뒤에 생긴 행만 본다 (시각은 초 단위라 1초 앞까지). */
    internal fun matches(row: ObservedRow): Boolean {
        val attempted = attemptedAtMs ?: return false
        if (!open() || row.chatId != chatId || row.createdAtSec * 1000 < attempted - 1000) return false
        return if (path == SendPath.TEXT) print.matches(row.text) else row.isMediaFor(type)
    }

    /** `pending` 이 `timeout` 이 되는 시각 — 전송을 시작했으면 그때부터, 아니면 요청 때부터 센다. */
    internal fun deadline(settings: ReplySettings): Long {
        val attempted = attemptedAtMs
        return if (attempted != null) attempted + settings.confirmMs else requestedAtMs + settings.queueTimeoutMs
    }

    /** 잊어도 되는 시각. 받아들이지 않은 요청(형식 오류로 거절됨)과 결과가 난 요청은 [retainMs] 뒤. */
    internal fun expiresAt(retainMs: Long): Long {
        if (!accepted) return requestedAtMs + retainMs
        val resolved = resolvedAtMs
        return if (resolved != null) resolved + retainMs else Long.MAX_VALUE
    }

    fun status() = ReplyStatus(
        id = id,
        type = type,
        room = room,
        state = state.wire,
        requested_at_ms = requestedAtMs,
        attempted_at_ms = attemptedAtMs,
        resolved_at_ms = resolvedAtMs,
        log_id = logId,
        late = late,
        error = error
    )
}

/**
 * `ObserverHelper` 가 읽는 `chat_logs` 행 하나에서 필요한 것만 꺼낸다.
 *
 * @param read 열 이름 → 값 (없는 열은 null)
 */
class ObservedRow(read: (String) -> String?, botId: Long, decrypt: (Int, String, Long) -> String) {
    val chatId: Long = number(read("chat_id"), 0)
    private val userId: Long = number(read("user_id"), 0)
    private val v: JsonObject = objectOf(read("v"))

    /** 봇 자신의 행 — `v.isMine` 이거나 보낸 사람이 봇 계정. */
    val mine: Boolean = field("isMine") == "true" || (botId > 0 && userId == botId)
    val baseType: Int = KakaoMessageType.baseType(number(read("type"), 0).toInt())

    /** 초 단위. 열이 없으면 "지금 막 생긴 행"으로 본다 (감시는 새 행만 읽는다). */
    val createdAtSec: Long = number(read("created_at"), Long.MAX_VALUE / 1000)
    val logId: String? = read("id")
    private val rawMessage: String = read("message").orEmpty()

    /** 복호화한 본문. 텍스트 요청과 비교할 때만 푼다. 풀지 못하면 빈 문자열 — 일치하지 않는다. */
    val text: String by lazy {
        runCatching { decrypt(number(field("enc"), 0).toInt(), rawMessage, userId) }.getOrDefault("")
    }

    /** 미디어 요청과 맞는 종류인가 — 사진은 사진 종류만, 그 밖의 파일은 텍스트가 아닌 모든 종류. */
    fun isMediaFor(requestType: String): Boolean =
        if (requestType.startsWith("image")) baseType in IMAGE_TYPES else baseType !in NOT_MEDIA_TYPES

    private fun field(key: String): String? = (v[key] as? JsonPrimitive)?.content

    companion object {
        /** 사진(2), 움직이는 사진(11), GIF(18), 여러 장 묶음(27). */
        val IMAGE_TYPES = setOf(2, 11, 18, 27)
        private val NOT_MEDIA_TYPES = setOf(0, 1)

        internal fun number(value: String?, default: Long): Long = value?.toLongOrNull() ?: default

        internal fun objectOf(raw: String?): JsonObject = try {
            Json.parseToJsonElement(raw.orEmpty()) as? JsonObject ?: EMPTY
        } catch (e: SerializationException) {
            EMPTY
        }

        private val EMPTY = JsonObject(emptyMap())
    }
}

/**
 * `startService` 가 돌려준 값으로 안드로이드가 서비스를 거절했는지 본다.
 *
 * `IActivityManager.startService` 는 거절을 예외가 아니라 돌려주는 `ComponentName` 으로 알린다. 앱이라면
 * `ContextImpl` 이 이 값을 예외로 바꾸지만, Iris 는 binder 를 직접 부르므로 아무도 보지 않았다.
 *  - `null`: 서비스를 찾지 못함 (패키지·컴포넌트가 없거나 비활성)
 *  - `"!"`: 권한 없음, `"!!"`: 시작할 수 없음, `"?"`: 시작이 허용되지 않음(백그라운드 제한 등)
 */
object StartServiceCheck {
    /** @return 거절 사유, 받아들여졌으면 null */
    fun refusal(result: Any?): String? = when (result) {
        null -> "startService returned null (service not found or disabled)"
        is ComponentName -> refusal(result.packageName, result.className)
        else -> null
    }

    fun refusal(packageName: String?, className: String?): String? = when (packageName) {
        "!" -> "startService refused \"!\" (no permission to start $className)"
        "!!" -> "startService refused \"!!\" (unable to start $className)"
        "?" -> "startService refused \"?\" (not allowed to start $className)"
        else -> null
    }
}

/** 경로 하나(텍스트 또는 미디어)의 건강 상태. */
internal class PathHealth {
    var lastDeliveredAtMs: Long? = null
    var consecutiveTimeouts = 0
    var consecutiveFailures = 0
    var delivered = 0L
    var timeouts = 0L
    var failures = 0L
    var lastError: String? = null
    var lastErrorAtMs: Long? = null

    fun delivered(now: Long) {
        delivered++
        lastDeliveredAtMs = now
        consecutiveTimeouts = 0
        consecutiveFailures = 0
    }

    fun timedOut(now: Long, message: String) {
        timeouts++
        consecutiveTimeouts++
        error(now, message)
    }

    fun failed(now: Long, message: String) {
        failures++
        consecutiveFailures++
        error(now, message)
    }

    private fun error(now: Long, message: String) {
        lastError = message
        lastErrorAtMs = now
    }

    /** 확인된 전송 없이 timeout·failed 가 [limit] 번 이어졌다. */
    fun degraded(limit: Int): Boolean = consecutiveTimeouts + consecutiveFailures >= limit
}

/**
 * 요청 추적과 경로별 건강 상태.
 *
 * 바깥 것을 모두 생성자로 받는다 — 데몬은 [Replies] 하나만 쓰고, 단위 테스트는 가짜 시계·가짜 행으로
 * "받았는데 방에 안 나감", 서비스 거절, 예외를 재현한다.
 *
 * @param clock 현재 시각(ms)
 * @param botId 봇 계정 ID (모르면 0)
 * @param decrypt (enc, 본문, user_id) → 복호화한 본문
 * @param queueLength `Replier` 큐에 남은 요청 수
 * @param schedule 주기적으로 [sweep] 을 돌릴 함수. 테스트는 아무것도 하지 않는 함수를 넣고 직접 부른다.
 * @param onTextUnconfirmed 보내기 시작한 텍스트가 `timeout`·`failed` 로 끝났을 때 (이 객체의 잠금 안에서 부르므로
 *   오래 걸리는 일은 다른 스레드로 넘긴다 — [SenderAutoRefresh]). 큐에서 나가지도 못한 `timeout` 은 부르지 않는다 —
 *   보내지 않았으니 답장에 쓰는 값과 상관이 없다.
 */
open class ReplyTracker(
    val settings: ReplySettings,
    private val clock: () -> Long,
    private val botId: () -> Long,
    private val decrypt: (Int, String, Long) -> String,
    private val queueLength: () -> Long,
    schedule: (Runnable) -> Unit,
    private val onTextUnconfirmed: (ReplyState) -> Unit = {}
) {
    /** 결과 이벤트 — `/ex/ws` 구독자에게 간다. upstream `/ws` 와는 별개다. */
    val events = WsFanout("ex-replies")

    private val entries = LinkedHashMap<String, TrackedReply>()
    private val health = SendPath.values().associateWith { PathHealth() }

    /** 지금 `Replier` 가 보내고 있는 것. 전송 루프는 하나라 한 번에 하나다. */
    private class Attempt(val path: SendPath, val entry: TrackedReply?)

    private var current: Attempt? = null
    private var unattributedFailures = 0L
    private var lastUnattributedError: String? = null

    init {
        schedule(Runnable { runCatching { sweep() } })
    }

    /**
     * `/reply` 요청을 읽은 직후. 형식 오류로 거절될 수도 있어서 아직 "받아들임"이 아니다 — [accepted] 에서 정한다.
     * @return 추적 항목. 모르는 `type` 이면 null (upstream 이 오류로 답한다)
     */
    @Synchronized
    fun begin(type: String, room: String, data: JsonElement): TrackedReply? =
        runCatching { track(type, room, data) }.getOrElse {
            // 추적이 망가져도 /reply 는 upstream 처럼 답해야 한다.
            System.err.println("Replies: could not track /reply (${it.javaClass.simpleName}) — replying without an id")
            null
        }

    private fun track(type: String, room: String, data: JsonElement): TrackedReply? {
        val path = pathOf(type) ?: return null
        val text = if (path == SendPath.TEXT) (data as? JsonPrimitive)?.content.orEmpty() else ""
        val entry = TrackedReply(UUID.randomUUID().toString(), type, path, room, TextPrint.of(text), clock())
        entries[entry.id] = entry
        prune(entry.requestedAtMs)
        return entry
    }

    /** `/reply` 가 큐에 넣고 답하는 순간. upstream 응답에 `ex_request_id` 만 더한 본문을 돌려준다. */
    @Synchronized
    fun accepted(entry: TrackedReply?): JsonObject {
        val body = buildJsonObject {
            put("success", true)
            put("message", "Enqueued")
        }
        if (entry == null) return body
        entry.accepted = true
        if (!entry.validRoom) resolve(entry, ReplyState.FAILED, clock(), "room is not a numeric chat id — not sent")
        return JsonObject(body + ("ex_request_id" to JsonPrimitive(entry.id)))
    }

    /** `Replier` 가 큐에서 요청 하나를 꺼내 보내기 직전. 앞 요청의 흔적을 지운다. */
    @Synchronized
    fun beforeSend() {
        current = null
    }

    /** 텍스트 전송 시작 — 같은 방·같은 본문의 가장 오래된 대기 요청을 이 전송에 묶는다. */
    @Synchronized
    fun textAttempt(chatId: Long, text: String) {
        val print = TextPrint.of(text)
        attempt(SendPath.TEXT) { it.chatId == chatId && it.print.sameAs(print) }
    }

    /** 미디어 전송 시작 — 같은 방의 가장 오래된 대기 미디어 요청을 이 전송에 묶는다. */
    @Synchronized
    fun mediaAttempt(chatId: Long) {
        attempt(SendPath.MEDIA) { it.chatId == chatId }
    }

    /**
     * 큐는 FIFO 라 아직 보내지 않은 가장 오래된 요청이 지금 보내는 것이다 — 큐 대기로 `timeout` 이 된 요청도 포함.
     * 받아들인 요청을 먼저 고른다. `/reply` 가 답하기 직전에 전송이 먼저 시작되는 경합 때문에 아직 받아들이지
     * 않은 요청도 [RACE_MS] 안에 만든 것이면 고른다 — 형식 오류로 거절된 요청이 나중의 전송에 묶이지 않도록.
     */
    private fun attempt(path: SendPath, match: (TrackedReply) -> Boolean) {
        val now = clock()
        val unsent = entries.values.filter { it.path == path && it.attemptedAtMs == null && it.open() && match(it) }
        val entry = unsent.firstOrNull { it.accepted } ?: unsent.firstOrNull { now - it.requestedAtMs <= RACE_MS }
        entry?.attemptedAtMs = now
        current = Attempt(path, entry)
    }

    /** `AndroidHiddenApi.startService` 가 돌려준 값. 거절이면 지금 보내던 텍스트를 `failed` 로. */
    @Synchronized
    fun serviceResult(result: Any?) {
        val refusal = StartServiceCheck.refusal(result) ?: return
        System.err.println("Replies: $refusal")
        failCurrent(SendPath.TEXT, refusal)
    }

    /** `Replier` 전송 루프가 잡은 예외. 어느 전송인지 모르면(전송 시작 전에 실패) 따로 센다. */
    @Synchronized
    fun sendFailed(error: Throwable) {
        // 전송 루프를 멈추거나 다시 세울 때 전송 뒤의 간격(delay)에서 나는 취소 — 전송 실패가 아니다.
        if (error is CancellationException) return
        val message = "${error.javaClass.simpleName}: ${error.message}"
        val path = current?.path
        if (path == null) {
            unattributedFailures++
            lastUnattributedError = message
            return
        }
        failCurrent(path, message)
    }

    private fun failCurrent(path: SendPath, message: String) {
        val now = clock()
        val entry = current?.entry
        current = null
        health.getValue(path).failed(now, message)
        if (entry != null && entry.open()) resolve(entry, ReplyState.FAILED, now, message)
        unconfirmed(path, ReplyState.FAILED)
    }

    /** 보낸 텍스트가 확인되지 않았다 — 알리다 실패해도 추적은 계속한다. */
    private fun unconfirmed(path: SendPath, state: ReplyState) {
        if (path != SendPath.TEXT) return
        runCatching { onTextUnconfirmed(state) }.onFailure {
            System.err.println("Replies: unconfirmed-text callback failed (${it.javaClass.simpleName})")
        }
    }

    /** `ObserverHelper` 가 읽은 새 행 (브로드캐스트 필터 앞). 기다리는 요청이 없으면 아무것도 읽지 않는다. */
    @Synchronized
    fun observe(cursor: Cursor, columns: Array<String>) {
        observe { name -> columns.indexOf(name).takeIf { it >= 0 }?.let(cursor::getString) }
    }

    @Synchronized
    fun observe(read: (String) -> String?) {
        runCatching { confirm(read) }.onFailure {
            // DB 감시를 멈추게 해서는 안 된다 — 이 행은 확인하지 못한 것으로 둔다.
            System.err.println("Replies: could not check a row (${it.javaClass.simpleName})")
        }
    }

    private fun confirm(read: (String) -> String?) {
        if (entries.values.none(TrackedReply::awaiting)) return
        val row = ObservedRow(read, botId(), decrypt)
        if (!row.mine) return
        val entry = entries.values.firstOrNull { it.matches(row) } ?: return
        val now = clock()
        entry.late = entry.state == ReplyState.TIMEOUT
        entry.logId = row.logId
        health.getValue(entry.path).delivered(now)
        resolve(entry, ReplyState.DELIVERED, now, null)
    }

    /** 기한이 지난 `pending` 을 `timeout` 으로 바꾸고 오래된 항목을 잊는다. 1초마다, 그리고 조회할 때 돈다. */
    @Synchronized
    fun sweep() {
        val now = clock()
        for (entry in entries.values) {
            if (entry.accepted && entry.state == ReplyState.PENDING && now >= entry.deadline(settings)) {
                val message = if (entry.attemptedAtMs != null) {
                    "no matching message in the chat within ${settings.confirmMs / 1000}s of sending"
                } else {
                    "not sent within ${settings.queueTimeoutMs / 1000}s (send queue stuck?)"
                }
                health.getValue(entry.path).timedOut(now, message)
                resolve(entry, ReplyState.TIMEOUT, now, message)
                if (entry.attemptedAtMs != null) unconfirmed(entry.path, ReplyState.TIMEOUT)
            }
        }
        prune(now)
    }

    private fun prune(now: Long) {
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            if (now >= iterator.next().expiresAt(settings.retainMs)) iterator.remove()
        }
        while (entries.size > settings.capacity) entries.remove(entries.keys.first())
    }

    private fun resolve(entry: TrackedReply, state: ReplyState, now: Long, error: String?) {
        entry.state = state
        entry.resolvedAtMs = now
        entry.error = error
        events.publish(Json.encodeToString(ReplyEvent.serializer(), ReplyEvent(ex_event = "reply", reply = entry.status())))
    }

    /** `GET /ex/reply/{id}`. 모르는 ID(잘못됐거나, 잊었거나, 데몬이 다시 뜸)면 null. */
    @Synchronized
    fun status(id: String): ReplyStatus? {
        sweep()
        return entries[id]?.takeIf { it.accepted }?.status()
    }

    /** `/ex/info` 의 `send`. */
    @Synchronized
    fun info(): ExSendInfo {
        sweep()
        return ExSendInfo(
            confirm_timeout_ms = settings.confirmMs,
            queue_timeout_ms = settings.queueTimeoutMs,
            degraded_after = settings.degradedAfter,
            queue_length = queueLength(),
            text = pathInfo(SendPath.TEXT),
            media = pathInfo(SendPath.MEDIA),
            unattributed_failures = unattributedFailures,
            last_unattributed_error = lastUnattributedError
        )
    }

    /** `/healthz?deep=1` — 어느 경로든 `degraded` 인가. */
    @Synchronized
    fun degraded(): Boolean {
        sweep()
        return health.values.any { it.degraded(settings.degradedAfter) }
    }

    private fun pathInfo(path: SendPath): ExSendPathInfo {
        val h = health.getValue(path)
        return ExSendPathInfo(
            status = if (h.degraded(settings.degradedAfter)) "degraded" else "ok",
            pending = entries.values.count { it.accepted && it.path == path && it.state == ReplyState.PENDING },
            last_delivered_at_ms = h.lastDeliveredAtMs,
            consecutive_timeouts = h.consecutiveTimeouts,
            consecutive_failures = h.consecutiveFailures,
            delivered = h.delivered,
            timeouts = h.timeouts,
            failures = h.failures,
            last_error = h.lastError,
            last_error_at_ms = h.lastErrorAtMs
        )
    }

    companion object {
        /** `/reply` 가 답하기 전에 전송이 시작되는 경합을 받아 주는 시간. */
        const val RACE_MS = 2_000L

        /** `/reply` 의 `type` → 보내는 길. upstream 이 받지 않는 `type` 이면 null. */
        fun pathOf(type: String): SendPath? = when (type) {
            "text" -> SendPath.TEXT
            "image", "image_multiple", "media", "video", "audio", "file" -> SendPath.MEDIA
            else -> null
        }
    }
}

/** 주기적으로 [ReplyTracker.sweep] 을 돌리는 실제 타이머 — 데몬 스레드 하나. */
internal class SweepTimer(private val periodMs: Long) : (Runnable) -> Unit {
    override fun invoke(task: Runnable) {
        val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "Iris-EX-Replies").apply { isDaemon = true } }
        executor.scheduleWithFixedDelay(task, periodMs, periodMs, TimeUnit.MILLISECONDS)
    }
}

/** `GET /ex/reply/{id}` 와 `WS /ex/ws`. 토큰 인증은 [ExServer.install] 이 모든 경로에 건다. */
object ReplyApi {
    const val EVENTS_PATH = "/ex/ws"

    fun routes(route: Route, tracker: ReplyTracker) {
        route.get("/ex/reply/{id}") {
            val status = tracker.status(call.parameters.getOrFail("id"))
            if (status == null) {
                call.respond(HttpStatusCode.NotFound, CommonErrorResponse(message = "unknown or expired request id"))
            } else {
                call.respond(status)
            }
        }
        // upstream /ws 의 `{msg, room, sender, json}` 형식을 깨지 않도록 결과 이벤트는 따로 낸다.
        // 클라이언트가 닫으면(incoming 이 끝나면) 구독을 푼다. 받은 프레임은 쓰지 않는다.
        route.webSocket(EVENTS_PATH) {
            val sub = tracker.events.subscribe()
            val forward = launch { sub.channel.consumeEach { send(it) } }
            incoming.consumeEach { }
            forward.cancel()
            tracker.events.unsubscribe(sub)
        }
    }
}

@Serializable
data class ReplyStatus(
    val id: String,
    val type: String,
    val room: String,
    /** pending | delivered | timeout | failed */
    val state: String,
    val requested_at_ms: Long,
    val attempted_at_ms: Long? = null,
    val resolved_at_ms: Long? = null,
    /** 확인된 봇 행의 메시지 ID (`chat_logs.id`) */
    val log_id: String? = null,
    /** `timeout` 뒤에 도착해 `delivered` 가 됐다 */
    val late: Boolean = false,
    val error: String? = null
)

/** `WS /ex/ws` 프레임. `ex_event` 로 종류를 나눈다 — 지금은 `reply` 하나. */
@Serializable
data class ReplyEvent(val ex_event: String, val reply: ReplyStatus)

@Serializable
data class ExSendInfo(
    val confirm_timeout_ms: Long,
    val queue_timeout_ms: Long,
    val degraded_after: Int,
    /** `Replier` 큐에 남은 요청 수 (텍스트·미디어 공용 큐) */
    val queue_length: Long,
    val text: ExSendPathInfo,
    val media: ExSendPathInfo,
    /** 어느 전송인지 알 수 없는 실패 (전송을 시작하기 전의 예외) */
    val unattributed_failures: Long,
    val last_unattributed_error: String? = null
)

@Serializable
data class ExSendPathInfo(
    /** ok | degraded */
    val status: String,
    /** 결과를 기다리는 요청 수 */
    val pending: Int,
    val last_delivered_at_ms: Long? = null,
    val consecutive_timeouts: Int,
    val consecutive_failures: Int,
    val delivered: Long,
    val timeouts: Long,
    val failures: Long,
    val last_error: String? = null,
    val last_error_at_ms: Long? = null
)
