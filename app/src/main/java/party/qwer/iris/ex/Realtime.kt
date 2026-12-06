package party.qwer.iris.ex

import android.os.FileObserver
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Realtime — 고정 간격 폴링 대신 "DB 파일이 바뀐 순간"에 확인하게 만드는 신호원.
 *
 * upstream Iris 는 `dbPollingRate`(기본 100ms)마다 `chat_logs` 를 세어 본다. 새 메시지는
 * 평균 간격의 절반만큼 늦게 나가고, 메시지가 없을 때도 초당 10번 질의한다.
 *
 * KakaoTalk 은 SQLite WAL 모드로 쓴다 — 커밋할 때마다 `KakaoTalk.db-wal` 이 수정된다.
 * 그 디렉터리를 inotify(`FileObserver`)로 지켜보다가 수정 이벤트가 오면 [onChange] 를
 * 부른다. 호출자(DBObserver.pokeNow)는 폴링 태스크를 즉시 한 번 돌린다.
 *
 * 폴링은 없애지 않는다. inotify 가 동작하지 않는 환경(일부 파일시스템, 감시 한도 초과)과
 * 놓친 이벤트를 위해 느린 간격([fallbackDelayMs])으로 남긴다.
 *
 * `IRIS_REALTIME=off` 로 끄면 upstream 과 똑같이 동작한다.
 *
 * 데몬이 쓰는 하나뿐인 인스턴스다 — 프로세스 환경변수와 inotify([InotifyWatcher])로 만든다.
 * 동작은 전부 [RealtimeWatch] 에 있다.
 */
object Realtime : RealtimeWatch(System::getenv, ::InotifyWatcher)

/** 걸려 있는 디렉터리 감시 하나. [stop] 으로 푼다. */
fun interface DirWatcher {
    fun stop()
}

/**
 * [DirWatcher] 의 실제 구현 — `android.os.FileObserver`(inotify).
 *
 * Android 에 닿는 코드는 이 클래스뿐이다. 바뀐 파일 이름을 [onFile] 로 넘기기만 하고,
 * 어떤 파일을 볼지·몇 번 왔는지 같은 판단은 [RealtimeWatch] 가 한다.
 */
@Suppress("DEPRECATION")
internal class InotifyWatcher(dir: File, private val onFile: (String?) -> Unit) :
    FileObserver(dir.path, INOTIFY_MASK), DirWatcher {
    init {
        startWatching()
    }

    override fun onEvent(event: Int, path: String?) = onFile(path)

    override fun stop() = stopWatching()
}

/** 쓰기·닫기·새 파일·옮겨 온 파일 — WAL/저널이 만들어지거나 바뀌는 경우 전부. */
internal const val INOTIFY_MASK =
    FileObserver.MODIFY or FileObserver.CLOSE_WRITE or FileObserver.CREATE or FileObserver.MOVED_TO

/**
 * 파일 감시의 상태와 판단.
 *
 * 환경변수와 "디렉터리 감시를 거는 방법"을 밖에서 받는다 — 데몬은 [Realtime] 하나만 쓰고,
 * 단위 테스트는 가짜 환경변수와 가짜 감시기로 켜짐/꺼짐/실패/이벤트 경로를 확인한다.
 *
 * @param env 환경변수 조회 (`System::getenv`)
 * @param watch 디렉터리에 감시를 걸고 바뀐 파일 이름을 콜백으로 넘기는 함수. 실패하면 예외.
 */
