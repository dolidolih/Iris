package party.qwer.iris.ex

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import party.qwer.iris.RuntimeLog
import party.qwer.iris.model.ProcessStatusResponse
import java.io.File

/** `/ex/logs`, `/ex/sender/refresh`, `/ex/info` 구역, 요청 ID — upstream IrisServer 와 같은 순서로 붙인다. */
class ExDiagnosticsTest {
    private val token = "test-token-0123456789"
    private val ring = LogRing(50)
    private var referer = "ref-diag-0001"
    private val sender = SenderTracker(sources = { emptyList() }, readReferer = { referer })

    private fun deps(sections: () -> Map<String, kotlinx.serialization.json.JsonElement> = { emptyMap() }): ExDeps {
        val env = envOf("IRIS_TOKEN" to token)
        return ExDeps(
            env = env,
            auth = TokenAuth(env, { null }),
            tls = TlsSetup(env, { null }),
            asset = { File("src/main/assets", it).readText() },
            pollingRateMs = { 100 },
            botId = { 1L },
            sections = sections,
            logRing = ring,
            sender = sender,
            replies = testTracker()
        )
    }

    private fun withServer(deps: ExDeps = deps(), block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        application {
            install(ContentNegotiation) { json() }
            install(WebSockets) // ExServer.routes 의 /ex/ws
            ExServer.install(this, deps)
            routing {
                ExServer.routes(this, deps)
                // 요청을 처리하는 동안 찍힌 줄에 붙는 ID
                get("/rid") { call.respondText(ExLog.requestId.get().toString()) }
                // upstream /process-status 와 같은 응답 객체
                get("/status") {
                    call.respond(ProcessStatusResponse(logs = listOf(RuntimeLog.Entry(1, "INFO", "Iris", "IrisServer: NotificationReferer extracted: $STATUS_SECRET"))))
                }
            }
        }
        block(client)
    }

    private suspend fun HttpClient.authed(path: String) = get(path) { header(IrisAuth.HEADER, token) }

