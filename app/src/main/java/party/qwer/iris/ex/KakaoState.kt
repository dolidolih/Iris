package party.qwer.iris.ex

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import party.qwer.iris.WorkDirs
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 카카오톡 쪽 상태를 기록한다 — 버전, 마지막 업데이트 시각, 프로세스 시작 시각, referer 파일 mtime.
 *
 * 답장이 조용히 사라지는 장애는 카카오톡이 업데이트되거나 다시 뜨면서 설정을 바꿨을 때 생긴다.
 * 무엇이 언제 바뀌었는지 남겨 두면 나중에 원인을 가릴 수 있다. 바뀌면 로그 한 줄을 남기고
 * [SenderState] 에 다시 읽으라고 알린다. `/ex/info` 의 `kakao` 구역에 나온다.
 */
object KakaoState : KakaoWatch(
    packageInfo = { Dumpsys.read { CommandRunner.run(it, WorkDirs.sub("")) } },
    process = { ProcStat.find(File("/proc"), KakaoWatch.PACKAGE) },
    startOf = ProcStat::startMs,
    // SenderState 는 람다·함수 안에서 찾는다 — 묶인 참조(SenderState::refresh)는 초기화 순서에 따라 null 을 붙잡는다.
    refererMtime = { SenderState.sourceMtimeMs() },
    onChange = ::refreshSender
)

/** 카카오톡이 바뀌었을 때 ([KakaoState] 의 onChange) */
internal fun refreshSender(reason: String) {
    SenderState.refresh(reason)
}