open class RealtimeWatch(
    env: (String) -> String?,
    private val watch: (File, (String?) -> Unit) -> DirWatcher
) {
    val enabled: Boolean = RealtimePolicy.parseEnabled(env("IRIS_REALTIME"))

    private val fallbackDelayMs: Long =
        RealtimePolicy.parseFallbackMs(env("IRIS_REALTIME_FALLBACK_MS"))

    @Volatile
    private var watcher: DirWatcher? = null

    @Volatile
    var watchedDir: String? = null
        private set

    /** 감시가 실제로 걸려 있는가. false 면 폴링만으로 동작한다. */
    val active: Boolean get() = watcher != null

    val events = AtomicLong()
    val pokes = AtomicLong()

    @Volatile
    var lastEventAtMs: Long = 0
        private set

    @Volatile
    var lastError: String? = null
        private set

    /**
     * [dbDir] 을 감시하기 시작한다. 이미 감시 중이면 바꿔 건다.
     * 실패해도 예외를 던지지 않는다 — 폴링이 계속 돌기 때문에 기능이 죽지는 않는다.
     */
    @Synchronized
    fun start(dbDir: String, onChange: () -> Unit): Boolean {
        if (!enabled) {
            println("Realtime: disabled via IRIS_REALTIME=off — polling only")
            return false
        }
        stop()
        val dir = File(dbDir)
        if (!dir.isDirectory) {
            lastError = "not a directory: $dbDir"
            System.err.println("Realtime: $lastError — polling only")
            return false
        }
        return try {
            watcher = watch(dir) { name -> onFileChanged(name, onChange) }
            watchedDir = dir.path
            lastError = null
            println("Realtime: watching ${dir.path} (fallback poll ${fallbackDelayMs}ms)")
            true
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            System.err.println("Realtime: could not start file watch ($lastError) — polling only")
            false
        }
    }

    /** 감시기가 알려 온 파일 변경 하나. 메시지 DB 파일일 때만 세고 [onChange] 를 부른다. */
    private fun onFileChanged(name: String?, onChange: () -> Unit) {
        if (!ChangeFilter.isRelevant(name)) return
        events.incrementAndGet()
        lastEventAtMs = System.currentTimeMillis()
        runCatching(onChange)
    }

    @Synchronized
    fun stop() {
        val current = watcher
        watcher = null
        if (current != null) runCatching(current::stop)
    }

    /**
     * DBObserver 가 쓸 폴링 간격. 감시가 살아 있으면 설정값보다 느린 안전망 간격으로
     * 늦추고, 죽어 있으면 설정값(upstream 동작)을 그대로 쓴다.
     */
    fun effectiveDelay(configured: Long): Long =
        RealtimePolicy.delay(active, configured, fallbackDelayMs)

    fun mode(): String = RealtimePolicy.mode(enabled, active)
}

/** [Realtime] 의 판단 부분 — android 의존성이 없어 단위 테스트한다. */
object RealtimePolicy {
    /** inotify 가 살아 있을 때의 안전망 폴링 간격 기본값. */
    const val DEFAULT_FALLBACK_MS = 1000L

    /** `IRIS_REALTIME` — `off` 일 때만 끈다. */
    fun parseEnabled(value: String?): Boolean =
        !value.orEmpty().trim().equals("off", ignoreCase = true)

    /** `IRIS_REALTIME_FALLBACK_MS` — 50ms 미만이거나 숫자가 아니면 기본값. */
    fun parseFallbackMs(value: String?): Long =
        value?.trim()?.toLongOrNull()?.takeIf { it >= 50 } ?: DEFAULT_FALLBACK_MS

    /** 감시가 살아 있으면 설정값보다 느린 안전망 간격으로, 죽어 있으면 설정값 그대로. */
    fun delay(active: Boolean, configured: Long, fallbackMs: Long): Long =
        if (active) maxOf(configured, fallbackMs) else configured

    fun mode(enabled: Boolean, active: Boolean): String = when {
        !enabled -> "polling (realtime off)"
        active -> "inotify"
        else -> "polling (watch failed)"
    }
}

/** 어떤 파일의 변경이 "새 메시지일 수 있는가" — android 의존성이 없어 단위 테스트한다. */
object ChangeFilter {
    /** `KakaoTalk.db`, `KakaoTalk.db-wal`, `KakaoTalk.db-journal` 만 본다. `-shm` 은 읽기에도 바뀐다. */
    fun isRelevant(name: String?): Boolean {
        if (name == null) return false
        return name == "KakaoTalk.db" || name == "KakaoTalk.db-wal" || name == "KakaoTalk.db-journal"
    }
}

/**
 * 연속으로 쏟아지는 신호를 "대기 중인 실행 1개"로 합친다.
 *
 * WAL 에는 한 번의 커밋에도 쓰기가 여러 번 일어난다. 신호마다 질의하면 낭비이고, 버리면
 * 마지막 커밋을 놓친다. 실행이 **시작될 때** 대기 표시를 내리므로, 실행 도중에 온 신호는
 * 다음 실행을 하나 더 예약한다 — 마지막 변경은 반드시 한 번 더 확인된다.
 */
class Coalescer(private val submit: (Runnable) -> Unit, private val action: Runnable) {
    private val pending = AtomicBoolean(false)

    /** @return 새로 예약했으면 true, 이미 대기 중이라 합쳐졌으면 false */
    fun signal(): Boolean {
        if (!pending.compareAndSet(false, true)) return false
        return try {
            submit(Runnable {
                pending.set(false)
                action.run()
            })
            true
        } catch (t: Throwable) {
            // 실행기가 종료된 뒤(stop 과 경합)에는 조용히 버린다.
            pending.set(false)
            false
        }
    }
}
