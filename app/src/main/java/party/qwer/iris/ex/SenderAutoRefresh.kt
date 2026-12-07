package party.qwer.iris.ex

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * 텍스트 답장이 확인되지 않으면 답장에 쓰는 값([SenderState])을 저절로 다시 읽는다.
 *
 * 카카오톡이 다시 뜬 뒤 텍스트 답장만 몇 시간씩 조용히 버려지고(사진은 나감) Iris 를 다시 띄우면 나은 일이 있었다.
 * Iris 를 다시 띄우면 referer·recipient_id 를 파일·DB 에서 새로 읽는다 — 그 일을 데몬을 내리지 않고 한다.
 * [Replies] 가 보낸 텍스트를 `timeout`·`failed` 로 판정하면 [onTextUnconfirmed] 를 부르고, 여기서
 * `SenderState.refresh("reply:timeout")`(또는 `reply:failed`)을 부른다.
 *
 *  - 장애 중에는 답장마다 판정이 나므로 [minIntervalMs](30초)에 한 번만 한다. 건너뛴 것은 센다.
 *  - 판정은 [Replies] 의 잠금 안(전송 루프·DB 감시·타이머 스레드)에서 나므로, 다시 읽기(파일·DB)는 [run] 이
 *    넘기는 다른 스레드에서 한다 — 그 스레드들을 붙잡지 않고, 잠금 순서도 얽히지 않는다.
 *
 * `/ex/info` 의 `sender_auto_refresh` 구역에 마지막 시각·이유가 나온다 ([start]).
 */
object SenderAutoRefresh : AutoRefresher(
    // 묶인 참조(SenderState::refresh)를 쓰지 않는다 — 초기화 순서에 따라 null 을 붙잡는다 (KakaoState 와 같은 이유).
    refresh = ::refreshSender,
    run = ::runDetached
)

/** 다시 읽기를 전송 루프 밖에서 — 30초에 한 번이라 스레드를 그때그때 만든다. */
internal fun runDetached(task: Runnable) {
    Thread(task, "Iris-EX-SenderRefresh").apply { isDaemon = true }.start()
}

open class AutoRefresher(
    /** 이유를 받아 다시 읽는다 — 데몬에서는 `SenderState.refresh` */
    private val refresh: (String) -> Unit,
    /** [refresh] 를 돌릴 곳. 테스트는 바로 부른다. */
    private val run: (Runnable) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = ::println,
    val minIntervalMs: Long = 30_000L
) {
    private var lastAtMs: Long? = null
    private var lastReason: String? = null
    private var triggered = 0L
    private var skipped = 0L
    private var lastSkippedAtMs: Long? = null
    private var failures = 0L
    private var lastError: String? = null

    /** `/ex/info` 에 구역을 단다. [ExDiagnostics.start] 가 부른다. */
    fun start() {
        ExInfoSections.register(SECTION) { infoJson() }
    }

    /**
     * 텍스트 답장 하나가 `timeout`·`failed` 로 끝났다 ([ReplyTracker] 의 onTextUnconfirmed).
     * @return 다시 읽기를 시작했으면 true, [minIntervalMs] 안이라 건너뛰었으면 false
     */
    @Synchronized
    fun onTextUnconfirmed(state: ReplyState): Boolean {
        val now = clock()
        val last = lastAtMs
        // 시계가 뒤로 갔으면(now < last) 기다리지 않는다 — 그만큼 오래 막히지 않게.
        if (last != null && now >= last && now - last < minIntervalMs) {
            skipped++
            lastSkippedAtMs = now
            return false
        }
        val reason = "reply:${state.wire}"
        lastAtMs = now
        lastReason = reason
        triggered++
        log("SenderAutoRefresh: text reply ${state.wire} — refreshing sender state ($reason, skipped so far $skipped)")
        run(Runnable { refreshNow(reason) })
        return true
    }

    private fun refreshNow(reason: String) {
        runCatching { refresh(reason) }.onFailure { e ->
            synchronized(this) {
                failures++
                lastError = e.toString()
            }
            log("SenderAutoRefresh: refresh ($reason) failed: $e")
        }
    }

    @Synchronized
    fun info(): AutoRefreshInfo = AutoRefreshInfo(
        min_interval_ms = minIntervalMs,
        triggered = triggered,
        last_at_ms = lastAtMs,
        last_reason = lastReason,
        skipped = skipped,
        last_skipped_at_ms = lastSkippedAtMs,
        failures = failures,
        last_error = lastError
    )

    fun infoJson(): JsonElement = Json.encodeToJsonElement(AutoRefreshInfo.serializer(), info())

    companion object {
        const val SECTION = "sender_auto_refresh"
    }
}

@Serializable
data class AutoRefreshInfo(
    /** 저절로 다시 읽는 최소 간격 */
    val min_interval_ms: Long,
    /** 확인되지 않은 텍스트 답장 때문에 다시 읽은 횟수 */
    val triggered: Long,
    val last_at_ms: Long?,
    /** `reply:timeout` 또는 `reply:failed` */
    val last_reason: String?,
    /** [AutoRefresher.minIntervalMs] 안이라 건너뛴 횟수 */
    val skipped: Long,
    val last_skipped_at_ms: Long?,
    /** 다시 읽다 예외가 난 횟수와 마지막 예외 */
    val failures: Long,
    val last_error: String?
)
