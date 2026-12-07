package party.qwer.iris.ex

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.response.ApplicationSendPipeline
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import party.qwer.iris.WorkDirs
import party.qwer.iris.model.ProcessStatusResponse
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.PrintStream
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 데몬 로그를 남긴다 — 다시 시작해도 사라지지 않게.
 *
 * upstream 은 stdout/stderr 를 메모리(`RuntimeLog`, 200줄)에만 두고, 기동 스크립트는 출력을 `/dev/null` 로 버린다.
 * 그래서 "답장이 조용히 사라졌다" 같은 장애 뒤에 남는 증거가 없었다. [start] 는 upstream 의
 * `RuntimeLog.captureStdout` **아래**에 끼어 들어가 데몬이 찍는 모든 줄을
 *  - 작업 폴더의 `logs/iris.log` 에 쓰고 (크기 제한, 회전),
 *  - 최근 줄을 [ring] 에 두고 (`GET /ex/logs`),
 *  - 원래 stdout(기동 스크립트가 넘긴 파일)으로도 넘긴다 (크기 상한).
 * 세 곳 모두 [LogFilter] 를 거친다: 비밀 값(referer)은 해시로 바꾸고, 기본으로 메시지 본문을 뺀다.
 * upstream 의 메모리 로그는 날것 그대로 두고, `/process-status` 로 내보낼 때 비밀 값만 가린다([install]).
 */
object ExLog {
    const val REQUEST_ID_HEADER = "X-Request-Id"
    private const val RING_CAPACITY = 1000

    /** 지금 처리 중인 HTTP 요청의 ID — 그 요청을 처리하는 동안 찍힌 줄에 붙는다. */
    val requestId = ThreadLocal<String?>()

    val ring = LogRing(RING_CAPACITY)

    /** 기동 전에도 비밀 값을 받아 둔다 — [start] 전에 읽힌 referer 도 가린다. */
    private val secrets = CopyOnWriteArraySet<String>()

    @Volatile
    var hub: LogHub? = null
        private set

    fun addSecret(value: String) {
        if (value.length >= LogFilter.MIN_SECRET_LENGTH) secrets.add(value)
    }

    /**
     * Main 이 `RuntimeLog.captureStdout` 직전에 부른다. 두 번 불려도 한 번만 감싼다.
     * @return 이번 호출로 감쌌으면 true
     */
    @Synchronized
    fun start(
        env: (String) -> String? = System::getenv,
        dir: () -> File? = { WorkDirs.sub("logs") },
        out: PrintStream = System.out,
        err: PrintStream = System.err,
        install: (PrintStream, PrintStream) -> Unit = { o, e -> System.setOut(o); System.setErr(e) }
    ): Boolean {
        if (hub != null) return false
        val created = build(LogConfig.from(env), dir)
        hub = created
        install(
            LineFilterStream(out, created::isBodyStart) { created.line("INFO", it) },
            LineFilterStream(err, created::isBodyStart) { created.line("ERROR", it) }
        )
        ExInfoSections.register("logs") { created.infoJson() }
        return true
    }

    /** 설정대로 로그 파일·버퍼를 묶는다. 파일을 끄거나 폴더를 못 만들면 버퍼와 stdout 만 쓴다. */
    fun build(config: LogConfig, dir: () -> File?): LogHub {
        val logDir = if (config.fileEnabled) dir() else null
        val file = logDir?.let { LogFile(File(it, "iris.log"), config.maxBytes, config.files) }
        return LogHub(LogFilter(config.bodies, secrets), file, ring, config.stdoutMaxBytes, requestId::get)
    }

    /**
     * 모든 HTTP 요청에 ID 를 붙인다 — 받은 `X-Request-Id` 가 쓸 만하면 그것, 아니면 새로 만든다.
     * upstream `/process-status` 의 `logs`(메모리 로그) 에서도 비밀 값을 가린다 — upstream 이 기동 때 referer 를 찍는다.
     */
    fun install(app: Application) {
        app.intercept(ApplicationCallPipeline.Setup) {
            val id = acceptRequestId(call.request.headers[REQUEST_ID_HEADER]) ?: newRequestId()
            call.response.headers.append(REQUEST_ID_HEADER, id)
            withContext(requestId.asContextElement(id)) { proceed() }
        }
        // 직렬화(Transform) 전에 응답 객체를 바꾼다. 비밀 값은 응답할 때의 것이라 먼저 찍힌 줄도 가려진다.
        app.sendPipeline.intercept(ApplicationSendPipeline.Before) { message ->
            if (message is ProcessStatusResponse) proceedWith(redactStatus(message))
        }
    }

