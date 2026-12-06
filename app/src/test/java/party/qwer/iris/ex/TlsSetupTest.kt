package party.qwer.iris.ex

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.RSAPrivateKey

class TlsSetupTest {
    private val day = 24L * 3600 * 1000
    private val on = "IRIS_TLS" to "on"

    private fun leaf(material: IrisTls.Material): X509Certificate =
        material.keyStore.getCertificate(IrisTls.KEY_ALIAS) as X509Certificate

    @Test
    fun offByDefaultAndTouchesNothing() {
        val tls = TlsSetup(envOf(), { error("work dir must not be used while TLS is off") })

        assertFalse(tls.enabled)
        assertNull(tls.material())
        assertNull(tls.lastError)
        assertEquals("IrisTls{off}", tls.describe())
    }

    @Test
    fun onlyTheWordOnEnables() {
        assertTrue(TlsSetup(envOf("IRIS_TLS" to " ON "), { null }).enabled)
        for (value in listOf("", "1", "true", "yes")) {
            assertFalse(value, TlsSetup(envOf("IRIS_TLS" to value), { null }).enabled)
        }
    }

    @Test
    fun plainPortMustBeAValidPort() {
        fun port(value: String) = TlsSetup(envOf("IRIS_TLS_PLAIN_PORT" to value), { null }).plainPort
        assertEquals(8080, port(" 8080 "))
        assertEquals(65535, port("65535"))
        assertNull(port("0"))
        assertNull(port("65536"))
        assertNull(port("http"))
        assertNull(TlsSetup(envOf(), { null }).plainPort)
    }

    @Test
    fun generatesASelfSignedCertificateInTheWorkDir() {
        val dir = tempDir("tls")
        val tls = TlsSetup(envOf(on, "IRIS_TLS_NAMES" to "iris.example.com, 192.0.2.7 ,,localhost"), { dir })
        assertEquals("IrisTls{on, not ready: not loaded yet}", tls.describe())

        val material = tls.material()!!

        assertEquals("self-signed", material.source)
        assertNull(tls.lastError)
        assertEquals("IrisTls{on source=self-signed}", tls.describe())
        assertEquals(setOf("cert.pem", "key.pem"), dir.list()!!.toSet())
        assertEquals(OWNER_READ_WRITE, permissionsOf(File(dir, "key.pem")))
        assertEquals(OWNER_READ_WRITE, permissionsOf(File(dir, "cert.pem")))

        val cert = leaf(material)
        cert.checkValidity()
        assertEquals(cert.notAfter.time, material.notAfterMs)
        assertEquals(IrisTls.fingerprint(cert.encoded), material.fingerprintSha256)
        assertTrue(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}").matches(material.fingerprintSha256))
        val names = cert.subjectAlternativeNames.map { it[0] as Int to it[1].toString() }.toSet()
        assertEquals(
            setOf(2 to "localhost", 7 to "127.0.0.1", 2 to "iris.example.com", 7 to "192.0.2.7"),
            names
        )

        // 키 저장소의 개인 키가 인증서의 공개 키와 짝이다 — 디스크의 PEM 도 같은 것이다.
        val key = material.keyStore.getKey(IrisTls.KEY_ALIAS, material.password)
        assertArrayEquals(key.encoded, Pem.privateKey(File(dir, "key.pem").readText()).encoded)
        assertArrayEquals(cert.encoded, Pem.certificates(File(dir, "cert.pem").readText()).single().encoded)
    }

    @Test
    fun materialIsLoadedOnce() {
        val tls = TlsSetup(envOf(on), { tempDir("tls") })
        assertSame(tls.material(), tls.material())
    }

    @Test
    fun reusesTheStoredCertificateAcrossRestarts() {
        val dir = tempDir("tls")
        val first = TlsSetup(envOf(on), { dir }).material()!!
        val second = TlsSetup(envOf(on), { dir }).material()!!

        assertEquals(first.fingerprintSha256, second.fingerprintSha256)
        assertEquals("self-signed", second.source)
    }

