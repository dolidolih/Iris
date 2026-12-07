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
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import party.qwer.iris.AssetManager
import party.qwer.iris.Configurable
import party.qwer.iris.model.CommonErrorResponse

/**
 * ExServer — Iris-EX 가 upstream `IrisServer` 에 끼워 넣는 모든 것.
 *
 * upstream 을 따라가기 쉽도록 `IrisServer.kt` 에는 호출 한 줄씩만 남기고 내용은 전부 여기 둔다.
 *  - [configureEngine]: 바인드 주소, TLS 커넥터
 *  - [install]: 요청 ID([ExLog.install]), 토큰 인증
 *  - [routes]: `/healthz`(`?deep=1` 이면 전송 경로 상태까지), `/ex/info`, 새 대시보드,
 *    전송 결과 조회(`/ex/reply/{id}`, `/ex/ws` — [ReplyApi]), 진단 경로([ExDiagnostics.routes])
 */
object ExServer {
    /** 엔진 커넥터 구성. TLS 가 켜져 있는데 인증서를 준비하지 못하면 예외 — 평문으로 폴백하지 않는다. */
    fun configureEngine(config: NettyApplicationEngine.Configuration, port: Int, deps: ExDeps = ExDeps.default) {
        val bindHost = bindHost(deps.env)
        if (!deps.tls.enabled) {
            config.connector {
                host = bindHost
                this.port = port
            }
            println("ExServer: http://$bindHost:$port ${deps.auth.describe()}")
            return
        }
        val tls = deps.tls.material()
            ?: throw IllegalStateException("IRIS_TLS=on but no certificate is available: ${deps.tls.lastError}")
        // ALPN(HTTP/2) 협상은 Android 의 TLS 구현마다 동작이 달라서 끈다. HTTP/1.1 + WebSocket 이면 충분하다.
        config.enableHttp2 = false
        // 키 저장소와 개인 키는 같은 (빈) 비밀번호를 쓴다 — TlsSetup.build 참고.
        val password = { tls.password }
        config.sslConnector(
            keyStore = tls.keyStore,
            keyAlias = IrisTls.KEY_ALIAS,
            keyStorePassword = password,
            privateKeyPassword = password
        ) {
            host = bindHost
            this.port = port
        }
        deps.tls.plainPort?.takeIf { it != port }?.let { plain ->
            config.connector {
                host = bindHost
                this.port = plain
            }
            println("ExServer: plain http also on $bindHost:$plain (IRIS_TLS_PLAIN_PORT)")
        }
        println("ExServer: https://$bindHost:$port ${deps.auth.describe()} ${deps.tls.describe()}")
    }

    /**
     * 기본 0.0.0.0 — 컨테이너(redroid) 안에서는 0.0.0.0 이어야 docker 포트 매핑이 닿는다.
     * 노출 범위는 docker `-p <호스트 IP>:3000:3000` 과 토큰으로 좁힌다.
     */
    fun bindHost(env: (String) -> String? = System::getenv): String =
        env("IRIS_BIND_HOST")?.trim()?.takeIf { it.isNotEmpty() } ?: "0.0.0.0"

