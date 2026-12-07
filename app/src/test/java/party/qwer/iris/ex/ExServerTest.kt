package party.qwer.iris.ex

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.engine.ConnectorType
import io.ktor.server.engine.EngineSSLConnectorConfig
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 인증 인터셉터와 Iris-EX 경로를 Ktor 테스트 호스트로 확인한다 (소켓을 열지 않는다).
 *
 * upstream `IrisServer` 와 같은 순서로 붙인다: ContentNegotiation → `ExServer.install` → routing.
 * `/secret` 은 upstream 의 `/aot`·`/query` 같은 보호 대상 경로를 대신한다.
 */
class ExServerTest {
    private val token = "test-token-0123456789"

    /** 실제 자산 파일을 읽는다 — 단위 테스트의 작업 폴더는 `app/` 이다. */
    private val assets: (String) -> String = { File("src/main/assets", it).readText() }

    private fun deps(
        vararg env: Pair<String, String>,
        tlsDir: File? = null,
        pollingRateMs: Long = 100,
        tokenFile: File? = null,
        // 감시를 걸지 않은 상태 — 기기 밖이거나 inotify 가 실패한 데몬과 같다.
        realtime: RealtimeWatch = RealtimeWatch(envOf()) { _, _ -> error("no file watch in this test") },
        // 다른 테스트가 등록한 구역(ExInfoSections)에 따라 결과가 달라지지 않게 비워 둔다.
        sections: () -> Map<String, JsonElement> = { emptyMap() },
        replies: ReplyTracker = testTracker()
    ): ExDeps {
        val lookup = envOf(*env)
        return ExDeps(
            env = lookup,
            auth = TokenAuth(lookup, { tokenFile }),
            tls = TlsSetup(lookup, { tlsDir }),
            asset = assets,
            pollingRateMs = { pollingRateMs },
            botId = { 1234567890123456789L },
            realtime = realtime,
            sections = sections,
            replies = replies
        )
    }

    private fun withServer(deps: ExDeps, block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        application {
            install(ContentNegotiation) { json() }
            install(WebSockets)
            ExServer.install(this, deps)
            routing {
                ExServer.routes(this, deps)
                get("/dashboard") { call.respondText(ExServer.dashboardHtml(deps), ContentType.Text.Html) }
                get("/secret") { call.respondText("secret") }
                post("/secret") { call.respondText("secret") }
            }
        }
        block(createClient { followRedirects = false })
    }

    private suspend fun HttpResponse.jsonBody(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun assertUnauthorizedJson(response: HttpResponse) {
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
        val body = response.jsonBody()
        assertEquals(false, body["status"]!!.jsonPrimitive.boolean)
        assertEquals("unauthorized", body["message"]!!.jsonPrimitive.content)
    }

    @Test
    fun requestsWithoutATokenGetJson401() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        assertUnauthorizedJson(client.get("/secret"))
        assertUnauthorizedJson(client.post("/secret"))
        assertUnauthorizedJson(client.get("/ex/info"))
        assertUnauthorizedJson(client.get("/no/such/route"))
        // 브라우저 화면이 아닌 /dashboard 하위 경로와 POST 도 JSON 이다.
        assertUnauthorizedJson(client.get("/dashboard/status"))
        assertUnauthorizedJson(client.post("/dashboard"))
    }