    @Test
    fun regeneratesWhenLessThanThirtyDaysRemain() {
        val dir = tempDir("tls")
        val issuedAt = 1_800_000_000_000L
        val first = TlsSetup(envOf(on), { dir }, { issuedAt }).material()!!
        assertEquals(issuedAt + 3650 * day, first.notAfterMs)

        // 만료 31일 전: 그대로 쓴다.
        val early = TlsSetup(envOf(on), { dir }, { first.notAfterMs - 31 * day }).material()!!
        assertEquals(first.fingerprintSha256, early.fingerprintSha256)

        // 만료 29일 전: 새로 만든다 (지문이 바뀐다 — 클라이언트는 새 지문을 고정해야 한다).
        val renewedAt = first.notAfterMs - 29 * day
        val late = TlsSetup(envOf(on), { dir }, { renewedAt }).material()!!
        assertNotEquals(first.fingerprintSha256, late.fingerprintSha256)
        assertEquals(renewedAt + 3650 * day, late.notAfterMs)

        // 이미 만료된 뒤에도 마찬가지.
        val expired = TlsSetup(envOf(on), { dir }, { late.notAfterMs + day }).material()!!
        assertNotEquals(late.fingerprintSha256, expired.fingerprintSha256)
    }

    @Test
    fun regeneratesWhenStoredFilesAreUnusable() {
        val dir = tempDir("tls")
        val first = TlsSetup(envOf(on), { dir }).material()!!

        File(dir, "cert.pem").writeText("not a certificate")
        val afterCorruption = TlsSetup(envOf(on), { dir }).material()!!
        assertNotEquals(first.fingerprintSha256, afterCorruption.fingerprintSha256)

        assertTrue(File(dir, "key.pem").delete())
        val afterMissingKey = TlsSetup(envOf(on), { dir }).material()!!
        assertNotEquals(afterCorruption.fingerprintSha256, afterMissingKey.fingerprintSha256)
        assertTrue(File(dir, "key.pem").isFile)
    }

    @Test
    fun failsClosedWhenTheCertificateCannotBeStored() {
        // cert.pem 자리에 비어 있지 않은 폴더가 있다 — 임시 파일은 써지지만 그 자리로 옮길 수 없다.
        val dir = tempDir("tls")
        val occupied = File(dir, "cert.pem").apply { mkdir() }
        File(occupied, "keep").writeText("x")
        val tls = TlsSetup(envOf(on), { dir })

        assertNull(tls.material())
        assertTrue(tls.lastError, tls.lastError!!.startsWith("IllegalStateException: cannot write"))
        assertFalse(File(dir, "key.pem").exists())
    }

    @Test
    fun blankCertificatePathsMeanSelfSigned() {
        val dir = tempDir("tls")
        val tls = TlsSetup(envOf(on, "IRIS_TLS_CERT" to "  ", "IRIS_TLS_KEY" to ""), { dir })

        assertEquals("self-signed", tls.material()!!.source)
    }

    @Test
    fun failsClosedWithoutAWorkDir() {
        val tls = TlsSetup(envOf(on), { null })

        assertNull(tls.material())
        assertTrue(tls.lastError!!.contains("no private work dir"))
        assertTrue(tls.describe().startsWith("IrisTls{on, not ready: IllegalStateException"))
    }

    @Test
    fun loadsCertificateAndKeyFromEnvFiles() {
        val dir = tempDir("tls-files")
        val leafCert = SelfSignedCert.generate("leaf", listOf("iris.example.com"))
        val certFile = File(dir, "fullchain.pem").apply {
            writeText("comment line\n" + Pem.encode("CERTIFICATE", leafCert.certificateDer))
        }
        val keyFile = File(dir, "privkey.pem").apply {
            writeText(Pem.encode("PRIVATE KEY", leafCert.keyPair.private.encoded))
        }
        val tls = TlsSetup(
            envOf(on, "IRIS_TLS_CERT" to certFile.path, "IRIS_TLS_KEY" to " ${keyFile.path} "),
            { error("work dir must not be used when files are given") }
        )

        val material = tls.material()!!

        assertEquals("files", material.source)
        assertEquals(IrisTls.fingerprint(leafCert.certificateDer), material.fingerprintSha256)
        assertEquals(leafCert.keyPair.private, material.keyStore.getKey(IrisTls.KEY_ALIAS, material.password))
        assertEquals("IrisTls{on source=files}", tls.describe())
    }

    @Test
    fun certWithoutKeyOrKeyWithoutCertIsAnError() {
        val dir = tempDir("tls-files")
        val file = File(dir, "x.pem").apply { writeText("") }
        for (name in listOf("IRIS_TLS_CERT", "IRIS_TLS_KEY")) {
            // 하나만 준 것을 조용히 자체 서명으로 바꾸지 않는다.
            val tls = TlsSetup(envOf(on, name to file.path), { error("must not fall back to self-signed") })

            assertNull(name, tls.material())
            assertTrue(name, tls.lastError!!.contains("must be set together"))
        }
    }

