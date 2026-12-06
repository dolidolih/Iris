package party.qwer.iris.ex

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * SelfSignedCert — 외부 라이브러리 없이 자체 서명 X.509 v3 인증서(ECDSA P-256)를 만든다.
 *
 * `app_process` 데몬에는 BouncyCastle 의 인증서 빌더도, AndroidKeyStore 도 없다(앱 컨텍스트가
 * 아님). 인증서 하나 만들자고 의존성을 늘리는 대신 필요한 DER 구조만 직접 쓴다.
 *
 * 만드는 것: 버전 3, 무작위 일련번호, `CN=<commonName>`, 유효기간, P-256 공개키,
 * 확장 2개(basicConstraints CA:FALSE, subjectAltName). 서명은 ecdsa-with-SHA256.
 *
 * android 의존성이 없어 JVM 단위 테스트에서 `CertificateFactory` 로 다시 읽어 검증한다.
 */
object SelfSignedCert {
    class Result(val keyPair: KeyPair, val certificateDer: ByteArray)

    private val OID_ECDSA_SHA256 = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_SUBJECT_ALT_NAME = intArrayOf(2, 5, 29, 17)

    /**
     * @param names subjectAltName 에 넣을 호스트 이름/IP. IP 로 읽히는 값은 iPAddress,
     *              나머지는 dNSName 으로 들어간다.
     */
    fun generate(
        commonName: String,
        names: List<String>,
        validDays: Int = 3650,
        now: Date = Date(),
        random: SecureRandom = SecureRandom()
    ): Result {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        val keyPair = generator.generateKeyPair()

        val serial = BigInteger(159, random).add(BigInteger.ONE)
        val notBefore = Date(now.time - 24L * 3600 * 1000)
        val notAfter = Date(now.time + validDays.toLong() * 24 * 3600 * 1000)
        val name = seq(set(seq(oid(OID_COMMON_NAME), utf8(commonName))))
        val signatureAlgorithm = seq(oid(OID_ECDSA_SHA256))

        val extensions = seq(
            // basicConstraints: critical, CA:FALSE (빈 SEQUENCE)
            seq(oid(OID_BASIC_CONSTRAINTS), bool(true), octet(seq())),
            seq(oid(OID_SUBJECT_ALT_NAME), octet(seq(*names.distinct().map(::generalName).toTypedArray())))
        )

        val tbs = seq(
            tagged(0xA0, integer(BigInteger.valueOf(2))),
            integer(serial),
            signatureAlgorithm,
            name,
            seq(time(notBefore), time(notAfter)),
            name,
            // EC 공개키의 getEncoded() 는 이미 SubjectPublicKeyInfo DER 이다.
            keyPair.public.encoded,
            tagged(0xA3, extensions)
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private, random)
        signer.update(tbs)
        val signature = signer.sign()

        return Result(keyPair, seq(tbs, signatureAlgorithm, bitString(signature)))
    }

    // ── DER 조각 ─────────────────────────────────────────────

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val n = content.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xff) }
            else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xff); out.write(n and 0xff) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts))
    private fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts))
    private fun tagged(tag: Int, content: ByteArray) = tlv(tag, content)
    private fun integer(value: BigInteger) = tlv(0x02, value.toByteArray())
    private fun bool(value: Boolean) = tlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0))
    private fun octet(content: ByteArray) = tlv(0x04, content)
    private fun utf8(value: String) = tlv(0x0C, value.toByteArray(Charsets.UTF_8))
    private fun bitString(content: ByteArray) = tlv(0x03, byteArrayOf(0) + content)

    private fun oid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = ArrayList<Int>()
            stack.add(v and 0x7f)
            v = v shr 7
            while (v > 0) {
                stack.add((v and 0x7f) or 0x80)
                v = v shr 7
            }
            for (j in stack.indices.reversed()) out.write(stack[j])
        }
        return tlv(0x06, out.toByteArray())
    }

    /** 2049년까지는 UTCTime, 그 뒤는 GeneralizedTime (RFC 5280 4.1.2.5). */
    private fun time(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val year = SimpleDateFormat("yyyy", Locale.US).apply { timeZone = utc }.format(date).toInt()
        return if (year < 2050) {
            val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            tlv(0x17, f.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val f = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            tlv(0x18, f.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /** dNSName [2] 또는 iPAddress [7]. 이름 해석(DNS 조회)은 하지 않는다. */
    private fun generalName(value: String): ByteArray {
        val isIp = IPV4.matches(value) || value.contains(':')
        if (isIp) {
            val address = runCatching { InetAddress.getByName(value).address }.getOrNull()
            if (address != null) return tlv(0x87, address)
        }
        return tlv(0x82, value.toByteArray(Charsets.US_ASCII))
    }
}
