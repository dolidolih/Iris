package party.qwer.iris.ex

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.engine.connector
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import party.qwer.iris.AssetManager
import party.qwer.iris.model.CommonErrorResponse

/**
 * ExServer — Iris-EX 가 upstream `IrisServer` 에 끼워 넣는 모든 것.
 *
 * upstream 을 따라가기 쉽도록 `IrisServer.kt` 에는 호출 한 줄씩만 남기고 내용은 전부 여기 둔다.
 *  - [configureEngine]: 바인드 주소, TLS 커넥터
 *  - [install]: 토큰 인증
 *  - [routes]: `/healthz`, `/ex/info`, 새 대시보드
 */
object ExServer {
    /** 엔진 커넥터 구성. TLS 가 켜져 있는데 인증서를 준비하지 못하면 예외 — 평문으로 폴백하지 않는다. */
    fun configureEngine(config: NettyApplicationEngine.Configuration, port: Int) {
        val bindHost = bindHost()
        if (!IrisTls.enabled) {
            config.connector {
                host = bindHost
                this.port = port
            }
            println("ExServer: http://$bindHost:$port ${IrisAuth.describe()}")
            return
        }
        val tls = IrisTls.material()
            ?: throw IllegalStateException("IRIS_TLS=on but no certificate is available: ${IrisTls.lastError}")
        // ALPN(HTTP/2) 협상은 Android 의 TLS 구현마다 동작이 달라서 끈다. HTTP/1.1 + WebSocket 이면 충분하다.
        config.enableHttp2 = false
        config.sslConnector(
            keyStore = tls.keyStore,
            keyAlias = IrisTls.KEY_ALIAS,
            keyStorePassword = { tls.password },
            privateKeyPassword = { tls.password }
        ) {
            host = bindHost
            this.port = port
        }
        IrisTls.plainPort?.takeIf { it != port }?.let { plain ->
            config.connector {
                host = bindHost
                this.port = plain
            }
            println("ExServer: plain http also on $bindHost:$plain (IRIS_TLS_PLAIN_PORT)")
        }
        println("ExServer: https://$bindHost:$port ${IrisAuth.describe()} ${IrisTls.describe()}")
    }

    /**
     * 기본 0.0.0.0 — 컨테이너(redroid) 안에서는 0.0.0.0 이어야 docker 포트 매핑이 닿는다.
     * 노출 범위는 docker `-p <호스트 IP>:3000:3000` 과 토큰으로 좁힌다.
     */
    fun bindHost(): String =
        System.getenv("IRIS_BIND_HOST")?.trim()?.takeIf { it.isNotEmpty() } ?: "0.0.0.0"

    /** 모든 경로(WebSocket 업그레이드 포함)에 토큰을 요구한다. */
    fun install(app: Application) {
        app.intercept(ApplicationCallPipeline.Plugins) {
            val path = call.request.path()
            if (path == IrisAuth.HEALTH_PATH) return@intercept
            val queryToken = call.request.queryParameters[IrisAuth.QUERY_PARAM]
            val presented = IrisAuth.fromAuthorizationHeader(call.request.headers[HttpHeaders.Authorization])
                ?: call.request.headers[IrisAuth.HEADER]
                ?: queryToken
                ?: call.request.cookies[IrisAuth.COOKIE]
            val isDashboardPage = call.request.httpMethod == HttpMethod.Get &&
                (path == "/dashboard" || path == "/dashboard/")

            if (!IrisAuth.isAuthorized(presented)) {
                if (isDashboardPage) {
                    // 브라우저로 처음 연 사람에게는 JSON 401 대신 토큰 입력 화면을 보여 준다.
                    call.respondText(
                        AssetManager.readFile("ex/login.html"),
                        ContentType.Text.Html,
                        HttpStatusCode.Unauthorized
                    )
                } else {
                    call.respond(HttpStatusCode.Unauthorized, CommonErrorResponse(message = "unauthorized"))
                }
                finish()
                return@intercept
            }

            // /dashboard?token=... 으로 한 번 들어오면 쿠키를 심고, 토큰이 주소창에 남지 않게 돌려보낸다.
            if (IrisAuth.enabled && queryToken != null && isDashboardPage) {
                call.response.cookies.append(
                    Cookie(
                        name = IrisAuth.COOKIE,
                        value = queryToken,
                        path = "/",
                        httpOnly = true,
                        secure = IrisTls.enabled,
                        extensions = mapOf("SameSite" to "Strict")
                    )
                )
                call.respondRedirect("/dashboard")
                finish()
            }
        }
    }

    fun routes(route: Route) {
        // 생존 확인 — 인증 없음, 정보 없음.
        route.get(IrisAuth.HEALTH_PATH) {
            call.respondText("ok", ContentType.Text.Plain)
        }
        route.get("/ex/info") {
            call.respond(info())
        }
    }

    fun dashboardHtml(): String = AssetManager.readFile("ex/dashboard.html")

    fun info(): ExInfoResponse {
        val tls = if (IrisTls.enabled) IrisTls.material() else null
        return ExInfoResponse(
            name = ExVersion.NAME,
            version = ExVersion.VERSION,
            auth = ExAuthInfo(enabled = IrisAuth.enabled, source = IrisAuth.source),
            tls = ExTlsInfo(
                enabled = IrisTls.enabled,
                source = tls?.source,
                fingerprint_sha256 = tls?.fingerprintSha256,
                not_after_ms = tls?.notAfterMs,
                plain_port = IrisTls.plainPort
            ),
            realtime = ExRealtimeInfo(
                mode = Realtime.mode(),
                active = Realtime.active,
                effective_poll_ms = Realtime.effectiveDelay(
                    party.qwer.iris.Configurable.dbPollingRate.takeIf { it > 0 } ?: 1000L
                ),
                watched_dir = Realtime.watchedDir,
                events = Realtime.events.get(),
                pokes = Realtime.pokes.get(),
                last_event_at_ms = Realtime.lastEventAtMs.takeIf { it > 0 },
                error = Realtime.lastError
            ),
            query_write_enabled = QueryGuard.writeAllowed,
            bot_id = party.qwer.iris.Configurable.botId.toString()
        )
    }
}

object ExVersion {
    const val NAME = "Iris-EX"
    const val VERSION = "0.1.0"
}

@Serializable
data class ExInfoResponse(
    val name: String,
    val version: String,
    val auth: ExAuthInfo,
    val tls: ExTlsInfo,
    val realtime: ExRealtimeInfo,
    val query_write_enabled: Boolean,
    /** 봇 계정 ID — 64비트라 JavaScript 에서 깨지지 않게 문자열로 준다. */
    val bot_id: String
)

@Serializable
data class ExAuthInfo(val enabled: Boolean, val source: String)

@Serializable
data class ExTlsInfo(
    val enabled: Boolean,
    val source: String? = null,
    val fingerprint_sha256: String? = null,
    val not_after_ms: Long? = null,
    val plain_port: Int? = null
)

@Serializable
data class ExRealtimeInfo(
    val mode: String,
    val active: Boolean,
    /** 지금 실제로 쓰는 폴링 간격(ms). 파일 감시 중이면 안전망 간격이다. */
    val effective_poll_ms: Long,
    val watched_dir: String? = null,
    val events: Long,
    val pokes: Long,
    val last_event_at_ms: Long? = null,
    val error: String? = null
)