    /** `/process-status` 응답의 `logs` 에서 비밀 값만 가린다. 본문 빼기는 하지 않는다(upstream 화면 그대로). */
    fun redactStatus(status: ProcessStatusResponse, secrets: Set<String> = this.secrets): ProcessStatusResponse =
        status.copy(logs = status.logs.map { it.copy(message = LogFilter.redactSecrets(it.message, secrets)) })

    private val REQUEST_ID = Regex("^[A-Za-z0-9._-]{1,64}$")

    fun acceptRequestId(value: String?): String? = value?.takeIf { REQUEST_ID.matches(it) }

    fun newRequestId(): String = UUID.randomUUID().toString().replace("-", "").take(16)
}

/** 환경변수로 정하는 로그 설정. */
data class LogConfig(
    val fileEnabled: Boolean,
    val bodies: Boolean,
    val maxBytes: Long,
    val files: Int,
    val stdoutMaxBytes: Long
) {
    companion object {
        const val DEFAULT_MAX_BYTES = 1L shl 20
        const val DEFAULT_FILES = 3
        const val DEFAULT_STDOUT_MAX_BYTES = 8L shl 20
        private const val MIN_MAX_BYTES = 4096L
        private const val MAX_FILES = 20

        fun from(env: (String) -> String?): LogConfig = LogConfig(
            fileEnabled = !isOff(env("IRIS_EX_LOG")),
            bodies = isOn(env("IRIS_EX_LOG_BODIES")),
            maxBytes = env("IRIS_EX_LOG_MAX_BYTES")?.trim()?.toLongOrNull()?.coerceAtLeast(MIN_MAX_BYTES) ?: DEFAULT_MAX_BYTES,
            files = env("IRIS_EX_LOG_FILES")?.trim()?.toIntOrNull()?.coerceIn(1, MAX_FILES) ?: DEFAULT_FILES,
            // 0 이면 상한 없음
            stdoutMaxBytes = env("IRIS_EX_STDOUT_MAX_BYTES")?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: DEFAULT_STDOUT_MAX_BYTES
        )

        private fun isOff(value: String?): Boolean = value?.trim()?.lowercase() in setOf("off", "0", "false", "no")
        private fun isOn(value: String?): Boolean = value?.trim()?.lowercase() in setOf("on", "1", "true", "yes")
    }
}

/**
 * 로그 한 줄을 밖으로 내보내기 전에 고친다.
 *  - 비밀 값(답장 referer 등)은 언제나 해시로 바꾼다.
 *  - [bodies] 가 false(기본)면 메시지 본문이 들어가는 줄 — webhook 전송 로그, JSON 의 `msg`·`message` 등 — 에서 본문을 뺀다.
 */
class LogFilter(private val bodies: Boolean, private val secrets: Set<String>) {
    /** 본문을 통째로 찍는 줄의 시작인가 — 그 줄과 같은 출력에 이어진 줄도 본문이다 ([LineFilterStream]). */
    fun isBodyStart(line: String): Boolean = !bodies && BODY_LINE_PREFIXES.any { line.startsWith(it) }

    fun apply(line: String): String {
        val out = redactSecrets(line, secrets)
        if (bodies) return out
        val prefix = BODY_LINE_PREFIXES.firstOrNull { out.startsWith(it) }
        if (prefix != null) return "$prefix <omitted ${out.length - prefix.length} chars>"
        return BODY_FIELD.replace(out) { "\"${it.groupValues[1]}\":\"<omitted>\"" }
    }

