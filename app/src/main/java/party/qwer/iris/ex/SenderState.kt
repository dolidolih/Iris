package party.qwer.iris.ex

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import party.qwer.iris.KakaoHardwarePrefs
import party.qwer.iris.PathUtils
import java.io.File
import java.security.MessageDigest

/**
 * 답장에 쓰는 값(NotificationReferer, recipient_id)을 "지금 값"으로 유지한다.
 *
 * upstream 은 둘 다 기동할 때 한 번 읽고 계속 쓴다. 카카오톡이 업데이트되거나 설정 파일을 다시 쓰면
 * 낡은 referer 를 보내게 되고, 카카오톡의 NotificationActionService 는 그런 답장을 **아무 로그 없이
 * 버린다**. 그래서 텍스트 답장마다 referer 가 들어 있는 파일의 mtime·크기만 확인하고(stat 두 번),
 * 바뀌었으면 다시 읽는다. 다시 읽다 실패하면 이전 값(없으면 upstream 이 기동 때 읽은 값)을 쓴다.
 *
 * 값은 로그·`/ex/info` 에 **해시로만** 남긴다.
 */
object SenderState : SenderTracker(
    sources = { SenderTracker.refererFiles(PathUtils.getAppPathOrNull()) },
    readReferer = { SenderTracker.readRefererAt(PathUtils.getAppPathOrNull()) },
    onSecret = ExLog::addSecret,
    // 묶인 참조(KakaoState::checkProcess)를 쓰지 않는다 — 두 object 가 서로를 가리켜서, 먼저 초기화되는 쪽이
    // 아직 만들어지지 않은 상대(null)를 붙잡게 된다. 함수는 부를 때 상대를 찾는다.
    beforeSend = ::checkKakaoProcess
)

/** 텍스트 답장 직전의 카카오톡 프로세스 확인 ([SenderState] 의 beforeSend) */
internal fun checkKakaoProcess() {
    KakaoState.checkProcess()
}