open class KakaoWatch(
    private val packageInfo: () -> KakaoPackage?,
    private val process: () -> KakaoProcess?,
    /** pid 하나의 시작 시각만 읽는다 — 답장마다 부르는 [checkProcess] 용 (파일 두 개) */
    private val startOf: (Int) -> Long?,
    private val refererMtime: () -> Long?,
    private val onChange: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = ::println,
    /** 카카오톡 프로세스를 모를 때 답장 직전에 `/proc` 을 다시 훑는 최소 간격 */
    private val rescanMs: Long = 5_000L
) {
    @Volatile
    private var lastRescanAtMs: Long? = null

    private var last: KakaoSnapshot? = null
    private var polls = 0L
    private var lastPollAtMs: Long? = null
    private var changes = 0L
    private var lastChange: String? = null
    private var lastChangeAtMs: Long? = null
    private var lastError: String? = null

    /**
     * [intervalMs] 마다 [poll] 을 부른다. 0 이하이면 처음 한 번만 확인한다.
     * [schedule] 은 (간격, 할 일) 을 받아 반복 실행한다.
     */
    fun start(intervalMs: Long, schedule: (Long, Runnable) -> Unit = ::scheduleDaemon) {
        poll()
        ExInfoSections.register("kakao") { infoJson() }
        if (intervalMs > 0) schedule(intervalMs) { poll() }
    }

    /** 지금 상태를 읽어 지난번과 비교한다. @return 바뀐 항목 이름 (처음엔 빈 목록) */
    @Synchronized
    fun poll(): List<String> {
        val previous = last
        val errors = ArrayList<String>()
        // 읽다 실패한 값은 지난 값을 그대로 둔다 — 한 번 실패했다고 "바뀌었다"가 되지 않게.
        val pkgRead = read("package", errors, packageInfo)
        pkgRead?.error?.let { errors.add("package: $it") }
        val pkg = pkgRead?.takeIf { it.error == null } ?: previous?.pkg
        val proc = readProcess(previous, errors)
        val now = KakaoSnapshot(pkg, proc, read("referer mtime", errors, refererMtime))
        last = now
        polls++
        lastPollAtMs = clock()
        lastError = errors.joinToString("; ").ifEmpty { null }
        if (previous == null) {
            log("KakaoState: ${now.describe()}")
            return emptyList()
        }
        val changed = previous.diff(now)
        if (changed.isEmpty()) return changed
        changes++
        lastChange = changed.joinToString(",")
        lastChangeAtMs = clock()
        log("KakaoState: changed [$lastChange] ${previous.describe()} -> ${now.describe()}")
        onChange("kakao:$lastChange")
        return changed
    }

    /**
     * 텍스트 답장 직전에 부른다. 마지막으로 본 카카오톡 프로세스의 시작 시각이 그대로인지만 본다
     * (`/proc/<pid>/stat` 하나). 다르거나 프로세스가 없어졌으면 바로 [poll] 해서 — 다음 정기 확인을
     * 기다리지 않고 — [SenderState] 가 다시 읽게 한다.
     * @return 다시 확인했으면 true
     */
    fun checkProcess(): Boolean {
        val known = synchronized(this) { last?.proc } ?: return rescan()
        val start = runCatching { startOf(known.pid) }.getOrNull()
        // 둘 다 null(stat 을 못 읽음)이면 여기서는 판단하지 않는다 — 정기 확인이 본다.
        if (start == known.startMs) return false
        poll()
        return true
    }

    /**
     * 본 프로세스가 없을 때(아직 안 떴거나 죽었음) — [rescanMs] 에 한 번만 `/proc` 을 훑어,
     * 그 사이 카카오톡이 떴으면 바로 [poll] 한다. 정기 확인을 꺼 두어도 답장 전에 잡힌다.
     */
    private fun rescan(): Boolean {
        val now = clock()
        val previous = lastRescanAtMs
        if (previous != null && now - previous < rescanMs) return false
        lastRescanAtMs = now
        if (runCatching { process() }.getOrNull() == null) return false
        poll()
        return true
    }

    private fun readProcess(previous: KakaoSnapshot?, errors: MutableList<String>): KakaoProcess? {
        // null 은 "안 떠 있음" 이라 그대로 쓰고, 예외일 때만 지난 값을 둔다.
        return runCatching { process() }.getOrElse {
            errors.add("process: $it")
            previous?.proc
        }
    }

    private fun <T> read(name: String, errors: MutableList<String>, source: () -> T?): T? =
        runCatching { source() }.getOrElse {
            errors.add("$name: $it")
            null
        }

    @Synchronized
    fun info(): KakaoInfo {
        val s = last
        return KakaoInfo(
            version_name = s?.pkg?.versionName,
            version_code = s?.pkg?.versionCode,
            last_update_time = s?.pkg?.lastUpdateTime,
            pid = s?.proc?.pid,
            process_start_ms = s?.proc?.startMs,
            referer_source_mtime_ms = s?.refererMtimeMs,
            polls = polls,
            last_poll_at_ms = lastPollAtMs,
            changes = changes,
            last_change = lastChange,
            last_change_at_ms = lastChangeAtMs,
            last_error = lastError
        )
    }

    fun infoJson(): JsonElement = Json.encodeToJsonElement(KakaoInfo.serializer(), info())

    companion object {
        const val PACKAGE = "com.kakao.talk"
        const val DEFAULT_INTERVAL_MS = 30_000L
        private const val MIN_INTERVAL_MS = 1_000L

        /** `IRIS_EX_KAKAO_POLL_MS` — 기본 30초, `0`/`off` 면 기동 때 한 번만. */
        fun intervalFrom(value: String?): Long {
            val text = value?.trim()?.lowercase() ?: return DEFAULT_INTERVAL_MS
            if (text == "off") return 0
            val ms = text.toLongOrNull() ?: return DEFAULT_INTERVAL_MS
            return if (ms <= 0) 0 else ms.coerceAtLeast(MIN_INTERVAL_MS)
        }

        private fun scheduleDaemon(intervalMs: Long, task: Runnable) {
            val executor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "IrisEx-KakaoState").apply { isDaemon = true }
            }
            executor.scheduleWithFixedDelay(task, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
        }
    }
}

/** [error] 가 있으면 읽지 못한 것 — 값은 비어 있다. */
data class KakaoPackage(val versionName: String?, val versionCode: Long?, val lastUpdateTime: String?, val error: String? = null)

data class KakaoProcess(val pid: Int, val startMs: Long?)

data class KakaoSnapshot(val pkg: KakaoPackage?, val proc: KakaoProcess?, val refererMtimeMs: Long?) {
    fun diff(other: KakaoSnapshot): List<String> = listOfNotNull(
        "version".takeIf { pkg?.versionName != other.pkg?.versionName || pkg?.versionCode != other.pkg?.versionCode },
        "last_update_time".takeIf { pkg?.lastUpdateTime != other.pkg?.lastUpdateTime },
        "process".takeIf { proc != other.proc },
        "referer_mtime".takeIf { refererMtimeMs != other.refererMtimeMs }
    )

    fun describe(): String =
        "version=${pkg?.versionName}(${pkg?.versionCode}) lastUpdateTime=${pkg?.lastUpdateTime} " +
            "pid=${proc?.pid} processStartMs=${proc?.startMs} refererMtimeMs=$refererMtimeMs"
}