    companion object {
        /** [secrets] 를 `<redacted sha256:…>` 로 바꾼다. */
        fun redactSecrets(line: String, secrets: Set<String>): String {
            var out = line
            for (secret in secrets) out = out.replace(secret, "<redacted ${SenderTracker.hashOf(secret)}>")
            return out
        }

        /** 여러 줄 본문의 둘째 줄부터 대신 남기는 줄 */
        const val BODY_CONTINUATION = "<omitted body line>"

        /** 이보다 짧은 값은 가리지 않는다 — 흔한 낱말까지 지워지지 않게. */
        const val MIN_SECRET_LENGTH = 6

        /** upstream 이 본문을 통째로 찍는 줄 (webhook, ObserverHelper) */
        val BODY_LINE_PREFIXES = listOf("JSON Data being sent:", "HTTP Response Body:")

        /** JSON 안의 본문 필드 — `"msg":"…"` */
        private val BODY_FIELD =
            Regex("\"(msg|message|attachment|supplement|reply_message|data)\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)*\"")
    }
}

/** 크기 제한이 있는 로그 파일. [maxBytes] 를 넘기면 `iris.log` → `iris.log.1` … `iris.log.<files>` 로 밀어낸다. */
class LogFile(val file: File, private val maxBytes: Long, private val files: Int) {
    var bytesWritten = 0L
        private set
    var rotations = 0L
        private set
    var errors = 0L
        private set
    var lastError: String? = null
        private set

    /** 이 파일의 권한을 이번 실행에서 맞췄는가 — 이전 실행이 남긴 파일도 한 번은 고친다. */
    private var secured = false

    @Synchronized
    fun append(line: String) {
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        try {
            val size = file.length()
            if (size > 0 && size + bytes.size > maxBytes) rotate()
            FileOutputStream(file, true).use { it.write(bytes) }
            if (!secured) {
                ownerOnly(file)
                secured = true
            }
            bytesWritten += bytes.size
        } catch (e: IOException) {
            // 여기서 println 하면 자기 자신에게 다시 들어온다 — 세기만 한다.
            errors++
            lastError = e.toString()
        }
    }

    private fun rotate() {
        File("${file.path}.$files").delete()
        for (i in files - 1 downTo 1) File("${file.path}.$i").renameTo(File("${file.path}.${i + 1}"))
        file.renameTo(File("${file.path}.1"))
        secured = false
        rotations++
    }

    /** 로그에는 방 ID·시각이 남으므로 소유자만 읽게 한다 (작업 폴더도 0700). */
    private fun ownerOnly(target: File) {
        target.setReadable(false, false)
        target.setWritable(false, false)
        target.setReadable(true, true)
        target.setWritable(true, true)
    }
}

/** 최근 로그 [capacity] 줄. 줄마다 늘어나는 번호(`seq`)가 있어 `?since=` 로 이어 읽는다. */
class LogRing(val capacity: Int) {
    private val entries = ArrayDeque<LogEntry>()
    private var seq = 0L

    @Synchronized
    fun add(timeMs: Long, level: String, message: String, requestId: String?): LogEntry {
        val entry = LogEntry(++seq, timeMs, level, message.take(MAX_MESSAGE_CHARS), requestId)
        entries.addLast(entry)
        if (entries.size > capacity) entries.removeFirst()
        return entry
    }

    val size: Int @Synchronized get() = entries.size
    val lastSeq: Long @Synchronized get() = seq

    /** [after] 보다 뒤의 줄을 오래된 것부터 [limit] 줄까지. */
    @Synchronized
    fun since(after: Long, limit: Int): LogPage {
        val oldest = entries.firstOrNull()?.seq ?: (seq + 1)
        val matching = entries.filter { it.seq > after }
        val page = matching.take(limit)
        return LogPage(
            entries = page,
            next = page.lastOrNull()?.seq ?: after,
            more = matching.size > page.size,
            // 버퍼에서 이미 밀려난 줄이 있다 — 그 사이를 놓쳤다
            gap = after + 1 < oldest
        )
    }

    companion object {
        const val MAX_MESSAGE_CHARS = 2000
    }
}

@Serializable
data class LogEntry(
    val seq: Long,
    val time_ms: Long,
    val level: String,
    val message: String,
    val request_id: String?
)

@Serializable
data class LogPage(val entries: List<LogEntry>, val next: Long, val more: Boolean, val gap: Boolean)

