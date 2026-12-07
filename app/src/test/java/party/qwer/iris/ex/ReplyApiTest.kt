package party.qwer.iris.ex

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** `GET /ex/reply/{id}`, `WS /ex/ws`, `/healthz?deep=1` — IrisServer 와 같은 순서로 붙인 Ktor 테스트 호스트. */
class ReplyApiTest {
    private val token = "test-token-0123456789"
    private val clock = FakeClock()

    private fun deps(tracker: ReplyTracker): ExDeps {
        val env = envOf("IRIS_TOKEN" to token)
        return ExDeps(
            env = env,
            auth = TokenAuth(env, { null }),
            tls = TlsSetup(env, { null }),
            asset = { error("no assets in this test") },
            pollingRateMs = { 100 },
            botId = { BOT_ID },
            replies = tracker
        )
    }

    private fun withServer(tracker: ReplyTracker, block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) =
        testApplication {
            val deps = deps(tracker)
            application {
                install(ContentNegotiation) { json() }
                install(WebSockets)
                ExServer.install(this, deps)
                routing { ExServer.routes(this, deps) }
            }
            block(createClient { install(ClientWebSockets) })
        }

    @Test
    fun replyStatusIsServedBehindTheToken() {
        val tracker = testTracker(clock)
        val entry = tracker.begin("text", CHAT, JsonPrimitive("안녕"))!!
        tracker.accepted(entry)
        withServer(tracker) { client ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/ex/reply/${entry.id}").status)

            val pending = client.get("/ex/reply/${entry.id}") { header(IrisAuth.HEADER, token) }
            assertEquals(HttpStatusCode.OK, pending.status)
            val body = Json.parseToJsonElement(pending.bodyAsText()).jsonObject
            assertEquals(entry.id, body["id"]!!.jsonPrimitive.content)
            assertEquals("pending", body["state"]!!.jsonPrimitive.content)
            assertEquals(CHAT, body["room"]!!.jsonPrimitive.content)
            assertEquals("text", body["type"]!!.jsonPrimitive.content)

            val missing = client.get("/ex/reply/does-not-exist") { header(IrisAuth.HEADER, token) }
            assertEquals(HttpStatusCode.NotFound, missing.status)
            val error = Json.parseToJsonElement(missing.bodyAsText()).jsonObject
            assertEquals("false", error["status"]!!.jsonPrimitive.content)
            assertEquals("unknown or expired request id", error["message"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun deepHealthIsOptInAndFailsOnlyWhenAPathIsDegraded() {
        val tracker = testTracker(clock, ReplySettings(degradedAfter = 1))
        withServer(tracker) { client ->
            assertEquals("ok", client.get("/healthz?deep=1").bodyAsText())
            tracker.serviceResult(null)   // 텍스트 경로 실패 1번 → degraded

            val deep = client.get("/healthz?deep=1")
            assertEquals(HttpStatusCode.ServiceUnavailable, deep.status)
            assertEquals("degraded", deep.bodyAsText())
            // 기본 응답은 그대로다.
            val plain = client.get("/healthz")
            assertEquals(HttpStatusCode.OK, plain.status)
            assertEquals("ok", plain.bodyAsText())
            assertEquals("ok", client.get("/healthz?deep=0").bodyAsText())
        }
    }

    @Test
    fun resultsArePushedOnTheirOwnWebSocket() {
        val tracker = testTracker(clock)
        withServer(tracker) { client ->
            client.webSocket("${ReplyApi.EVENTS_PATH}?token=$token") {
                withTimeout(10_000) {
                    while (tracker.events.subscriberCount == 0) delay(10)
                }
                // 숫자가 아닌 방 → 바로 failed 이벤트
                val entry = tracker.begin("text", "not-a-room", JsonPrimitive("x"))!!
                tracker.accepted(entry)
                val frame = withTimeout(10_000) { incoming.receive() } as Frame.Text
                val event = Json.parseToJsonElement(frame.readText()).jsonObject
                assertEquals("reply", event["ex_event"]!!.jsonPrimitive.content)
                val reply = event["reply"]!!.jsonObject
                assertEquals(entry.id, reply["id"]!!.jsonPrimitive.content)
                assertEquals("failed", reply["state"]!!.jsonPrimitive.content)
            }
            // 클라이언트가 닫으면 구독이 풀린다.
            withTimeout(10_000) {
                while (tracker.events.subscriberCount != 0) delay(10)
            }
        }
    }
}