open class SenderTracker(
    /** referer 가 들어 있을 수 있는 파일들 — 바뀌었는지 보는 대상 */
    private val sources: () -> List<File>,
    /** referer 를 읽는다. 못 찾으면 null */
    private val readReferer: () -> String?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = ::println,
    /** 새로 읽은 비밀 값 — 로그에서 가리도록 넘긴다 */
    private val onSecret: (String) -> Unit = {},
    /** 다시 읽기에 실패했을 때 다음 시도까지 기다리는 시간 — 답장마다 파일을 읽지 않게 */
    private val retryMs: Long = 5_000L,
    /** 봇 계정 ID 를 DB 에서 찾지 못했을 때 다시 찾기까지의 간격 */
    private val botIdRetryMs: Long = 30_000L,
    /**
     * 답장마다 값을 고르기 **전에**, 이 객체의 잠금 밖에서 부른다 — 카카오톡 프로세스가 다시 떴는지
     * 확인하고([KakaoWatch.checkProcess]) 그렇다면 [refresh] 를 부르게 한다.
     */
    private val beforeSend: () -> Unit = {}
) {
    /** 봇 계정 ID 를 DB 에서 다시 찾는 함수. [start] 가 넣는다. */
    @Volatile
    private var botIdReader: (() -> Long?)? = null

    private var referer: String? = null
    private var refererChangedAtMs: Long? = null
    private var refererChanges = 0L
    private var lastSignature: String? = null
    private var lastSources: List<SourceStat> = emptyList()
    private var retryAtMs: Long? = null
    private var failing = false
    private var readFailures = 0L
    private var lastError: String? = null
    private var lastCheckAtMs: Long? = null

    /** 0 = 아직 DB 에서 찾지 못함 */
    private var botId = 0L
    private var botIdDirty = true
    private var botIdRetryAtMs = 0L
    private var botIdChangedAtMs: Long? = null
    private var botIdChanges = 0L

    private var refreshes = 0L
    private var lastRefreshReason: String? = null
    private var lastRefreshAtMs: Long? = null

    private val refreshListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

    /**
     * [refresh] 뒤에 불릴 함수를 단다 — 답장 경로에 다른 캐시(예: 전송 핸들)가 있으면 같은 때에 버리게.
     * 받는 값은 refresh 이유(`start`, `api`, `kakao:process` …).
     */
    fun addRefreshListener(listener: (String) -> Unit) {
        refreshListeners.add(listener)
    }

    /** 데몬 기동 때 한 번 — DB 연결이 생긴 뒤. 지금 값을 읽어 두고 `/ex/info` 에 `sender` 구역을 단다. */
    fun start(botIdReader: () -> Long?) {
        this.botIdReader = botIdReader
        refresh("start")
        ExInfoSections.register("sender") { infoJson() }
    }

    /**
     * 텍스트 답장에 쓸 referer. [fallback] 은 upstream 이 기동 때 읽은 값 —
     * 한 번도 읽지 못했으면 그대로 쓴다.
     */
    fun referer(fallback: String): String {
        beforeSend()
        return synchronized(this) {
            checkSources()
            referer ?: fallback
        }
    }

    /** 답장 인텐트의 recipient_id. DB 에서 찾지 못하면 [fallback](저장된 botId)을 쓴다. */
    @Synchronized
    fun botId(fallback: Long): Long {
        checkSources()
        if (botIdDirty && clock() >= botIdRetryAtMs) loadBotId()
        return if (botId > 0L) botId else fallback
    }

    /**
     * 지금 바로 다시 읽는다 — 파일이 바뀌지 않았어도. 텍스트 답장이 확인되지 않을 때
     * (전송 추적), 카카오톡이 바뀌었을 때([KakaoState]), `POST /ex/sender/refresh` 가 부른다.
     * @return referer 나 recipient_id 가 바뀌었으면 true
     */
    @Synchronized
    fun refresh(reason: String): Boolean {
        refreshes++
        lastRefreshReason = reason
        lastRefreshAtMs = clock()
        lastSignature = signature()
        val before = referer to botId
        loadReferer()
        loadBotId()
        val changed = before != (referer to botId)
        log("SenderState: refresh ($reason) referer=${describe(referer)} changed=$changed")
        for (listener in refreshListeners) {
            runCatching { listener(reason) }.onFailure { log("SenderState: refresh listener failed: $it") }
        }
        return changed
    }

    /** referer 파일 중 가장 최근 mtime — [KakaoState] 가 변화를 기록하는 데 쓴다. */
    @Synchronized
    fun sourceMtimeMs(): Long? {
        signature()
        return lastSources.mapNotNull { it.mtime_ms }.maxOrNull()
    }

    @Synchronized
    fun info(): SenderInfo = SenderInfo(
        referer_known = referer != null,
        referer_hash = referer?.let(::hashOf),
        referer_changed_at_ms = refererChangedAtMs,
        referer_changes = refererChanges,
        referer_sources = lastSources,
        last_check_at_ms = lastCheckAtMs,
        read_failures = readFailures,
        last_error = lastError,
        recipient_id = botId.takeIf { it > 0L }?.toString(),
        recipient_id_changed_at_ms = botIdChangedAtMs,
        recipient_id_changes = botIdChanges,
        refreshes = refreshes,
        last_refresh_reason = lastRefreshReason,
        last_refresh_at_ms = lastRefreshAtMs
    )

    fun infoJson(): JsonElement = Json.encodeToJsonElement(SenderInfo.serializer(), info())

    /** 파일이 바뀌었거나, 실패한 뒤 [retryMs] 가 지났으면 다시 읽는다. */
    private fun checkSources() {
        val now = clock()
        lastCheckAtMs = now
        val current = signature()
        val retryAt = retryAtMs
        if (current != lastSignature) {
            lastSignature = current
            botIdDirty = true
            botIdRetryAtMs = 0L
            loadReferer()
        } else if (retryAt != null && now >= retryAt) {
            loadReferer()
        }
    }

    private fun signature(): String {
        lastSources = sources().map { file ->
            val exists = file.exists()
            SourceStat(
                path = file.path,
                exists = exists,
                mtime_ms = file.lastModified().takeIf { exists },
                size = file.length().takeIf { exists }
            )
        }
        return lastSources.joinToString("|") { "${it.path}:${it.mtime_ms}:${it.size}" }
    }

    private fun loadReferer() {
        val result = runCatching { readReferer() }
        val value = result.getOrNull()
        if (value == null) {
            val error = result.exceptionOrNull()?.toString() ?: "not found"
            readFailures++
            lastError = error
            retryAtMs = clock() + retryMs
            if (!failing) {
                failing = true
                log("SenderState: referer re-read failed — keeping ${describe(referer)} ($error)")
            }
            return
        }
        failing = false
        retryAtMs = null
        lastError = null
        onSecret(value)
        val previous = referer
        if (value == previous) return
        referer = value
        if (previous == null) {
            log("SenderState: referer loaded ${describe(value)}")
            return
        }
        refererChanges++
        refererChangedAtMs = clock()
        log("SenderState: referer changed ${describe(previous)} -> ${describe(value)}")
    }

    private fun loadBotId() {
        val reader = botIdReader ?: return
        val result = runCatching { reader() }
        result.exceptionOrNull()?.let { log("SenderState: bot id lookup failed: $it") }
        val value = result.getOrNull()
        if (value == null || value <= 0L) {
            // 못 찾았다 — 지금 값을 유지하고, 답장마다 DB 를 뒤지지 않게 간격을 두고 다시 찾는다.
            botIdDirty = true
            botIdRetryAtMs = clock() + botIdRetryMs
            return
        }
        botIdDirty = false
        val previous = botId
        if (value == previous) return
        botId = value
        if (previous == 0L) return
        botIdChanges++
        botIdChangedAtMs = clock()
        log("SenderState: recipient_id changed $previous -> $value")
    }

    private fun describe(value: String?): String = value?.let(::hashOf) ?: "none"

    companion object {
        const val REFERER_KEY = "NotificationReferer"

        /**
         * [appPath] 는 `/` 로 끝나는 카카오톡 데이터 경로 — 26.10+ DataStore, 그 이전 XML.
         * [appPath] 가 null 이면(카카오톡 폴더를 못 찾음) 볼 파일이 없다. */
        fun refererFiles(appPath: String?): List<File> = if (appPath == null) emptyList() else listOf(
            File(appPath + KakaoHardwarePrefs.DATASTORE_RELATIVE_PATH),
            File(appPath + KakaoHardwarePrefs.XML_RELATIVE_PATH)
        )

        /** upstream 과 같은 방법(DataStore → XML 순서)으로 읽는다. */
        fun readRefererAt(appPath: String?): String? =
            if (appPath == null) null else KakaoHardwarePrefs.readString(appPath, REFERER_KEY)

        /** 값 대신 남기는 짧은 해시 — 같은지 다른지만 알 수 있다. */
        fun hashOf(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return "sha256:" + digest.take(6).joinToString("") { "%02x".format(it) }
        }
    }
}

@Serializable
data class SourceStat(val path: String, val exists: Boolean, val mtime_ms: Long?, val size: Long?)

@Serializable
data class SenderInfo(
    val referer_known: Boolean,
    /** 값이 아니라 해시 — 바뀌었는지만 본다 */
    val referer_hash: String?,
    val referer_changed_at_ms: Long?,
    val referer_changes: Long,
    val referer_sources: List<SourceStat>,
    val last_check_at_ms: Long?,
    val read_failures: Long,
    val last_error: String?,
    /** 답장에 실제로 넣는 recipient_id (봇 계정 ID). 아직 찾지 못했으면 null — 저장된 botId 를 쓴다 */
    val recipient_id: String?,
    val recipient_id_changed_at_ms: Long?,
    val recipient_id_changes: Long,
    val refreshes: Long,
    val last_refresh_reason: String?,
    val last_refresh_at_ms: Long?
)
