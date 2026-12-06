package party.qwer.iris.ex

import party.qwer.iris.WorkDirs
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date

/**
 * IrisTls — HTTPS/WSS 설정.
 *
 * upstream Iris 는 평문 HTTP/WS 만 연다. 같은 기기 안(127.0.0.1)이나 docker 내부망이면
 * 괜찮지만, 봇이 다른 서버에 있으면 토큰과 대화 내용이 그대로 지나간다.
 *
 * 켜는 법: `IRIS_TLS=on`.
 *  - `IRIS_TLS_CERT` + `IRIS_TLS_KEY` (PEM 파일 경로)를 주면 그 인증서를 쓴다.
 *    키는 PKCS#8(`-----BEGIN PRIVATE KEY-----`)이어야 한다.
 *  - 주지 않으면 자체 서명 인증서를 한 번 만들어 `<work dir>/tls/` 에 owner-only 로 저장하고
 *    계속 쓴다. `IRIS_TLS_NAMES`(쉼표 구분)로 인증서에 넣을 호스트 이름/IP 를 더한다.
 *
 * 자체 서명 인증서는 클라이언트가 CA 로 검증할 수 없으므로 SHA-256 지문을 고정(pin)해서
 * 쓴다. 지문은 기동 로그와 `/ex/info` 에 나온다.
 *
 * TLS 를 켜면 평문 포트는 닫힌다. `IRIS_TLS_PLAIN_PORT` 를 줄 때만 그 포트에 평문도 연다.
 */
object IrisTls {
    const val KEY_ALIAS = "iris"

    /** 데몬이 실제로 쓰는 설정 — 프로세스 환경변수와 작업 폴더(`<work dir>/tls`)에서 만든다. */
    internal val instance: TlsSetup by lazy { TlsSetup(System::getenv, ::defaultWorkDir) }

    /** 자체 서명 인증서를 두는 곳 — 작업 폴더의 `tls`. 만들 수 없으면 null. */
    internal fun defaultWorkDir(): File? = WorkDirs.sub("tls")

    class Material(
        val keyStore: KeyStore,
        val password: CharArray,
        val fingerprintSha256: String,
        val source: String,
        val notAfterMs: Long
    )

    /** `AB:CD:…` 형태의 SHA-256 지문 (openssl x509 -fingerprint -sha256 과 같은 표기). */
    fun fingerprint(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der).joinToString(":") { "%02X".format(it) }
}

/**
 * TLS 설정 하나 — 환경변수 해석, 인증서 읽기/만들기.
 *
 * 환경변수·작업 폴더·시계를 밖에서 받는다. 데몬은 [IrisTls.instance] 하나만 쓰고, 단위 테스트는
 * 임시 폴더로 만들어 생성·재사용·만료 재발급·PEM 파일 읽기를 확인한다.
 *
 * @param env 환경변수 조회 (`System::getenv`)
 * @param workDir 자체 서명 인증서를 둘 owner-only 폴더. 만들 수 없으면 null.
 * @param now 현재 시각(ms) — 만료 판정용
 */
