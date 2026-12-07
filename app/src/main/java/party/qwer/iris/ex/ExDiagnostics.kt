package party.qwer.iris.ex

import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/**
 * 답장 경로 진단 — [SenderState](답장에 쓰는 값 다시 읽기), [KakaoState](카카오톡 변화 기록),
 * [SenderAutoRefresh](확인되지 않은 텍스트 답장 뒤 저절로 다시 읽기), [ExLog](남는 로그)를 데몬에 붙이고 경로를 연다.
 *
 *  - `GET /ex/logs?since=<seq>&limit=<n>` — 최근 로그 (읽기 전용, 최대 [MAX_LIMIT] 줄)
 *  - `POST /ex/sender/refresh` — referer·recipient_id 를 지금 다시 읽는다
 *
 * 둘 다 [ExServer.install] 의 토큰 인증을 거친다.
 */
object ExDiagnostics {
    const val DEFAULT_LIMIT = 200
    const val MAX_LIMIT = 500

    /**
     * Main 이 DB 연결을 만든 뒤 한 번 부른다. [botIdReader] 는 DB 에서 봇 계정 ID 를 다시 찾는 함수.
     */
    fun start(botIdReader: () -> Long?) = start(botIdReader, System::getenv, SenderState, KakaoState, SenderAutoRefresh)

    fun start(
        botIdReader: () -> Long?,
        env: (String) -> String?,
        sender: SenderTracker,
        kakao: KakaoWatch,
        autoRefresh: AutoRefresher
    ) {
        sender.start(botIdReader)
        kakao.start(KakaoWatch.intervalFrom(env("IRIS_EX_KAKAO_POLL_MS")))
        autoRefresh.start()
    }

    fun routes(route: Route, ring: LogRing, sender: SenderTracker) {
        route.get("/ex/logs") {
            val since = call.request.queryParameters["since"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, MAX_LIMIT) ?: DEFAULT_LIMIT
            call.respond(ring.since(since, limit))
        }
        route.post("/ex/sender/refresh") {
            sender.refresh("api")
            call.respond(sender.info())
        }
    }
}
