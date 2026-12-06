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

    /** 인증 없이 열어 두는 경로 — 생존 확인용, 아무 정보도 내주지 않는다. */
    const val HEALTH_PATH = "/healthz"

    private const val MIN_TOKEN_LENGTH = 16

    val enabled: Boolean =
        !System.getenv("IRIS_AUTH").orEmpty().trim().equals("off", ignoreCase = true)

    /** 토큰이 어디서 왔는가 — /process-status 진단용 (값은 아님). */
    @Volatile
    var source: String = "none"
        private set

    private val tokenBytes: ByteArray? by lazy { if (enabled) resolveToken() else null }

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

    /** `Authorization: Bearer <token>` 에서 토큰만 꺼낸다. */
    fun fromAuthorizationHeader(value: String?): String? {
        val v = value?.trim() ?: return null
        if (v.length < 8 || !v.substring(0, 7).equals("Bearer ", ignoreCase = true)) return null
        return v.substring(7).trim().takeIf { it.isNotEmpty() }
    }

    private fun resolveToken(): ByteArray? {
        System.getenv("IRIS_TOKEN")?.trim()?.takeIf { it.isNotEmpty() }?.let { env ->
            if (env.length < MIN_TOKEN_LENGTH) {
                System.err.println("IrisAuth: IRIS_TOKEN is shorter than $MIN_TOKEN_LENGTH chars — refusing it")
            } else {
                source = "env"
                return env.toByteArray(Charsets.UTF_8)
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
        System.getenv("IRIS_TOKEN_FILE")?.trim()?.takeIf { it.isNotEmpty() }?.let { return File(it) }
        val dir = WorkDirs.sub("") ?: return null
        return File(dir, "token")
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
}