    /** 모든 경로(WebSocket 업그레이드 포함)에 토큰을 요구한다. */
    fun install(app: Application, deps: ExDeps = ExDeps.default) {
        val auth = deps.auth
        ExLog.install(app)
        app.intercept(ApplicationCallPipeline.Plugins) {
            val path = call.request.path()
            if (path == IrisAuth.HEALTH_PATH) return@intercept
            val queryToken = call.request.queryParameters[IrisAuth.QUERY_PARAM]
            val presented = IrisAuth.fromAuthorizationHeader(call.request.headers[HttpHeaders.Authorization])
                ?: call.request.headers[IrisAuth.HEADER]
                ?: queryToken
                ?: call.request.cookies[IrisAuth.COOKIE]
                ?: call.request.cookies[IrisAuth.COOKIE_PLAIN]
            val isDashboardPage = call.request.httpMethod == HttpMethod.Get &&
                (path == "/dashboard" || path == "/dashboard/")

            if (!auth.isAuthorized(presented)) {
                if (isDashboardPage) {
                    // 브라우저로 처음 연 사람에게는 JSON 401 대신 토큰 입력 화면을 보여 준다.
                    call.respondText(
                        deps.asset("ex/login.html"),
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
            if (auth.enabled && queryToken != null && isDashboardPage) {
                val overTls = call.request.origin.scheme == "https"
                call.response.cookies.append(
                    Cookie(
                        name = if (overTls) IrisAuth.COOKIE else IrisAuth.COOKIE_PLAIN,
                        value = queryToken,
                        path = "/",
                        httpOnly = true,
                        // 이 요청이 실제로 HTTPS 로 들어왔을 때만 Secure. IRIS_TLS_PLAIN_PORT 의 평문
                        // 포트로 들어온 요청에 Secure 를 붙이면 브라우저가 쿠키를 돌려보내지 않는다.
                        secure = overTls,
                        extensions = mapOf("SameSite" to "Strict")
                    )
                )
                call.respondRedirect("/dashboard")
                finish()
            }
        }
    }

    fun routes(route: Route, deps: ExDeps = ExDeps.default) {
        // 생존 확인 — 인증 없음, 정보 없음.
        // `?deep=1` 이면 보내는 길(텍스트·미디어) 중 하나라도 degraded 일 때 503. 기본 응답은 그대로다.
        route.get(IrisAuth.HEALTH_PATH) {
            if (call.request.queryParameters["deep"] == "1" && deps.replies.degraded()) {
                call.respondText("degraded", ContentType.Text.Plain, HttpStatusCode.ServiceUnavailable)
            } else {
                call.respondText("ok", ContentType.Text.Plain)
            }
        }
        route.get("/ex/info") {
            call.respond(infoJson(deps))
        }
        ReplyApi.routes(route, deps.replies)
        ExDiagnostics.routes(route, deps.logRing, deps.sender)
    }

    fun dashboardHtml(deps: ExDeps = ExDeps.default): String = deps.asset("ex/dashboard.html")

    /** `/ex/info` 의 응답 — 기본 필드([info]) 에 기능별 구역([ExInfoSections])을 붙인다. 이름이 겹치면 기본 필드가 이긴다. */
    fun infoJson(deps: ExDeps): JsonObject {
        val base = Json.encodeToJsonElement(ExInfoResponse.serializer(), info(deps)).jsonObject
        return JsonObject(deps.sections() + base)
    }

    fun info(deps: ExDeps = ExDeps.default): ExInfoResponse {
        val tls = if (deps.tls.enabled) deps.tls.material() else null
        val realtime = deps.realtime
        return ExInfoResponse(
            name = ExVersion.NAME,
            version = ExVersion.VERSION,
            auth = ExAuthInfo(enabled = deps.auth.enabled, source = deps.auth.source),
            tls = ExTlsInfo(
                enabled = deps.tls.enabled,
                source = tls?.source,
                fingerprint_sha256 = tls?.fingerprintSha256,
                not_after_ms = tls?.notAfterMs,
                plain_port = deps.tls.plainPort
            ),
            realtime = ExRealtimeInfo(
                mode = realtime.mode(),
                active = realtime.active,
                effective_poll_ms = realtime.effectiveDelay(deps.pollingRateMs().takeIf { it > 0 } ?: 1000L),
                watched_dir = realtime.watchedDir,
                events = realtime.events.get(),
                pokes = realtime.pokes.get(),
                last_event_at_ms = realtime.lastEventAtMs.takeIf { it > 0 },
                error = realtime.lastError
            ),
            query_write_enabled = QueryGuard.writeAllowed,
            bot_id = deps.botId().toString(),
            send = deps.replies.info()
        )
    }
}

/**
 * ExServer 가 기대는 바깥 것들 — 환경변수, 인증·TLS 설정, 그리고 upstream 코드에서 읽는 값
 * (APK 자산, `Configurable`).
 *
 * 데몬은 [default] 하나만 쓴다. `AssetManager`(APK 안의 자산)와 `Configurable`
 * (`/data/local/tmp/config.json`)은 기기 밖에서 동작하지 않으므로, 단위 테스트는 가짜 값을 넣은
 * ExDeps 로 인증 인터셉터와 `/ex/info` 를 확인한다.
 */
class ExDeps(
    val env: (String) -> String?,
    val auth: TokenAuth,
    val tls: TlsSetup,
    /** `assets/` 아래 파일 읽기 */
    val asset: (String) -> String,
    /** 설정된 DB 폴링 간격(ms) */
    val pollingRateMs: () -> Long,
    val botId: () -> Long,
    /** 파일 감시 상태 — `/ex/info` 가 보여 준다. */
    val realtime: RealtimeWatch = Realtime,
    /** `/ex/info` 에 붙는 기능별 구역 */
    val sections: () -> Map<String, JsonElement> = ExInfoSections::snapshot,
    /** `GET /ex/logs` 가 읽는 버퍼 */
    val logRing: LogRing = ExLog.ring,
    /** `POST /ex/sender/refresh` 가 다시 읽게 하는 대상 */
    val sender: SenderTracker = SenderState,
    /** `/reply` 전송 결과와 경로별 상태 — `/ex/info` 의 `send`, `/ex/reply/{id}`, `/healthz?deep=1`. */
    val replies: ReplyTracker = Replies
) {
    companion object {
        val default: ExDeps by lazy {
            ExDeps(
                env = System::getenv,
                auth = IrisAuth.instance,
                tls = IrisTls.instance,
                asset = { AssetManager.readFile(it) },
                pollingRateMs = { Configurable.dbPollingRate },
                botId = { Configurable.botId }
            )
        }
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
    val bot_id: String,
    /** 보내는 길(텍스트·미디어)별 상태 — ex/Replies.kt */
    val send: ExSendInfo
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
