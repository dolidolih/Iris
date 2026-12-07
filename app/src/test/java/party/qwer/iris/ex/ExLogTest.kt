package party.qwer.iris.ex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class ExLogTest {
    private val referer = "ref-secret-value-01"

    // ── 걸러내기 ─────────────────────────────

    @Test
    fun secretsAreAlwaysHashedAndBodiesAreDroppedByDefault() {
        val filter = LogFilter(bodies = false, secrets = setOf(referer))
        assertEquals(
            "IrisServer: NotificationReferer extracted: <redacted ${SenderTracker.hashOf(referer)}>",
            filter.apply("IrisServer: NotificationReferer extracted: $referer")
        )
        // upstream 의 webhook 로그는 줄 전체가 본문이다.
        assertEquals("JSON Data being sent: <omitted 13 chars>", filter.apply("JSON Data being sent: {\"msg\":\"hi\"}"))
        assertEquals("HTTP Response Body: <omitted 4 chars>", filter.apply("HTTP Response Body: ok!"))
        // 다른 줄에 섞인 JSON 본문 필드
        assertEquals(
            "frame {\"room\":\"1\",\"msg\":\"<omitted>\",\"message\":\"<omitted>\"}",
            filter.apply("frame {\"room\":\"1\",\"msg\":\"안녕 \\\"하세요\\\"\",\"message\" : \"x\"}")
        )
        assertEquals("IrisServer: text reply sent room=1 len=5", filter.apply("IrisServer: text reply sent room=1 len=5"))
    }

    @Test
    fun bodiesCanBeKeptOnRequest() {
        val filter = LogFilter(bodies = true, secrets = setOf(referer))
        assertEquals("JSON Data being sent: {\"msg\":\"hi\"}", filter.apply("JSON Data being sent: {\"msg\":\"hi\"}"))
        assertFalse(filter.apply("x $referer").contains(referer))
    }

    @Test
    fun shortValuesAreNotTreatedAsSecrets() {
        ExLog.addSecret("Iris")
        ExLog.addSecret("ref-exlog-registered")
        val hub = ExLog.build(LogConfig.from(envOf("IRIS_EX_LOG" to "off")), { null })
        assertEquals("Iris <redacted ${SenderTracker.hashOf("ref-exlog-registered")}>", hub.line("INFO", "Iris ref-exlog-registered"))
    }

    // ── 설정 ─────────────────────────────

    @Test
    fun configDefaultsAndOverrides() {
        assertEquals(
            LogConfig(fileEnabled = true, bodies = false, maxBytes = 1L shl 20, files = 3, stdoutMaxBytes = 8L shl 20),
            LogConfig.from(envOf())
        )
        assertEquals(
            LogConfig(fileEnabled = false, bodies = true, maxBytes = 50_000, files = 20, stdoutMaxBytes = 0),
            LogConfig.from(envOf(
                "IRIS_EX_LOG" to " OFF ", "IRIS_EX_LOG_BODIES" to "on", "IRIS_EX_LOG_MAX_BYTES" to "50000",
                "IRIS_EX_LOG_FILES" to "99", "IRIS_EX_STDOUT_MAX_BYTES" to "0"
            ))
        )
        // 너무 작은 값은 하한으로, 숫자가 아니면 기본값으로
        assertEquals(
            LogConfig(fileEnabled = true, bodies = false, maxBytes = 4096, files = 1, stdoutMaxBytes = 0),
            LogConfig.from(envOf(
                "IRIS_EX_LOG" to "on", "IRIS_EX_LOG_BODIES" to "no", "IRIS_EX_LOG_MAX_BYTES" to "1",
                "IRIS_EX_LOG_FILES" to "0", "IRIS_EX_STDOUT_MAX_BYTES" to "-5"
            ))
        )
        assertEquals(LogConfig.from(envOf()), LogConfig.from(envOf("IRIS_EX_LOG_MAX_BYTES" to "big", "IRIS_EX_LOG_FILES" to "x", "IRIS_EX_STDOUT_MAX_BYTES" to "y")))
    }

    // ── 파일과 회전 ─────────────────────────────

    @Test
    fun theLogFileRotatesAtTheSizeLimit() {
        val dir = tempDir("log")
        val log = LogFile(File(dir, "iris.log"), maxBytes = 100, files = 2)
        repeat(20) { log.append("line %02d ".format(it) + "x".repeat(21)) } // 줄마다 30바이트

        assertEquals(setOf("iris.log", "iris.log.1", "iris.log.2"), dir.list()!!.toSet())
        for (name in dir.list()!!) assertTrue(name, File(dir, name).length() <= 100)
        assertTrue(File(dir, "iris.log").readText().contains("line 19"))
        assertTrue(File(dir, "iris.log.1").readText().contains("line 17"))
        assertFalse(dir.listFiles()!!.any { it.readText().contains("line 00") }) // 가장 오래된 것은 지워졌다
        assertEquals(6L, log.rotations)
        assertEquals(600L, log.bytesWritten)
        assertEquals(OWNER_READ_WRITE, permissionsOf(File(dir, "iris.log")))
    }

    @Test
    fun aLineLongerThanTheLimitStillGetsWritten() {
        val dir = tempDir("log-long")
        val log = LogFile(File(dir, "iris.log"), maxBytes = 10, files = 1)
        log.append("x".repeat(50))
        log.append("y".repeat(50))
        assertEquals("y".repeat(50) + "\n", File(dir, "iris.log").readText())
        assertEquals("x".repeat(50) + "\n", File(dir, "iris.log.1").readText())
    }

    @Test
    fun writeErrorsAreCountedNotThrown() {
        val log = LogFile(File(tempDir("log-err"), "missing/iris.log"), maxBytes = 1000, files = 1)
        log.append("hello")
        assertEquals(1L, log.errors)
        assertTrue(log.lastError!!.contains("iris.log"))
        assertEquals(0L, log.bytesWritten)
    }

    // ── 버퍼 ─────────────────────────────

    @Test
    fun theRingStaysBoundedAndPagesBySeq() {
        val ring = LogRing(5)
        assertEquals(LogPage(emptyList(), 0, more = false, gap = false), ring.since(0, 10))

        repeat(12) { ring.add(it.toLong(), "INFO", "m$it", if (it % 2 == 0) "req$it" else null) }
        assertEquals(5, ring.size)
        assertEquals(12L, ring.lastSeq)

        val all = ring.since(0, 100)
        assertEquals((8L..12L).toList(), all.entries.map { it.seq })
        assertTrue(all.gap) // 1~7 은 이미 밀려났다
        assertFalse(all.more)
        assertEquals(12L, all.next)
        assertNull(all.entries.last().request_id)
        assertEquals("req10", all.entries[3].request_id)

        val page = ring.since(9, 1)
        assertEquals(listOf(10L), page.entries.map { it.seq })
        assertTrue(page.more)
        assertFalse(page.gap)
        assertEquals(10L, page.next)

        assertEquals(LogPage(emptyList(), 12, more = false, gap = false), ring.since(12, 10))
    }

    @Test
    fun longMessagesAreCutInTheRing() {
        val ring = LogRing(1)
        ring.add(0, "INFO", "z".repeat(5000), null)
        assertEquals(LogRing.MAX_MESSAGE_CHARS, ring.since(0, 1).entries.single().message.length)
    }

    // ── 묶음 ─────────────────────────────

    @Test
    fun aLineGoesToTheRingTheFileAndStdout() {
        val dir = tempDir("hub")
        var rid: String? = "abc123"
        val ring = LogRing(10)
        val file = LogFile(File(dir, "iris.log"), 10_000, 1)
        val hub = LogHub(LogFilter(false, setOf(referer)), file, ring, stdoutMaxBytes = 0, requestId = { rid }, clock = { 0L })

        assertEquals("referer=<redacted ${SenderTracker.hashOf(referer)}>", hub.line("INFO", "referer=$referer"))
        rid = null
        assertEquals("plain", hub.line("ERROR", "plain"))
        assertEquals("  ", hub.line("INFO", "  ")) // 빈 줄은 넘기기만 한다

        assertEquals(2, ring.size)
        assertEquals(
            "1970-01-01T00:00:00Z INFO [abc123] referer=<redacted ${SenderTracker.hashOf(referer)}>\n" +
                "1970-01-01T00:00:00Z ERROR plain\n",
            File(dir, "iris.log").readText()
        )
        val info = hub.info()
        assertEquals(File(dir, "iris.log").path, info.file)
        assertEquals(2L, ring.lastSeq)
        assertEquals(LogInfo(info.file, info.bytes_written, 0, 0, null, 2, 10, 2, false), info)
        assertFalse(hub.infoJson().toString().contains(referer))
    }

    @Test
    fun stdoutStopsAtItsLimitWithOneNotice() {
        val hub = LogHub(LogFilter(false, emptySet()), null, LogRing(10), stdoutMaxBytes = 10, requestId = { null })
        assertEquals("12345", hub.line("INFO", "12345"))
        assertEquals("Iris-EX: stdout limit (10 bytes) reached — further lines only in GET /ex/logs", hub.line("INFO", "67890"))
        assertNull(hub.line("INFO", "more"))
        assertEquals(3, hub.ring.size) // 버퍼에는 계속 남는다
        assertEquals(LogInfo(null, 0, 0, 0, null, 3, 10, 3, true), hub.info())

        val withFile = LogHub(LogFilter(false, emptySet()), LogFile(File(tempDir("cap"), "iris.log"), 1000, 1), LogRing(1), 1, { null })
        assertTrue(withFile.line("INFO", "abc")!!.endsWith("iris.log"))
    }

    @Test
    fun buildFollowsTheConfig() {
        val dir = tempDir("build")
        assertNull(ExLog.build(LogConfig.from(envOf("IRIS_EX_LOG" to "off")), { dir }).file)
        assertNull(ExLog.build(LogConfig.from(envOf()), { null }).file)
        assertEquals(File(dir, "iris.log"), ExLog.build(LogConfig.from(envOf()), { dir }).file!!.file)
    }

    // ── 스트림 ─────────────────────────────

    @Test
    fun theStreamSplitsLinesAndPassesTheFilteredText() {
        val sink = ByteArrayOutputStream()
        val seen = ArrayList<String>()
        val stream = LineFilterStream(PrintStream(sink, true), { false }) { line ->
            seen.add(line)
            if (line == "drop") null else line.uppercase()
        }
        stream.println("hello")
        stream.print("crlf\r\n")
        stream.println("drop")
        // 여러 번에 나뉘어 온 한글 한 글자 (UTF-8 3바이트)
        val bytes = "가\n".toByteArray()
        stream.write(bytes, 0, 1)
        stream.write(bytes, 1, 2)
        stream.write('\n'.code)
        stream.print("tail")
        assertEquals(listOf("hello", "crlf", "drop"), seen.take(3))
        stream.flush()
        stream.flush() // 남은 것이 없으면 아무것도 하지 않는다

        assertEquals(listOf("hello", "crlf", "drop", "가", "tail"), seen)
        assertEquals("HELLO\nCRLF\n가\nTAIL\n", sink.toString(Charsets.UTF_8))
    }

    @Test
    fun multilineWebhookBodiesAreOmittedLineByLine() {
        val sink = ByteArrayOutputStream()
        val filter = LogFilter(bodies = false, secrets = emptySet())
        val stream = LineFilterStream(PrintStream(sink, true), filter::isBodyStart) { filter.apply(it) }

        // JDK: 본문과 줄바꿈을 한 번에
        stream.println("HTTP Response Body: <html>\n<p>안녕 비밀</p>\n</html>")
        // Android: 본문을 쓰고 줄바꿈을 따로
        stream.print("JSON Data being sent: {\n\"msg\": \"둘째 줄 비밀\"\n}")
        stream.write('\n'.code)
        // 본문 뒤에 따로 찍힌 줄은 그대로
        stream.println("HTTP Response Code: 200")
        stream.print("HTTP Response Body: tail\nsecret-partial")
        stream.flush()
        stream.println("after flush")

        val text = sink.toString(Charsets.UTF_8)
        assertFalse(text, text.contains("비밀"))
        assertFalse(text, text.contains("secret"))
        assertEquals(
            listOf(
                "HTTP Response Body: <omitted 7 chars>", LogFilter.BODY_CONTINUATION, LogFilter.BODY_CONTINUATION,
                "JSON Data being sent: <omitted 2 chars>", LogFilter.BODY_CONTINUATION, LogFilter.BODY_CONTINUATION,
                "HTTP Response Code: 200",
                "HTTP Response Body: <omitted 5 chars>", LogFilter.BODY_CONTINUATION,
                "after flush"
            ),
            text.trimEnd('\n').split('\n')
        )
        assertFalse(LogFilter(bodies = true, secrets = emptySet()).isBodyStart("HTTP Response Body: x"))
    }

    @Test
    fun anExistingLogFileIsMadeOwnerOnlyOnce() {
        val dir = tempDir("log-perm")
        val target = File(dir, "iris.log")
        target.writeText("from an older run\n")
        target.setReadable(true, false)
        val log = LogFile(target, maxBytes = 1000, files = 1)
        log.append("x")
        assertEquals(OWNER_READ_WRITE, permissionsOf(target))
    }

    // ── 요청 ID ─────────────────────────────

    @Test
    fun requestIdsAreAcceptedOnlyWhenSafe() {
        assertEquals("abc-123_x.y", ExLog.acceptRequestId("abc-123_x.y"))
        assertNull(ExLog.acceptRequestId(null))
        assertNull(ExLog.acceptRequestId("has space"))
        assertNull(ExLog.acceptRequestId("x".repeat(65)))
        assertTrue(Regex("^[0-9a-f]{16}$").matches(ExLog.newRequestId()))
    }
}
