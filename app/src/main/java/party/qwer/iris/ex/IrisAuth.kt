package party.qwer.iris.ex

import party.qwer.iris.WorkDirs

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * IrisAuth — HTTP/WS 전체에 거는 공유 토큰 인증.
 *
 * upstream Iris 는 인증 없이 0.0.0.0 에 열려 있어서, 포트에 닿는 누구나 `/aot`(카카오톡
 * 세션 토큰)·`/query`(임의 SQL)·`/reply` 를 쓸 수 있다. 여기서는 모든 경로에 토큰을 요구한다.
 *
 * 토큰 출처 (우선순위):
 *  1. 환경변수 `IRIS_TOKEN`
 *  2. 토큰 파일 (`IRIS_TOKEN_FILE`, 기본 `<work dir>/token`, owner-only)
 *  3. 둘 다 없으면 무작위 토큰을 만들어 토큰 파일에 저장한다.
 *
 * `IRIS_AUTH=off` 로만 끌 수 있다 (구버전 클라이언트 이행용 — 운영에서는 쓰지 않는다).
 *
 * 토큰 값은 절대 로그에 남기지 않는다.
 */
object IrisAuth {
    const val HEADER = "X-Iris-Token"
    const val QUERY_PARAM = "token"
    const val COOKIE = "iris_token"

    /**
     * 평문 HTTP 로 로그인했을 때 쓰는 쿠키 이름. 브라우저는 평문 응답이 같은 이름의 Secure 쿠키를
     * 덮어쓰지 못하게 막으므로, HTTPS 로 한 번 로그인한 브라우저가 평문 포트로도 로그인할 수 있게
     * 이름을 따로 둔다.
     */
    const val COOKIE_PLAIN = "iris_token_http"

    /** 인증 없이 열어 두는 경로 — 생존 확인용, 아무 정보도 내주지 않는다. */
    const val HEALTH_PATH = "/healthz"

    /** 데몬이 실제로 쓰는 인증 — 프로세스 환경변수와 작업 폴더(`<work dir>/token`)에서 만든다. */
    internal val instance: TokenAuth by lazy { TokenAuth(System::getenv, ::defaultTokenFile) }

    /** 기본 토큰 파일 — 작업 폴더의 `token`. 작업 폴더를 못 쓰면 null. */
    internal fun defaultTokenFile(): File? = tokenFileIn(WorkDirs.sub(""))

    internal fun tokenFileIn(workDir: File?): File? = if (workDir == null) null else File(workDir, "token")

    /** `Authorization: Bearer <token>` 에서 토큰만 꺼낸다. */
    fun fromAuthorizationHeader(value: String?): String? {
        if (value == null) return null
        val v = value.trim()
        if (v.length < 8 || !v.substring(0, 7).equals("Bearer ", ignoreCase = true)) return null
        // v 는 이미 trim 된 8자 이상이라 "Bearer " 뒤가 비어 있을 수 없다.
        return v.substring(7).trim()
    }
}

/** 환경변수 값 — 앞뒤 공백을 떼고, 없거나 비어 있으면 null. */
internal fun envValue(env: (String) -> String?, name: String): String? {
    val raw = env(name) ?: return null
    val value = raw.trim()
    return if (value.isEmpty()) null else value
}

/**
 * 토큰 하나의 출처 결정과 비교.
 *
 * 환경변수와 기본 토큰 파일 위치를 밖에서 받는다 — 데몬은 [IrisAuth.instance] 하나만 쓰고,
 * 단위 테스트는 가짜 환경변수와 임시 폴더로 만들어 env/파일/생성/거절 경로를 확인한다.
 *
 * @param env 환경변수 조회 (`System::getenv`)
 * @param defaultTokenFile `IRIS_TOKEN_FILE` 이 없을 때 쓸 토큰 파일. 작업 폴더를 못 쓰면 null.
 */
class TokenAuth(
    private val env: (String) -> String?,
    private val defaultTokenFile: () -> File?
) {
    val enabled: Boolean =
        !env("IRIS_AUTH").orEmpty().trim().equals("off", ignoreCase = true)

    /** 토큰이 어디서 왔는가 (`env`·`file`·`generated`·`none`) — `/ex/info` 진단용, 값은 아님. */
    @Volatile
    var source: String = "none"
        private set

    /** [enabled] 일 때만 읽는다 — 꺼져 있으면 [describe]·[isAuthorized] 가 먼저 돌아가 토큰 파일을 건드리지 않는다. */
    private val tokenBytes: ByteArray? by lazy(::resolveToken)

    /** 기동 로그에 남길 한 줄. */
    fun describe(): String {
        if (!enabled) return "IrisAuth{DISABLED via IRIS_AUTH=off — every endpoint is open}"
        val ready = tokenBytes != null
        return "IrisAuth{enabled source=$source ready=$ready}"
    }

    /**
     * 토큰을 확보하지 못하면 (파일을 못 쓰는 등) 모든 요청을 거절한다 — 인증 없이
     * 열리는 쪽으로는 절대 폴백하지 않는다.
     */
    fun isAuthorized(presented: String?): Boolean {
        if (!enabled) return true
        val expected = tokenBytes ?: return false
        if (presented.isNullOrEmpty()) return false
        return MessageDigest.isEqual(expected, presented.toByteArray(Charsets.UTF_8))
    }

    private fun resolveToken(): ByteArray? {
        val fromEnv = envValue(env, "IRIS_TOKEN")
        if (fromEnv != null) {
            if (fromEnv.length < MIN_TOKEN_LENGTH) {
                System.err.println("IrisAuth: IRIS_TOKEN is shorter than $MIN_TOKEN_LENGTH chars — refusing it")
            } else {
                source = "env"
                return fromEnv.toByteArray(Charsets.UTF_8)
            }
        }

        val file = tokenFile() ?: run {
            System.err.println("IrisAuth: no usable token file location — all requests will be rejected")
            return null
        }
        runCatching {
            if (file.isFile) {
                val existing = file.readText().trim()
                if (existing.length >= MIN_TOKEN_LENGTH) {
                    source = "file"
                    return existing.toByteArray(Charsets.UTF_8)
                }
            }
        }.onFailure { System.err.println("IrisAuth: token file unreadable: ${it.message}") }

        return runCatching {
            val generated = generate()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(generated + "\n")
            ownerOnly(tmp)
            if (!tmp.renameTo(file)) throw IllegalStateException("rename failed")
            ownerOnly(file)
            source = "generated"
            println("IrisAuth: generated a new token at ${file.absolutePath}")
            generated.toByteArray(Charsets.UTF_8)
        }.onFailure {
            System.err.println("IrisAuth: could not create token file: ${it.message} — all requests will be rejected")
        }.getOrNull()
    }

    private fun tokenFile(): File? {
        val path = envValue(env, "IRIS_TOKEN_FILE") ?: return defaultTokenFile()
        return File(path)
    }

    private fun generate(): String {
        val raw = ByteArray(32)
        SecureRandom().nextBytes(raw)
        return raw.joinToString("") { "%02x".format(it) }
    }

    private fun ownerOnly(f: File) {
        f.setReadable(false, false)
        f.setWritable(false, false)
        f.setExecutable(false, false)
        f.setReadable(true, true)
        f.setWritable(true, true)
    }

    private companion object {
        const val MIN_TOKEN_LENGTH = 16
    }
}
