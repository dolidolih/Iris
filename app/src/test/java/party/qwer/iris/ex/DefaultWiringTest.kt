package party.qwer.iris.ex

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.engine.ConnectorType
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import party.qwer.iris.Configurable
import party.qwer.iris.Replier
import party.qwer.iris.WorkDirs
import java.io.File

/**
 * 데몬이 실제로 쓰는 기본 연결을 확인한다 — upstream 의 연결 지점이 부르는 모양 그대로
 * (`ExServer.install(this)`, `ExServer.routes(this)`, `ExServer.dashboardHtml()`,
 * `ExServer.configureEngine(this, port)`), 가짜를 넣지 않고.
 *
 * 다른 테스트는 [ExDeps] 에 가짜 환경변수·임시 폴더를 넣는다. 여기서는 [ExDeps.default] 가
 * 프로세스 환경변수, 작업 폴더([WorkDirs]), 클래스패스의 `assets/`, [Configurable] 에 제대로 닿는지를 본다.
 * Gradle 은 단위 테스트에 `IRIS_WORK_DIR`·`IRIS_CONFIG_PATH` 를 빌드 폴더로 주고 `assets/` 를 클래스패스에
 * 올리고, 셸에서 물려받은 다른 `IRIS_*` 는 지운다 (gradle/ex-coverage.gradle.kts). Gradle 밖(IDE 등)에서 돌려도
 * 틀린 결과가 나오지 않도록 기대값은 실제 환경변수에서 계산한다.
 */
class DefaultWiringTest {
    private val env: (String) -> String? = System::getenv

    @Test
    fun defaultDepsAreTheDaemonSingletons() {
        val deps = ExDeps.default

        assertSame(deps, ExDeps.default)
        assertSame(IrisAuth.instance, deps.auth)
        assertSame(IrisTls.instance, deps.tls)
        assertSame(Realtime, deps.realtime)
        assertSame(Replies, deps.replies)
        assertEquals(System.getenv("IRIS_BIND_HOST"), deps.env("IRIS_BIND_HOST"))
        assertEquals(Configurable.dbPollingRate, deps.pollingRateMs())
        assertEquals(Configurable.botId, deps.botId())
        assertEquals(File("src/main/assets/ex/dashboard.html").readText(), deps.asset("ex/dashboard.html"))
    }

    @Test
    fun tokenAndCertificateLiveInTheWorkDir() {
        assertEquals(WorkDirs.sub("")?.let { File(it, "token") }, IrisAuth.defaultTokenFile())
        assertEquals(WorkDirs.sub("tls"), IrisTls.defaultWorkDir())
        assertEquals(TlsSetup(env, { null }).enabled, IrisTls.instance.enabled)
        assertEquals(TokenAuth(env, { null }).enabled, IrisAuth.instance.enabled)
    }

    @Test
    fun theDefaultTokenComesFromTheEnvironmentOrTheWorkDirFile() {
        val auth = IrisAuth.instance
        val file = envValue(env, "IRIS_TOKEN_FILE")?.let(::File) ?: IrisAuth.defaultTokenFile()

        assertFalse(auth.isAuthorized("not-the-token-0123456789") && auth.enabled)
        when (auth.source) {
            "env" -> assertTrue(auth.isAuthorized(envValue(env, "IRIS_TOKEN")))
            "file", "generated" -> {
                assertTrue(auth.isAuthorized(file!!.readText().trim()))
                assertEquals(OWNER_READ_WRITE, permissionsOf(file))
            }
            // 작업 폴더를 쓸 수 없는 환경: 열어 두지 않고 전부 거절한다.
            else -> assertFalse(auth.enabled && auth.isAuthorized(null))
        }
    }