    @Test
    fun unusableEnvFilesAreAnError() {
        val dir = tempDir("tls-files")
        val made = SelfSignedCert.generate("leaf", listOf("localhost"))
        val key = File(dir, "key.pem").apply { writeText(Pem.encode("PRIVATE KEY", made.keyPair.private.encoded)) }
        val empty = File(dir, "empty.pem").apply { writeText("no pem here") }
        val noFallback: () -> File? = { error("must not fall back to self-signed") }

        val missing = TlsSetup(envOf(on, "IRIS_TLS_CERT" to File(dir, "missing.pem").path, "IRIS_TLS_KEY" to key.path), noFallback)
        assertNull(missing.material())
        assertNotNull(missing.lastError)

        val noCert = TlsSetup(envOf(on, "IRIS_TLS_CERT" to empty.path, "IRIS_TLS_KEY" to key.path), noFallback)
        assertNull(noCert.material())
        assertTrue(noCert.lastError!!.contains("no certificate found in PEM"))

        val cert = File(dir, "cert.pem").apply { writeText(Pem.encode("CERTIFICATE", made.certificateDer)) }
        val noKey = TlsSetup(envOf(on, "IRIS_TLS_CERT" to cert.path, "IRIS_TLS_KEY" to empty.path), noFallback)
        assertNull(noKey.material())
        assertTrue(noKey.lastError!!.contains("no private key found in PEM"))
    }

    @Test
    fun errorClearsOnceTheCertificateLoads() {
        val dir = tempDir("tls")
        var available = false
        val tls = TlsSetup(envOf(on), { if (available) dir else null })

        assertNull(tls.material())
        assertNotNull(tls.lastError)
        available = true
        assertNotNull(tls.material())
        assertNull(tls.lastError)
    }

    @Test
    fun pemReadsEcAndRsaPkcs8Keys() {
        val ec = SelfSignedCert.generate("x", listOf("localhost")).keyPair.private
        assertTrue(Pem.privateKey(Pem.encode("PRIVATE KEY", ec.encoded)) is ECPrivateKey)

        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
        val parsed = Pem.privateKey("some text before\n" + Pem.encode("PRIVATE KEY", rsa.encoded))
        assertTrue(parsed is RSAPrivateKey)
        assertArrayEquals(rsa.encoded, parsed.encoded)
    }

    @Test
    fun pemRejectsKeysItCannotUse() {
        val garbage = runCatching { Pem.privateKey(Pem.encode("PRIVATE KEY", ByteArray(40) { 7 })) }.exceptionOrNull()
        assertTrue(garbage is IllegalStateException && garbage.message!!.contains("neither EC nor RSA"))

        val none = runCatching { Pem.privateKey("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n") }.exceptionOrNull()
        assertTrue(none is IllegalStateException && none.message!!.contains("no private key found"))
    }

    @Test
    fun pemBlocksKeepLabelsAndIgnoreSurroundingText() {
        val text = "junk\n" + Pem.encode("A", byteArrayOf(1, 2, 3)) + "between\n" + Pem.encode("B C", ByteArray(100) { it.toByte() })
        val blocks = Pem.blocks(text)

        assertEquals(listOf("A", "B C"), blocks.map { it.first })
        assertArrayEquals(byteArrayOf(1, 2, 3), blocks[0].second)
        assertArrayEquals(ByteArray(100) { it.toByte() }, blocks[1].second)
        // 64자에서 줄을 바꾼다 (openssl 과 같은 모양).
        assertTrue(Pem.encode("B C", ByteArray(100)).lines().all { it.length <= 64 })
        assertTrue(Pem.blocks("-----BEGIN A-----\nAAAA\n-----END B-----\n").isEmpty())
    }

    @Test
    fun largeNameListsStillProduceAValidCertificate() {
        // subjectAltName 이 64KB 를 넘으면 DER 길이가 3바이트가 된다.
        val names = (1..3000).map { "host-%05d.iris.example.com".format(it) } + "host-00001.iris.example.com"
        val made = SelfSignedCert.generate("big", names)
        val cert = Pem.certificates(Pem.encode("CERTIFICATE", made.certificateDer)).single()

        cert.verify(made.keyPair.public)
        assertTrue(made.certificateDer.size > 0x10000)
        assertEquals(3000, cert.subjectAlternativeNames.size) // 중복은 한 번만
    }
}
