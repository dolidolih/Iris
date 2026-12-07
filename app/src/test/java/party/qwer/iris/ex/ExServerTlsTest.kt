package party.qwer.iris.ex

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.URL
import java.security.KeyStore
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory

/**
 * 실제 Netty 엔진을 127.0.0.1 의 빈 포트에 띄워 TLS 핸드셰이크까지 확인한다.
 *
 * upstream `IrisServer` 가 하는 것과 같은 호출이다:
 * `embeddedServer(Netty, configure = { ExServer.configureEngine(this, port) }) { ExServer.install(this) … }`.
 * 직접 만든 DER 인증서([SelfSignedCert])가 JDK 의 TLS 구현에서 서버 인증서로 받아들여지는지,
 * 클라이언트가 그 인증서를 고정(pin)했을 때만 연결되는지를 본다.
 */
class ExServerTlsTest {
    private val token = "test-token-0123456789"

    @Test
    fun servesHttpsWithTheGeneratedCertificateOnlyToClientsThatPinIt() {
        val dir = tempDir("tls")
        val port = ServerSocket(0).use { it.localPort }
        val env = envOf("IRIS_TOKEN" to token, "IRIS_TLS" to "on", "IRIS_BIND_HOST" to "127.0.0.1")
        val deps = ExDeps(
            env = env,
            auth = TokenAuth(env, { null }),
            tls = TlsSetup(env, { dir }),
            asset = { error("no assets in this test") },
            pollingRateMs = { 100 },
            botId = { 1 }
        )
        val server = embeddedServer(Netty, configure = { ExServer.configureEngine(this, port, deps) }) {
            install(ContentNegotiation) { json() }
            install(WebSockets)
            ExServer.install(this, deps)
            routing { ExServer.routes(this, deps) }
        }
        server.start(wait = false)
        try {
            val certificate = Pem.certificates(File(dir, "cert.pem").readText()).single()
            val pinned = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("iris", certificate)
            }
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(pinned) }
            val context = SSLContext.getInstance("TLSv1.3").apply { init(null, factory.trustManagers, null) }

            fun open(path: String) = (URL("https://127.0.0.1:$port$path").openConnection() as HttpsURLConnection).apply {
                sslSocketFactory = context.socketFactory
                connectTimeout = 10_000
                readTimeout = 10_000
            }

            // 인증서를 고정한 클라이언트: 연결된다. 호스트 이름(127.0.0.1)도 subjectAltName 으로 검증된다.
            val health = open("/healthz")
            assertEquals(200, health.responseCode)
            assertEquals("ok", health.inputStream.bufferedReader().readText())
            assertEquals(
                deps.tls.material()!!.fingerprintSha256,
                IrisTls.fingerprint(health.serverCertificates[0].encoded)
            )

            // TLS 위에서도 토큰은 필요하다.
            assertEquals(401, open("/ex/info").responseCode)
            val info = open("/ex/info").apply { setRequestProperty(IrisAuth.HEADER, token) }
            assertEquals(200, info.responseCode)
            assertTrue(info.inputStream.bufferedReader().readText().contains(deps.tls.material()!!.fingerprintSha256))

            // 인증서를 고정하지 않은 클라이언트(기본 신뢰 저장소): 자체 서명이라 거절된다.
            val unpinned = URL("https://127.0.0.1:$port/healthz").openConnection() as HttpsURLConnection
            unpinned.connectTimeout = 10_000
            unpinned.readTimeout = 10_000
            val error = runCatching { unpinned.responseCode }.exceptionOrNull()
            assertTrue("expected a TLS failure, got $error", error is SSLException)
        } finally {
            server.stop(100, 1000)
        }
    }
}
