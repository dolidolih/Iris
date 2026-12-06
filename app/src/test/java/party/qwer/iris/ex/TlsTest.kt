package party.qwer.iris.ex

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date

class TlsTest {
    private fun parse(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    @Test
    fun selfSignedCertificateParsesAndVerifies() {
        val made = SelfSignedCert.generate("iris-ex", listOf("localhost", "127.0.0.1", "iris.example.com", "::1"))
        val cert = parse(made.certificateDer)

        cert.verify(made.keyPair.public) // 서명이 틀리면 예외
        cert.checkValidity(Date())
        assertEquals(3, cert.version)
        assertEquals("CN=iris-ex", cert.subjectX500Principal.name)
        assertEquals(cert.subjectX500Principal, cert.issuerX500Principal)
        assertEquals(-1, cert.basicConstraints) // CA 아님
        assertEquals("SHA256withECDSA", cert.sigAlgName)

        // subjectAltName: 2 = dNSName, 7 = iPAddress
        val names = cert.subjectAlternativeNames.map { it[0] as Int to it[1].toString() }
        assertTrue(names.contains(2 to "localhost"))
        assertTrue(names.contains(2 to "iris.example.com"))
        assertTrue(names.contains(7 to "127.0.0.1"))
        assertTrue(names.any { it.first == 7 && it.second.contains(":") })
    }

    @Test
    fun validityFollowsRequestedDays() {
        val now = Date(1_800_000_000_000L)
        val cert = parse(SelfSignedCert.generate("x", listOf("localhost"), validDays = 10, now = now).certificateDer)
        assertEquals(now.time - 24L * 3600 * 1000, cert.notBefore.time)
        assertEquals(now.time + 10L * 24 * 3600 * 1000, cert.notAfter.time)
    }

    @Test
    fun farFutureExpiryUsesGeneralizedTime() {
        // 2050년 이후는 UTCTime 으로 적을 수 없다.
        val cert = parse(SelfSignedCert.generate("x", listOf("localhost"), validDays = 365 * 40).certificateDer)
        assertTrue(cert.notAfter.time > Date().time + 39L * 365 * 24 * 3600 * 1000)
    }

    @Test
    fun pemRoundTrip() {
        val made = SelfSignedCert.generate("iris-ex", listOf("localhost"))
        val certPem = Pem.encode("CERTIFICATE", made.certificateDer)
        val keyPem = Pem.encode("PRIVATE KEY", made.keyPair.private.encoded)

        val certs = Pem.certificates(certPem + certPem)
        assertEquals(2, certs.size)
        assertArrayEquals(made.certificateDer, certs[0].encoded)
        assertArrayEquals(made.keyPair.private.encoded, Pem.privateKey(keyPem).encoded)
    }

    @Test
    fun legacyKeyFormatGetsAHelpfulError() {
        val pem = "-----BEGIN EC PRIVATE KEY-----\nAAAA\n-----END EC PRIVATE KEY-----\n"
        val error = runCatching { Pem.privateKey(pem) }.exceptionOrNull()
        assertTrue(error is IllegalStateException && error.message!!.contains("PKCS#8"))
    }

    @Test
    fun fingerprintMatchesOpensslNotation() {
        assertEquals(
            "E3:B0:C4:42:98:FC:1C:14:9A:FB:F4:C8:99:6F:B9:24:27:AE:41:E4:64:9B:93:4C:A4:95:99:1B:78:52:B8:55",
            IrisTls.fingerprint(ByteArray(0))
        )
    }

    @Test
    fun namesThatOnlyLookLikeAddressesBecomeDnsNames() {
        // ':' 이 있으면 IPv6 로 읽어 보지만, 주소가 아니면 이름으로 넣는다 (DNS 조회는 하지 않는다).
        val made = SelfSignedCert.generate("names", listOf("not:an:address", "::1", "10.0.0.7", "iris.example.com"))
        val sans = parse(made.certificateDer).subjectAlternativeNames.map { it[0] as Int to it[1] as String }

        assertEquals(
            listOf(2 to "not:an:address", 7 to "0:0:0:0:0:0:0:1", 7 to "10.0.0.7", 2 to "iris.example.com"),
            sans
        )
    }
}