/** 줄 하나를 걸러서 파일·버퍼에 남기고, 원래 stdout 으로 넘길 줄을 돌려준다(상한을 넘으면 null). */
class LogHub(
    private val filter: LogFilter,
    val file: LogFile?,
    val ring: LogRing,
    private val stdoutMaxBytes: Long,
    private val requestId: () -> String?,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val passed = AtomicLong()
    private val capped = AtomicBoolean(false)

    fun isBodyStart(line: String): Boolean = filter.isBodyStart(line)

    fun line(level: String, raw: String): String? {
        val text = filter.apply(raw)
        if (text.isNotBlank()) {
            val rid = requestId()
            val entry = ring.add(clock(), level, text, rid)
            file?.append("${Instant.ofEpochMilli(entry.time_ms)} $level${rid?.let { " [$it]" }.orEmpty()} $text")
        }
        return passThrough(text)
    }

    private fun passThrough(text: String): String? {
        if (stdoutMaxBytes == 0L) return text
        if (passed.addAndGet(text.length + 1L) <= stdoutMaxBytes) return text
        if (!capped.compareAndSet(false, true)) return null
        return "Iris-EX: stdout limit ($stdoutMaxBytes bytes) reached — further lines only in " +
            (file?.file?.path ?: "GET /ex/logs")
    }

    fun info(): LogInfo = LogInfo(
        file = file?.file?.path,
        bytes_written = file?.bytesWritten ?: 0,
        rotations = file?.rotations ?: 0,
        write_errors = file?.errors ?: 0,
        last_error = file?.lastError,
        ring_size = ring.size,
        ring_capacity = ring.capacity,
        last_seq = ring.lastSeq,
        stdout_capped = capped.get()
    )

    fun infoJson(): JsonElement = Json.encodeToJsonElement(LogInfo.serializer(), info())
}

@Serializable
data class LogInfo(
    /** 로그 파일 경로. 끄거나 작업 폴더를 못 만들었으면 null */
    val file: String?,
    val bytes_written: Long,
    val rotations: Long,
    val write_errors: Long,
    val last_error: String?,
    val ring_size: Int,
    val ring_capacity: Int,
    val last_seq: Long,
    val stdout_capped: Boolean
)

/**
 * 줄 단위로 끊어 [onLine] 에 넘기고, 돌려받은 줄을 [delegate] 로 쓴다.
 *
 * 여러 줄 본문: [isBodyStart] 인 줄이 끝난 뒤, **같은 출력 호출**에 이어진 줄과 그 호출이 끝날 때 아직 덜 끝난 줄은
 * 그 본문의 일부로 보고 [LogFilter.BODY_CONTINUATION] 으로 바꾼다. `println("HTTP Response Body: $body")` 는 본문과
 * 줄바꿈을 한 번에(JDK) 또는 본문 → 줄바꿈 두 번에(Android) 쓰므로 둘 다 걸린다.
 * upstream `RuntimeLog.LineTee` 와 같은 방식(PrintStream 의 쓰기가 모두 `write(byte[],int,int)` 로 모인다).
 * 바이트로 모았다가 줄이 끝나면 UTF-8 로 풀어서 여러 번에 나뉘어 온 한글도 깨지지 않는다.
 */
class LineFilterStream(
    private val delegate: PrintStream,
    private val isBodyStart: (String) -> Boolean,
    private val onLine: (String) -> String?
) : PrintStream(delegate, true) {
    private val pending = ByteArrayOutputStream()
    private var bodyOpen = false

    override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(buf: ByteArray, off: Int, len: Int) {
        synchronized(pending) {
            for (i in off until off + len) {
                val b = buf[i]
                if (b == NEWLINE) emit() else pending.write(b.toInt())
            }
            // 이 호출이 줄 끝에서 끝났으면 본문도 끝났다. 덜 끝난 줄이 남아 있으면 그 줄까지 본문이다.
            if (pending.size() == 0) bodyOpen = false
        }
    }

    override fun flush() {
        synchronized(pending) {
            if (pending.size() > 0) emit()
            bodyOpen = false
        }
        delegate.flush()
    }

    private fun emit() {
        val raw = String(pending.toByteArray(), Charsets.UTF_8).removeSuffix("\r")
        pending.reset()
        val line = if (bodyOpen) LogFilter.BODY_CONTINUATION else raw
        if (!bodyOpen && isBodyStart(raw)) bodyOpen = true
        val out = onLine(line) ?: return
        val bytes = (out + "\n").toByteArray(Charsets.UTF_8)
        delegate.write(bytes, 0, bytes.size)
        delegate.flush()
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}