    @Test
    fun logsAndRefreshNeedTheToken() = withServer { client ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/ex/logs").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/ex/logs?since=0&token=wrong-token-0000").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/ex/sender/refresh").status)
        assertEquals(0L, sender.info().refreshes)
    }

    @Test
    fun logsArePagedAndBounded() = withServer { client ->
        repeat(30) { ring.add(it.toLong(), "INFO", "line $it", null) }

        val first = Json.parseToJsonElement(client.authed("/ex/logs?limit=10").bodyAsText()).jsonObject
        assertEquals(10, first["entries"]!!.jsonArray.size)
        assertEquals(10L, first["next"]!!.jsonPrimitive.long)
        assertEquals("true", first["more"]!!.jsonPrimitive.content)

        val rest = Json.parseToJsonElement(client.authed("/ex/logs?since=10").bodyAsText()).jsonObject
        assertEquals(20, rest["entries"]!!.jsonArray.size)
        assertEquals("line 10", rest["entries"]!!.jsonArray[0].jsonObject["message"]!!.jsonPrimitive.content)

        // 이상한 값은 기본값·한도로
        repeat(600) { ring.add(0, "INFO", "x", null) }
        val capped = Json.parseToJsonElement(client.authed("/ex/logs?limit=100000&since=-4").bodyAsText()).jsonObject
        assertEquals(50, capped["entries"]!!.jsonArray.size) // 버퍼 크기
        assertEquals("true", capped["gap"]!!.jsonPrimitive.content)
        val defaults = Json.parseToJsonElement(client.authed("/ex/logs?limit=abc&since=abc").bodyAsText()).jsonObject
        assertEquals(50, defaults["entries"]!!.jsonArray.size)
        assertEquals(1, Json.parseToJsonElement(client.authed("/ex/logs?limit=0").bodyAsText()).jsonObject["entries"]!!.jsonArray.size)
    }

    @Test
    fun theLimitIsCappedAtTheMaximum() = withServer { client ->
        val big = LogRing(1000)
        repeat(1000) { big.add(0, "INFO", "x", null) }
        val page = big.since(0, ExDiagnostics.MAX_LIMIT)
        assertEquals(ExDiagnostics.MAX_LIMIT, page.entries.size)
        assertEquals(HttpStatusCode.OK, client.authed("/ex/logs").status)
    }

    @Test
    fun refreshRereadsAndReportsOnlyAHash() = withServer { client ->
        sender.referer("startup")
        referer = "ref-diag-0002"
        val response = client.post("/ex/sender/refresh") { header(IrisAuth.HEADER, token) }
        assertEquals(HttpStatusCode.OK, response.status)
        val text = response.bodyAsText()
        assertFalse(text.contains("ref-diag-0002"))
        val body = Json.parseToJsonElement(text).jsonObject
        assertEquals(SenderTracker.hashOf("ref-diag-0002"), body["referer_hash"]!!.jsonPrimitive.content)
        assertEquals("api", body["last_refresh_reason"]!!.jsonPrimitive.content)
        assertEquals(1, body["referer_changes"]!!.jsonPrimitive.int)
    }

    @Test
    fun infoCarriesRegisteredSectionsButNotOverTheBaseFields() {
        val sections = mapOf("sender" to buildJsonObject { put("x", JsonPrimitive(1)) }, "name" to JsonPrimitive("spoofed"))
        withServer(deps { sections }) { client ->
            val info = Json.parseToJsonElement(client.authed("/ex/info").bodyAsText()).jsonObject
            assertEquals("Iris-EX", info["name"]!!.jsonPrimitive.content)
            assertEquals(1, info["sender"]!!.jsonObject["x"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun sectionsAreCollectedAndAFailingOneIsContained() {
        ExInfoSections.register("test-ok") { JsonPrimitive("fine") }
        ExInfoSections.register("test-bad") { throw IllegalStateException("broken") }
        val snapshot = ExInfoSections.snapshot()
        assertEquals(JsonPrimitive("fine"), snapshot["test-ok"])
        assertEquals("java.lang.IllegalStateException: broken", (snapshot["test-bad"] as JsonObject)["error"]!!.jsonPrimitive.content)
        ExInfoSections.unregister("test-ok")
        ExInfoSections.unregister("test-bad")
        assertFalse(ExInfoSections.snapshot().containsKey("test-ok"))
    }

    @Test
    fun processStatusLogsHideSecrets() = withServer { client ->
        ExLog.addSecret(STATUS_SECRET)
        val body = client.authed("/status").bodyAsText()
        assertFalse(body.contains(STATUS_SECRET))
        assertTrue(body.contains("<redacted ${SenderTracker.hashOf(STATUS_SECRET)}>"))
        // 다른 응답은 건드리지 않는다
        assertTrue(client.authed("/rid").bodyAsText().isNotEmpty())
    }

    @Test
    fun redactStatusKeepsEverythingButSecrets() {
        val status = ProcessStatusResponse(
            port = 3000,
            logs = listOf(
                RuntimeLog.Entry(1, "INFO", "Iris", "referer=$STATUS_SECRET"),
                RuntimeLog.Entry(2, "ERROR", "Iris", "JSON Data being sent: {\"msg\":\"hi\"}")
            )
        )
        val out = ExLog.redactStatus(status, setOf(STATUS_SECRET))
        assertEquals(3000, out.port)
        assertEquals("referer=<redacted ${SenderTracker.hashOf(STATUS_SECRET)}>", out.logs[0].message)
        assertEquals(status.logs[1], out.logs[1])
        assertEquals(status, ExLog.redactStatus(status, emptySet()))
    }

    @Test
    fun everyResponseCarriesARequestId() = withServer { client ->
        val generated = client.authed("/rid")
        val id = generated.headers[ExLog.REQUEST_ID_HEADER]!!
        assertEquals(id, generated.bodyAsText())

        val given = client.get("/rid") { header(IrisAuth.HEADER, token); header(ExLog.REQUEST_ID_HEADER, "bot-42") }
        assertEquals("bot-42", given.headers[ExLog.REQUEST_ID_HEADER])
        assertEquals("bot-42", given.bodyAsText())

        val unsafe = client.get("/rid") { header(IrisAuth.HEADER, token); header(ExLog.REQUEST_ID_HEADER, "a b") }
        assertNotEquals("a b", unsafe.headers[ExLog.REQUEST_ID_HEADER])
        // 거절된 요청에도 붙는다
        assertTrue(client.get("/ex/logs").headers.contains(ExLog.REQUEST_ID_HEADER))
    }

    @Test
    fun startWiresSenderKakaoWatchAndAutoRefresh() {
        var polls = 0
        val kakao = KakaoWatch({ polls++; null }, { null }, { null }, { null }, {}, { 0 }, {})
        ExInfoSections.unregister(AutoRefresher.SECTION)
        val auto = AutoRefresher({}, { it.run() }, log = {})
        ExDiagnostics.start({ 99L }, envOf("IRIS_EX_KAKAO_POLL_MS" to "off"), sender, kakao, auto)
        assertEquals("99", sender.info().recipient_id)
        assertEquals("start", sender.info().last_refresh_reason)
        assertEquals(1, polls)
        assertTrue(ExInfoSections.snapshot().containsKey(AutoRefresher.SECTION))
    }

    private companion object {
        const val STATUS_SECRET = "status-referer-secret-77"
    }
}