class TlsSetup(
    private val env: (String) -> String?,
    private val workDir: () -> File?,
    private val now: () -> Long = System::currentTimeMillis
) {
    val enabled: Boolean =
        env("IRIS_TLS").orEmpty().trim().equals("on", ignoreCase = true)

    /** TLS 와 함께 평문도 열 포트. null 이면 평문은 닫는다. */
    val plainPort: Int? =
        env("IRIS_TLS_PLAIN_PORT")?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }

    @Volatile
    private var loaded: IrisTls.Material? = null

    @Volatile
    var lastError: String? = null
        private set

    /** 인증서를 준비한다. 실패하면 null — 호출자는 평문으로 폴백하지 말고 기동을 실패시킨다. */
    @Synchronized
    fun material(): IrisTls.Material? {
        loaded?.let { return it }
        if (!enabled) return null
        val made = try {
            fromEnvFiles() ?: fromWorkDir()
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            System.err.println("IrisTls: $lastError")
            null
        }
        if (made != null) {
            lastError = null
            println("IrisTls: ready source=${made.source} sha256=${made.fingerprintSha256}")
        }
        loaded = made
        return made
    }

    fun describe(): String = when {
        !enabled -> "IrisTls{off}"
        loaded != null -> "IrisTls{on source=${loaded!!.source}}"
        else -> "IrisTls{on, not ready: ${lastError ?: "not loaded yet"}}"
    }

    private fun fromEnvFiles(): IrisTls.Material? {
        val certPath = envValue(env, "IRIS_TLS_CERT")
        val keyPath = envValue(env, "IRIS_TLS_KEY")
        if (certPath == null && keyPath == null) return null
        if (certPath == null || keyPath == null) {
            throw IllegalStateException("IRIS_TLS_CERT and IRIS_TLS_KEY must be set together")
        }
        val chain = Pem.certificates(File(certPath).readText())
        val key = Pem.privateKey(File(keyPath).readText())
        return build(key, chain, "files")
    }

    private fun fromWorkDir(): IrisTls.Material {
        val dir = workDir()
            ?: throw IllegalStateException("no private work dir for the self-signed certificate")
        val certFile = File(dir, "cert.pem")
        val keyFile = File(dir, "key.pem")
        if (certFile.isFile && keyFile.isFile) {
            val reused = runCatching {
                build(Pem.privateKey(keyFile.readText()), Pem.certificates(certFile.readText()), "self-signed")
            }.getOrNull()
            // 만료가 30일 안으로 남았거나 읽지 못하면 새로 만든다.
            if (reused != null && reused.notAfterMs - now() > 30L * 24 * 3600 * 1000) {
                return reused
            }
        }
        val names = LinkedHashSet<String>()
        names += "localhost"
        names += "127.0.0.1"
        env("IRIS_TLS_NAMES")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.let { names += it }
        val made = SelfSignedCert.generate("iris-ex", names.toList(), now = Date(now()))
        writeOwnerOnly(certFile, Pem.encode("CERTIFICATE", made.certificateDer))
        writeOwnerOnly(keyFile, Pem.encode("PRIVATE KEY", made.keyPair.private.encoded))
        println("IrisTls: generated a self-signed certificate at ${certFile.absolutePath}")
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(made.certificateDer)) as X509Certificate
        return build(made.keyPair.private, listOf(cert), "self-signed")
    }

    private fun build(key: PrivateKey, chain: List<X509Certificate>, source: String): IrisTls.Material {
        if (chain.isEmpty()) throw IllegalStateException("no certificate found in PEM")
        val password = CharArray(0)
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        store.load(null, null)
        store.setKeyEntry(IrisTls.KEY_ALIAS, key, password, chain.toTypedArray())
        val leaf = chain[0]
        return IrisTls.Material(store, password, IrisTls.fingerprint(leaf.encoded), source, leaf.notAfter.time)
    }

    private fun writeOwnerOnly(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        tmp.setReadable(false, false)
        tmp.setWritable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(file)) throw IllegalStateException("cannot write ${file.absolutePath}")
    }
}

/** PEM 읽기/쓰기 — android 의존성 없음. */
object Pem {
    private val BLOCK = Regex("-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----")

    fun blocks(text: String): List<Pair<String, ByteArray>> =
        BLOCK.findAll(text).map { m ->
            m.groupValues[1] to Base64.getMimeDecoder().decode(m.groupValues[2])
        }.toList()

    /** X.509 팩토리가 만드는 인증서는 언제나 [X509Certificate] 다. */
    fun certificates(text: String): List<X509Certificate> {
        val factory = CertificateFactory.getInstance("X.509")
        return blocks(text).filter { it.first == "CERTIFICATE" }
            .map { factory.generateCertificate(ByteArrayInputStream(it.second)) as X509Certificate }
    }

    fun privateKey(text: String): PrivateKey {
        val block = blocks(text).firstOrNull { it.first.endsWith("PRIVATE KEY") }
            ?: throw IllegalStateException("no private key found in PEM")
        if (block.first != "PRIVATE KEY") {
            throw IllegalStateException(
                "unsupported key format '${block.first}' — convert to PKCS#8: " +
                    "openssl pkcs8 -topk8 -nocrypt -in key.pem -out key.pk8.pem"
            )
        }
        val spec = PKCS8EncodedKeySpec(block.second)
        for (algorithm in listOf("EC", "RSA")) {
            runCatching { return KeyFactory.getInstance(algorithm).generatePrivate(spec) }
        }
        throw IllegalStateException("private key is neither EC nor RSA (PKCS#8)")
    }

    fun encode(label: String, der: ByteArray): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
    }
}