    @Test
    fun wrongTokensAreRejectedHoweverTheyArrive() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        assertUnauthorizedJson(client.get("/secret") { header(IrisAuth.HEADER, "wrong-token-0123456789") })
        assertUnauthorizedJson(client.get("/secret") { header(HttpHeaders.Authorization, "Bearer wrong-token-0123456789") })
        assertUnauthorizedJson(client.get("/secret") { header(HttpHeaders.Authorization, "Basic $token") })
        assertUnauthorizedJson(client.get("/secret?token=wrong-token-0123456789"))
        assertUnauthorizedJson(client.get("/secret") { header(HttpHeaders.Cookie, "${IrisAuth.COOKIE}=wrong-token-0123456789") })
    }

    @Test
    fun theTokenIsAcceptedFromHeaderBearerQueryAndCookie() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        val responses = listOf(
            client.get("/secret") { header(IrisAuth.HEADER, token) },
            client.get("/secret") { header(HttpHeaders.Authorization, "Bearer $token") },
            client.get("/secret?token=$token"),
            client.get("/secret") { header(HttpHeaders.Cookie, "${IrisAuth.COOKIE}=$token") },
            client.post("/secret") { header(IrisAuth.HEADER, token) }
        )
        for (response in responses) {
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("secret", response.bodyAsText())
            // 쿠키는 대시보드 화면으로 들어올 때만 심는다.
            assertNull(response.headers[HttpHeaders.SetCookie])
        }
    }

    @Test
    fun aWrongHeaderIsNotRescuedByAValidQueryToken() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        // 우선순위: Authorization → X-Iris-Token → ?token= → 쿠키. 앞의 것이 틀리면 뒤의 것으로 넘어가지 않는다.
        val response = client.get("/secret?token=$token") { header(IrisAuth.HEADER, "wrong-token-0123456789") }
        assertUnauthorizedJson(response)
    }

    @Test
    fun healthzIsOpenAndSaysNothing() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        val response = client.get(IrisAuth.HEALTH_PATH)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("ok", response.bodyAsText())
    }

    @Test
    fun dashboardWithoutATokenShowsTheLoginPage() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        for (path in listOf("/dashboard", "/dashboard/", "/dashboard?token=wrong-token-0123456789")) {
            val response = client.get(path)
            assertEquals(path, HttpStatusCode.Unauthorized, response.status)
            assertEquals(path, ContentType.Text.Html, response.contentType()?.withoutParameters())
            assertEquals(path, assets("ex/login.html"), response.bodyAsText())
            assertNull(path, response.headers[HttpHeaders.SetCookie])
        }
    }

    @Test
    fun dashboardTokenInTheUrlBecomesACookieAndARedirect() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        val response = client.get("/dashboard?token=$token")

        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals("/dashboard", response.headers[HttpHeaders.Location])
        val cookie = response.headers[HttpHeaders.SetCookie]!!
        val parts = cookie.split(";").map { it.trim() }
        assertEquals("${IrisAuth.COOKIE_PLAIN}=$token", parts[0])
        assertTrue(cookie, parts.contains("Path=/"))
        assertTrue(cookie, parts.contains("HttpOnly"))
        assertTrue(cookie, parts.contains("SameSite=Strict"))
        // 평문 HTTP 에서는 Secure 를 붙이지 않는다 (붙이면 브라우저가 쿠키를 돌려보내지 않는다).
        assertFalse(cookie, parts.contains("Secure"))

        // 그 쿠키로 다시 오면 대시보드가 나온다.
        val page = client.get("/dashboard") { header(HttpHeaders.Cookie, parts[0]) }
        assertEquals(HttpStatusCode.OK, page.status)
        assertEquals(assets("ex/dashboard.html"), page.bodyAsText())
        assertNull(page.headers[HttpHeaders.SetCookie])
    }

    @Test
    fun cookieIsSecureOnlyForHttpsRequests() = withServer(deps("IRIS_TOKEN" to token, "IRIS_TLS" to "on")) { client ->
        val overTls = client.get("https://localhost/dashboard?token=$token").headers[HttpHeaders.SetCookie]!!
        assertTrue(overTls, overTls.split(";").map { it.trim() }.contains("Secure"))
        assertTrue(overTls, overTls.startsWith("${IrisAuth.COOKIE}="))

        // TLS 가 켜져 있어도 평문 포트(IRIS_TLS_PLAIN_PORT)로 들어온 요청에는 붙이지 않는다.
        val overPlain = client.get("http://localhost/dashboard?token=$token").headers[HttpHeaders.SetCookie]!!
        assertFalse(overPlain, overPlain.split(";").map { it.trim() }.contains("Secure"))
        // 이름이 달라서, 먼저 심긴 Secure 쿠키가 평문 로그인을 막지 않는다.
        assertTrue(overPlain, overPlain.startsWith("${IrisAuth.COOKIE_PLAIN}="))
    }

    @Test
    fun exInfoHasTheDocumentedShape() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        val response = client.get("/ex/info") { header(IrisAuth.HEADER, token) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
        val text = response.bodyAsText()
        assertFalse(text.contains(token))
        val info = Json.parseToJsonElement(text).jsonObject

        assertEquals(
            setOf("name", "version", "auth", "tls", "realtime", "query_write_enabled", "bot_id", "send"),
            info.keys
        )
        assertEquals("Iris-EX", info["name"]!!.jsonPrimitive.content)
        assertEquals(ExVersion.VERSION, info["version"]!!.jsonPrimitive.content)
        assertEquals(mapOf("enabled" to "true", "source" to "env"), info["auth"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        assertEquals(false, info["tls"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        // 64비트 ID 는 JavaScript 에서 깨지지 않게 문자열이다.
        assertTrue(info["bot_id"]!!.jsonPrimitive.isString)
        assertEquals("1234567890123456789", info["bot_id"]!!.jsonPrimitive.content)
        assertEquals(QueryGuard.writeAllowed, info["query_write_enabled"]!!.jsonPrimitive.boolean)

        val realtime = info["realtime"]!!.jsonObject
        assertTrue(realtime.keys.containsAll(setOf("mode", "active", "effective_poll_ms", "events", "pokes")))
        // 파일 감시가 걸려 있지 않으므로 설정한 폴링 간격 그대로다.
        assertEquals(false, realtime["active"]!!.jsonPrimitive.boolean)
        assertEquals(100L, realtime["effective_poll_ms"]!!.jsonPrimitive.long)
        assertTrue(realtime["mode"]!!.jsonPrimitive.content.startsWith("polling"))
    }

    @Test
    fun exInfoReportsTheCertificateWhenTlsIsOn() {
        val dir = tempDir("tls")
        val deps = deps("IRIS_TOKEN" to token, "IRIS_TLS" to "on", "IRIS_TLS_PLAIN_PORT" to "3001", tlsDir = dir)

        val info = ExServer.info(deps)

        val material = deps.tls.material()!!
        assertEquals(ExTlsInfo(true, "self-signed", material.fingerprintSha256, material.notAfterMs, 3001), info.tls)
    }

    @Test
    fun exInfoOmitsCertificateFieldsWhenTlsIsOff() = withServer(deps("IRIS_TOKEN" to token)) { client ->
        val tls = client.get("/ex/info") { header(IrisAuth.HEADER, token) }.jsonBody()["tls"]!!.jsonObject
        for (key in listOf("source", "fingerprint_sha256", "not_after_ms", "plain_port")) {
            assertTrue(key, tls[key] == null || tls[key] is JsonNull)
        }
    }

    @Test
    fun unsetPollingRateIsReportedAsOneSecond() {
        assertEquals(1000L, ExServer.info(deps("IRIS_TOKEN" to token, pollingRateMs = 0)).realtime.effective_poll_ms)
        assertEquals(250L, ExServer.info(deps("IRIS_TOKEN" to token, pollingRateMs = 250)).realtime.effective_poll_ms)
    }

    @Test
    fun exInfoReportsALiveFileWatch() {
        val dir = tempDir("realtime")
        lateinit var fileChanged: (String?) -> Unit
        val realtime = RealtimeWatch(envOf()) { _, onFile -> fileChanged = onFile; DirWatcher {} }
        val deps = deps("IRIS_TOKEN" to token, realtime = realtime)

        val idle = ExServer.info(deps).realtime
        assertEquals(ExRealtimeInfo("polling (watch failed)", false, 100, null, 0, 0, null, null), idle)

        assertTrue(realtime.start(dir.path) {})
        fileChanged("KakaoTalk.db-wal")
        realtime.pokes.incrementAndGet()
        val live = ExServer.info(deps).realtime

        assertEquals("inotify", live.mode)
        assertTrue(live.active)
        // 감시 중에는 폴링이 안전망 간격으로 늦춰진다.
        assertEquals(RealtimePolicy.DEFAULT_FALLBACK_MS, live.effective_poll_ms)
        assertEquals(dir.path, live.watched_dir)
        assertEquals(1L, live.events)
        assertEquals(1L, live.pokes)
        assertEquals(realtime.lastEventAtMs, live.last_event_at_ms)
        assertNull(live.error)

        assertFalse(realtime.start("/nonexistent/iris-ex-test") {})
        assertTrue(ExServer.info(deps).realtime.error!!.startsWith("not a directory"))
    }

    @Test
    fun exInfoJsonRoundTripsAndOptionalFieldsMayBeAbsent() {
        // 대시보드와 클라이언트가 읽는 필드 이름이 계약이다 — 이름이 바뀌면 여기서 깨진다.
        val full = ExInfoResponse(
            name = "Iris-EX",
            version = "0.1.0",
            auth = ExAuthInfo(enabled = true, source = "file"),
            tls = ExTlsInfo(true, "self-signed", "AB:CD", 4102444800000, 3001),
            realtime = ExRealtimeInfo("inotify", true, 1000, "/data/db", 7, 5, 1700000000000, null),
            query_write_enabled = false,
            bot_id = "1234567890123456789",
            send = testTracker().info()
        )
        val compact = Json.encodeToString(ExInfoResponse.serializer(), full)
        assertEquals(full, Json.decodeFromString(ExInfoResponse.serializer(), compact))
        assertFalse(compact.contains("\"error\""))
        val everything = Json { encodeDefaults = true }.encodeToString(ExInfoResponse.serializer(), full)
        assertTrue(everything.contains("\"error\":null"))
        assertEquals(full, Json.decodeFromString(ExInfoResponse.serializer(), everything))

        assertEquals(ExTlsInfo(enabled = false), Json.decodeFromString(ExTlsInfo.serializer(), """{"enabled":false}"""))
        assertEquals(ExTlsInfo(false, null, null, null, null), ExTlsInfo(enabled = false))
        // 값이 없는 선택 필드는 응답에서 빠진다 (ktor 의 기본 Json 설정).
        assertEquals("""{"enabled":false}""", Json.encodeToString(ExTlsInfo.serializer(), ExTlsInfo(enabled = false)))
        assertEquals(
            """{"mode":"inotify","active":true,"effective_poll_ms":1000,"events":2,"pokes":1}""",
            Json.encodeToString(ExRealtimeInfo.serializer(), ExRealtimeInfo("inotify", true, 1000, null, 2, 1, null, null))
        )
        assertEquals(
            ExRealtimeInfo(mode = "inotify", active = true, effective_poll_ms = 1000, events = 2, pokes = 1),
            Json.decodeFromString(
                ExRealtimeInfo.serializer(),
                """{"mode":"inotify","active":true,"effective_poll_ms":1000,"events":2,"pokes":1}"""
            )
        )
        assertEquals(
            ExAuthInfo(false, "none"),
            Json.decodeFromString(ExAuthInfo.serializer(), """{"source":"none","enabled":false}""")
        )
        // 필수 필드가 빠진 응답은 읽지 않는다.
        assertTrue(runCatching { Json.decodeFromString(ExAuthInfo.serializer(), """{"enabled":true}""") }.isFailure)
        assertTrue(runCatching { Json.decodeFromString(ExTlsInfo.serializer(), "{}") }.isFailure)
        assertTrue(runCatching { Json.decodeFromString(ExRealtimeInfo.serializer(), """{"mode":"inotify"}""") }.isFailure)
        assertTrue(runCatching { Json.decodeFromString(ExInfoResponse.serializer(), """{"name":"Iris-EX"}""") }.isFailure)
    }

    @Test
    fun withoutAUsableTokenEverythingButHealthzIsClosed() = withServer(deps()) { client ->
        // 토큰을 둘 곳이 없다(env 없음, 파일 위치 없음) — 열어 두는 쪽으로 넘어가지 않는다.
        assertUnauthorizedJson(client.get("/secret"))
        assertUnauthorizedJson(client.get("/secret") { header(IrisAuth.HEADER, token) })
        assertEquals(HttpStatusCode.Unauthorized, client.get("/dashboard?token=$token").status)
        assertEquals(HttpStatusCode.OK, client.get(IrisAuth.HEALTH_PATH).status)
    }

    @Test
    fun generatedTokenFromTheFileOpensTheServer() {
        val file = File(tempDir("auth"), "token")
        withServer(deps(tokenFile = file)) { client ->
            assertUnauthorizedJson(client.get("/secret"))
            val generated = file.readText().trim()
            assertEquals(HttpStatusCode.OK, client.get("/secret") { header(IrisAuth.HEADER, generated) }.status)
            val info = client.get("/ex/info") { header(IrisAuth.HEADER, generated) }
            assertEquals("generated", info.jsonBody()["auth"]!!.jsonObject["source"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun authOffLeavesEverythingOpenAndSetsNoCookie() = withServer(deps("IRIS_AUTH" to "off")) { client ->
        assertEquals("secret", client.get("/secret").bodyAsText())
        val page = client.get("/dashboard?token=anything")
        assertEquals(HttpStatusCode.OK, page.status)
        assertNull(page.headers[HttpHeaders.SetCookie])
        val info = client.get("/ex/info").jsonBody()
        assertEquals(false, info["auth"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
    }

    // ── 엔진 커넥터 ─────────────────────────────────────────────

    @Test
    fun bindHostDefaultsToAllInterfaces() {
        assertEquals("0.0.0.0", ExServer.bindHost(envOf()))
        assertEquals("0.0.0.0", ExServer.bindHost(envOf("IRIS_BIND_HOST" to "  ")))
        assertEquals("127.0.0.1", ExServer.bindHost(envOf("IRIS_BIND_HOST" to " 127.0.0.1 ")))
    }

    @Test
    fun plainHttpConnectorWhenTlsIsOff() {
        val config = NettyApplicationEngine.Configuration()
        ExServer.configureEngine(config, 3000, deps("IRIS_TOKEN" to token, "IRIS_BIND_HOST" to "127.0.0.1"))

        val connector = config.connectors.single()
        assertEquals(ConnectorType.HTTP, connector.type)
        assertEquals("127.0.0.1", connector.host)
        assertEquals(3000, connector.port)
    }

    @Test
    fun tlsReplacesThePlainConnector() {
        val config = NettyApplicationEngine.Configuration()
        ExServer.configureEngine(config, 3000, deps("IRIS_TOKEN" to token, "IRIS_TLS" to "on", tlsDir = tempDir("tls")))

        val connector = config.connectors.single()
        assertEquals(ConnectorType.HTTPS, connector.type)
        assertEquals("0.0.0.0", connector.host)
        assertEquals(3000, connector.port)
        assertEquals(IrisTls.KEY_ALIAS, (connector as EngineSSLConnectorConfig).keyAlias)
        assertFalse(config.enableHttp2)
    }

    @Test
    fun plainPortIsOpenedOnlyWhenAskedFor() {
        val both = NettyApplicationEngine.Configuration()
        ExServer.configureEngine(
            both, 3000,
            deps("IRIS_TOKEN" to token, "IRIS_TLS" to "on", "IRIS_TLS_PLAIN_PORT" to "3001", tlsDir = tempDir("tls"))
        )
        assertEquals(
            listOf(ConnectorType.HTTPS to 3000, ConnectorType.HTTP to 3001),
            both.connectors.map { it.type to it.port }
        )

        // 평문 포트를 TLS 포트와 같게 주면 무시한다 — 같은 포트에 두 번 열 수 없다.
        val same = NettyApplicationEngine.Configuration()
        ExServer.configureEngine(
            same, 3000,
            deps("IRIS_TOKEN" to token, "IRIS_TLS" to "on", "IRIS_TLS_PLAIN_PORT" to "3000", tlsDir = tempDir("tls"))
        )
        assertEquals(listOf(ConnectorType.HTTPS to 3000), same.connectors.map { it.type to it.port })
    }

    @Test
    fun tlsWithoutACertificateRefusesToStart() {
        val config = NettyApplicationEngine.Configuration()
        val error = runCatching {
            ExServer.configureEngine(config, 3000, deps("IRIS_TOKEN" to token, "IRIS_TLS" to "on", tlsDir = null))
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException && error.message!!.contains("IRIS_TLS=on"))
        // 평문으로 넘어가지 않는다.
        assertTrue(config.connectors.isEmpty())
    }
}