@Serializable
data class KakaoInfo(
    val version_name: String?,
    val version_code: Long?,
    /** dumpsys 가 보여 주는 그대로 (기기 시간대) */
    val last_update_time: String?,
    val pid: Int?,
    val process_start_ms: Long?,
    val referer_source_mtime_ms: Long?,
    val polls: Long,
    val last_poll_at_ms: Long?,
    val changes: Long,
    /** 마지막으로 바뀐 항목들: version, last_update_time, process, referer_mtime */
    val last_change: String?,
    val last_change_at_ms: Long?,
    val last_error: String?
)

/** `dumpsys package <패키지>` 출력에서 필요한 값만 뽑는다. */
object Dumpsys {
    private val VERSION_CODE = Regex("""\bversionCode=(\d+)""")
    private val VERSION_NAME = Regex("""\bversionName=(\S+)""")
    private val LAST_UPDATE = Regex("""\blastUpdateTime=(.+)""")

    val COMMAND = listOf("dumpsys", "package", KakaoWatch.PACKAGE)

    /** dumpsys 를 [run] 으로 실행해 읽는다. 예외를 던지지 않고 실패는 [KakaoPackage.error] 로 돌려준다. */
    fun read(run: (List<String>) -> String): KakaoPackage = runCatching {
        parsePackage(run(COMMAND)) ?: KakaoPackage(null, null, null, "no package info in dumpsys output")
    }.getOrElse { KakaoPackage(null, null, null, it.toString()) }

    /** 버전도 업데이트 시각도 없으면 null — 패키지가 없거나 출력 형식이 다르다. */
    fun parsePackage(text: String?): KakaoPackage? {
        if (text == null) return null
        val pkg = KakaoPackage(
            versionName = VERSION_NAME.find(text)?.groupValues?.get(1),
            versionCode = VERSION_CODE.find(text)?.groupValues?.get(1)?.toLongOrNull(),
            lastUpdateTime = LAST_UPDATE.find(text)?.groupValues?.get(1)?.trim()
        )
        return pkg.takeIf { it != KakaoPackage(null, null, null) }
    }
}

/** 외부 명령을 실행해 출력을 받는다. 출력은 파일로 받아 파이프가 차서 멈추는 일이 없게 한다. */
object CommandRunner {
    private const val TIMEOUT_MS = 10_000L

    /** @return 출력. 시간 안에 끝나지 않거나 0 이 아닌 코드로 끝나면 예외 */
    fun run(command: List<String>, tmpDir: File?, timeoutMs: Long = TIMEOUT_MS): String {
        val out = File.createTempFile("cmd", ".out", tmpDir)
        try {
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out).start()
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroy()
                throw IOException("${command.first()} timed out")
            }
            val code = process.exitValue()
            if (code != 0) throw IOException("${command.first()} exited with $code")
            return out.readText()
        } finally {
            out.delete()
        }
    }
}

/** `/proc` 에서 프로세스를 찾아 시작 시각을 계산한다 (root 로 돌기 때문에 다른 앱의 /proc 도 읽힌다). */
object ProcStat {
    /** 안드로이드 커널의 USER_HZ — 언제나 100 */
    private const val CLOCK_TICKS_PER_SECOND = 100L

    /** cmdline 이 정확히 [name] 인 프로세스 (`:push` 같은 보조 프로세스는 빼고). 없으면 null */
    fun find(procRoot: File, name: String): KakaoProcess? {
        val pid = procRoot.list().orEmpty()
            .mapNotNull { it.toIntOrNull() }
            .sorted()
            .firstOrNull { cmdline(File(procRoot, "$it/cmdline")) == name }
            ?: return null
        return KakaoProcess(pid, startMs(procRoot, pid))
    }

    private fun cmdline(file: File): String? = try {
        file.readText().substringBefore('\u0000')
    } catch (e: IOException) {
        null
    }

    /** 이 기기의 `/proc` 에서 */
    fun startMs(pid: Int): Long? = startMs(File("/proc"), pid)

    /** `/proc/<pid>/stat` 의 22번째 값(부팅 뒤 tick) + `/proc/stat` 의 btime(부팅 시각, 초). */
    fun startMs(procRoot: File, pid: Int): Long? = runCatching {
        // 2번째 값(프로세스 이름)에 공백·괄호가 있을 수 있어 마지막 ')' 뒤부터 센다 — 그 뒤 첫 값이 3번째.
        val fields = File(procRoot, "$pid/stat").readText().substringAfterLast(')').trim().split(' ')
        val ticks = fields[19].toLong()
        val bootSec = File(procRoot, "stat").readLines().first { it.startsWith("btime ") }.substringAfter(' ').trim().toLong()
        bootSec * 1000 + ticks * 1000 / CLOCK_TICKS_PER_SECOND
    }.getOrNull()
}