    @Test
    fun hooksWithoutArgumentsServeTheRealAssetsBehindTheRealToken() = testApplication {
        application {
            install(ContentNegotiation) { json() }
            install(WebSockets)
            ExServer.install(this)
            routing {
                ExServer.routes(this)
                get("/dashboard") { call.respondText(ExServer.dashboardHtml(), ContentType.Text.Html) }
            }
        }
        val client = createClient { followRedirects = false }
        val auth = IrisAuth.instance

        assertEquals("ok", client.get(IrisAuth.HEALTH_PATH).bodyAsText())
        assertEquals(File("src/main/assets/ex/dashboard.html").readText(), ExServer.dashboardHtml())

        val anonymous = client.get("/dashboard")
        if (auth.enabled) {
            assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
            assertEquals(File("src/main/assets/ex/login.html").readText(), anonymous.bodyAsText())
            assertEquals(HttpStatusCode.Unauthorized, client.get("/ex/info").status)
        } else {
            assertEquals(ExServer.dashboardHtml(), anonymous.bodyAsText())
        }

        val tokenFile = IrisAuth.defaultTokenFile()
        if (auth.source == "file" || auth.source == "generated") {
            val token = (envValue(env, "IRIS_TOKEN_FILE")?.let(::File) ?: tokenFile!!).readText().trim()
            val response = client.get("/ex/info") { header(IrisAuth.HEADER, token) }
            assertEquals(HttpStatusCode.OK, response.status)
            val info = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(ExVersion.NAME, info["name"]!!.jsonPrimitive.content)
            assertEquals(auth.source, info["auth"]!!.jsonObject["source"]!!.jsonPrimitive.content)
            assertEquals(Configurable.botId.toString(), info["bot_id"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun infoWithoutArgumentsDescribesThisProcess() {
        val info = ExServer.info()

        assertEquals(ExAuthInfo(IrisAuth.instance.enabled, IrisAuth.instance.source), info.auth)
        assertEquals(IrisTls.instance.enabled, info.tls.enabled)
        assertEquals(Realtime.mode(), info.realtime.mode)
        assertEquals(QueryGuard.writeAllowed, info.query_write_enabled)
        assertEquals(Configurable.botId.toString(), info.bot_id)
        val configured = Configurable.dbPollingRate.takeIf { it > 0 } ?: 1000L
        assertEquals(Realtime.effectiveDelay(configured), info.realtime.effective_poll_ms)
    }

    @Test
    fun bindHostWithoutArgumentsReadsTheProcessEnvironment() {
        assertEquals(envValue(env, "IRIS_BIND_HOST") ?: "0.0.0.0", ExServer.bindHost())
    }

    @Test
    fun engineWithoutArgumentsOpensTheConfiguredPort() {
        val config = NettyApplicationEngine.Configuration()

        val error = runCatching { ExServer.configureEngine(config, 3000) }.exceptionOrNull()

        val tls = IrisTls.instance
        if (!tls.enabled) {
            assertNull(error)
            assertEquals(listOf(Triple(ConnectorType.HTTP, ExServer.bindHost(), 3000)), config.connectors.map { Triple(it.type, it.host, it.port) })
        } else if (tls.material() == null) {
            // IRIS_TLS=on 인데 인증서를 준비하지 못하면 평문으로 넘어가지 않는다.
            assertTrue(error is IllegalStateException)
            assertTrue(config.connectors.isEmpty())
        } else {
            assertNull(error)
            assertEquals(ConnectorType.HTTPS, config.connectors.first().type)
            assertEquals(3000, config.connectors.first().port)
        }
    }

    @Test
    fun repliesWithoutArgumentsUseTheDaemonClockConfigAndQueue() {
        // 데몬의 하나뿐인 추적기 — 프로세스 시계, Configurable 의 봇 ID, KakaoDecrypt(enc 0 은 평문), Replier 큐.
        assertEquals(ReplySettings.from(System::getenv).confirmMs, Replies.settings.confirmMs)
        val entry = Replies.begin("text", "777000111", JsonPrimitive("wiring check"))!!
        Replies.accepted(entry)
        Replies.textAttempt(777000111L, "wiring check")
        val row = mapOf(
            "chat_id" to "777000111",
            "v" to """{"enc":0,"isMine":true}""",
            "message" to "wiring check",
            "created_at" to (System.currentTimeMillis() / 1000).toString()
        )
        Replies.observe(row::get)
        assertEquals("delivered", Replies.status(entry.id)!!.state)
        assertEquals(Replier.pendingCount, Replies.info().queue_length)
        assertTrue(Replies.info().text.delivered >= 1)
    }
}
