package party.qwer.iris.ex

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import party.qwer.iris.KakaoHardwarePrefs
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 답장 referer·recipient_id 를 "지금 값"으로 유지하는지 — 카카오톡 설정 파일을 임시 폴더에 흉내 낸다.
 * 값은 가짜다 (`ref-…`).
 */
class SenderStateTest {
    private var now = 1_000_000L
    private val logs = ArrayList<String>()
    private val secrets = ArrayList<String>()

    private fun appDir(): String = tempDir("sender").path + "/"

    private fun tracker(appPath: String?, retryMs: Long = 5_000) = SenderTracker(
        sources = { SenderTracker.refererFiles(appPath) },
        readReferer = { SenderTracker.readRefererAt(appPath) },
        clock = { now },
        log = { logs.add(it) },
        onSecret = { secrets.add(it) },
        retryMs = retryMs
    )

    /** 26.10 이전: shared_prefs XML */
    private fun writeXml(appPath: String, referer: String, mtime: Long) {
        val file = File(appPath + KakaoHardwarePrefs.XML_RELATIVE_PATH)
        file.parentFile!!.mkdirs()
        file.writeText("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n" +
            "    <string name=\"NotificationReferer\">$referer</string>\n</map>\n")
        file.setLastModified(mtime)
    }

    /** 26.10+: DataStore(protobuf PreferenceMap) */
    private fun writeDataStore(appPath: String, bytes: ByteArray, mtime: Long) {
        val file = File(appPath + KakaoHardwarePrefs.DATASTORE_RELATIVE_PATH)
        file.parentFile!!.mkdirs()
        file.writeBytes(bytes)
        file.setLastModified(mtime)
    }

    private fun dataStore(key: String, value: String): ByteArray {
        fun len(field: Int, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write((field shl 3) or 2)
            out.write(payload.size)
            out.write(payload)
            return out.toByteArray()
        }
        val valueMsg = len(5, value.toByteArray())
        val entry = len(1, key.toByteArray()) + len(2, valueMsg)
        return len(1, entry)
    }

    @Test
    fun aRewrittenPrefsFileIsPickedUpOnTheNextSend() {
        val app = appDir()
        writeXml(app, "ref-old-0001", 1_000_000)
        val sender = tracker(app)
        sender.start { 4242L }

        assertEquals("ref-old-0001", sender.referer("startup-value"))

        // 카카오톡이 설정을 다시 썼다 — 크기가 같아도 mtime 이 다르다.
        writeXml(app, "ref-new-0002", 2_000_000)
        now += 10
        assertEquals("ref-new-0002", sender.referer("startup-value"))

        val info = sender.info()
        assertTrue(info.referer_known)
        assertEquals(SenderTracker.hashOf("ref-new-0002"), info.referer_hash)
        assertEquals(1L, info.referer_changes)
        assertEquals(now, info.referer_changed_at_ms)
        assertEquals(2_000_000L, info.referer_sources.single { it.exists }.mtime_ms)
        assertEquals(listOf("ref-old-0001", "ref-new-0002"), secrets.distinct())
        // 로그·/ex/info 어디에도 값 자체는 없다.
        val everything = logs.joinToString("\n") + sender.infoJson().toString()
        assertFalse(everything.contains("ref-old-0001"))
        assertFalse(everything.contains("ref-new-0002"))
        assertTrue(logs.any { it.contains("referer changed ${SenderTracker.hashOf("ref-old-0001")} -> ${SenderTracker.hashOf("ref-new-0002")}") })
    }

    /** 26.10 이전 카카오톡(예: 26.4)은 referer 를 XML 에만 둔다 — DataStore 파일이 없다. */
    @Test
    fun before2610TheXmlFileAloneIsFollowed() {
        val app = appDir()
        writeXml(app, "ref-xml-0001", 1_000_000)
        val sender = tracker(app)
        assertEquals("ref-xml-0001", sender.referer("startup-value"))
        val sources = sender.info().referer_sources
        assertEquals(listOf(false, true), sources.map { it.exists })
        assertTrue(sources[1].path.endsWith("shared_prefs/KakaoTalk.hw.perferences.xml"))

        // 값은 그대로 두고 다시 쓰기만 했다 — 다시 읽지만 바뀐 것은 아니다.
        File(app + KakaoHardwarePrefs.XML_RELATIVE_PATH).setLastModified(1_200_000)
        assertEquals("ref-xml-0001", sender.referer("startup-value"))
        assertEquals(0L, sender.info().referer_changes)

        // 같은 크기의 값으로 다시 써도 mtime 으로 알아챈다.
        writeXml(app, "ref-xml-0002", 1_500_000)
        assertEquals("ref-xml-0002", sender.referer("startup-value"))
        assertEquals(1_500_000L, sender.sourceMtimeMs())

        // 쓰다 만 XML — 값을 찾지 못하면 이전 값.
        val xml = File(app + KakaoHardwarePrefs.XML_RELATIVE_PATH)
        xml.writeText("<?xml version='1.0'?>\n<map>\n    <string name=\"NotificationReferer\">")
        xml.setLastModified(1_600_000)
        assertEquals("ref-xml-0002", sender.referer("startup-value"))
        assertEquals(1L, sender.info().read_failures)

        // 파일이 지워져도 이전 값.
        xml.delete()
        assertEquals("ref-xml-0002", sender.referer("startup-value"))
        writeXml(app, "ref-xml-0003", 1_700_000)
        assertEquals("ref-xml-0003", sender.referer("startup-value"))
        assertEquals(2L, sender.info().referer_changes)
    }

    @Test
    fun theProcessCheckRunsBeforeEverySendOutsideTheLock() {
        var checks = 0
        lateinit var sender: SenderTracker
        sender = SenderTracker(
            sources = { emptyList() }, readReferer = { "ref-pre-0001" },
            // KakaoWatch 가 하듯 다른 스레드에서 refresh 해도 막히지 않는다
            beforeSend = { checks++; val t = Thread { sender.refresh("kakao:process") }; t.start(); t.join(2_000) }
        )
        assertEquals("ref-pre-0001", sender.referer("startup-value"))
        assertEquals(1, checks)
        assertEquals("kakao:process", sender.info().last_refresh_reason)
    }

    @Test
    fun refreshListenersRunAndTheirFailuresAreContained() {
        val reasons = ArrayList<String>()
        val sender = SenderTracker(sources = { emptyList() }, readReferer = { "ref-listen-01" }, log = { logs.add(it) })
        sender.addRefreshListener { reasons.add(it) }
        sender.addRefreshListener { throw IllegalStateException("handle gone") }
        sender.refresh("kakao:process")
        assertEquals(listOf("kakao:process"), reasons)
        assertTrue(logs.any { it == "SenderState: refresh listener failed: java.lang.IllegalStateException: handle gone" })
    }

    @Test
    fun theDataStoreFileOf2610IsFollowedToo() {
        val app = appDir()
        writeDataStore(app, dataStore("NotificationReferer", "ref-ds-0001"), 1_000_000)
        val sender = tracker(app)
        assertEquals("ref-ds-0001", sender.referer("startup-value"))

        writeDataStore(app, dataStore("NotificationReferer", "ref-ds-0002"), 3_000_000)
        assertEquals("ref-ds-0002", sender.referer("startup-value"))
        assertEquals(3_000_000L, sender.sourceMtimeMs())
    }

    @Test
    fun anUnchangedFileIsNotReadAgain() {
        var reads = 0
        val sender = SenderTracker(
            sources = { emptyList() },
            readReferer = { reads++; "ref-same-0001" },
            clock = { now },
            log = { logs.add(it) }
        )
        repeat(5) { assertEquals("ref-same-0001", sender.referer("startup-value")) }
        assertEquals(1, reads)
        assertEquals(now, sender.info().last_check_at_ms)
    }

    @Test
    fun aParseFailureKeepsThePreviousValueAndRetriesLater() {
        val app = appDir()
        writeDataStore(app, dataStore("NotificationReferer", "ref-good-0001"), 1_000_000)
        val sender = tracker(app, retryMs = 5_000)
        assertEquals("ref-good-0001", sender.referer("startup-value"))

        // 쓰는 도중의 파일 — protobuf 가 깨져 값을 찾지 못한다.
        writeDataStore(app, byteArrayOf(0x0a, 0x7f, 0x01), 2_000_000)
        assertEquals("ref-good-0001", sender.referer("startup-value"))
        assertEquals(1L, sender.info().read_failures)
        assertEquals("not found", sender.info().last_error)
        assertEquals(0L, sender.info().referer_changes)

        // 재시도 간격 전에는 다시 읽지 않고, 지난 뒤에 다시 읽는다. 실패 로그는 한 번만.
        now += 1_000
        sender.referer("startup-value")
        assertEquals(1L, sender.info().read_failures)
        now += 5_000
        assertEquals("ref-good-0001", sender.referer("startup-value"))
        assertEquals(2L, sender.info().read_failures)
        assertEquals(1, logs.count { it.contains("re-read failed") })

        // 다 쓴 파일 — 다음 확인 때 새 값.
        writeDataStore(app, dataStore("NotificationReferer", "ref-good-0002"), 3_000_000)
        assertEquals("ref-good-0002", sender.referer("startup-value"))
        assertNull(sender.info().last_error)
        assertEquals(1L, sender.info().referer_changes)
    }

    @Test
    fun withNothingReadableTheStartupValueIsUsed() {
        val sender = tracker(null)
        assertEquals("startup-value", sender.referer("startup-value"))
        val info = sender.info()
        assertFalse(info.referer_known)
        assertNull(info.referer_hash)
        assertTrue(info.referer_sources.isEmpty())
        assertNull(sender.sourceMtimeMs())
        assertTrue(logs.single().contains("re-read failed — keeping none (not found)"))
    }

    @Test
    fun aReaderExceptionIsRecorded() {
        val sender = SenderTracker(sources = { emptyList() }, readReferer = { throw IllegalStateException("boom") }, log = { logs.add(it) })
        assertEquals("startup-value", sender.referer("startup-value"))
        assertEquals("java.lang.IllegalStateException: boom", sender.info().last_error)
    }

    @Test
    fun recipientIdComesFromTheDbAndFallsBackToTheStoredId() {
        var dbValue: Long? = 0L
        val sender = SenderTracker(sources = { emptyList() }, readReferer = { null }, clock = { now }, log = { logs.add(it) })

        // start 전에는 DB 를 볼 수 없다 — 저장된 값.
        assertEquals(77L, sender.botId(77L))

        sender.start { dbValue }
        assertEquals(77L, sender.botId(77L)) // 0 은 못 찾은 것
        dbValue = null
        assertFalse(sender.refresh("test"))
        assertEquals(77L, sender.botId(77L))

        dbValue = 500L
        assertTrue(sender.refresh("test"))
        assertEquals(500L, sender.botId(77L))
        assertNull(sender.info().recipient_id_changed_at_ms)
        assertFalse(sender.refresh("same"))

        dbValue = 600L
        now += 5
        assertTrue(sender.refresh("account-changed"))
        assertEquals(600L, sender.botId(77L))
        val info = sender.info()
        assertEquals("600", info.recipient_id)
        assertEquals(1L, info.recipient_id_changes)
        assertEquals(now, info.recipient_id_changed_at_ms)
        assertEquals(5L, info.refreshes)
        assertEquals("account-changed", info.last_refresh_reason)
        assertTrue(logs.any { it == "SenderState: recipient_id changed 500 -> 600" })
    }

    @Test
    fun recipientIdIsLookedUpAgainOnlyWhenTheSourceChanges() {
        val app = appDir()
        writeXml(app, "ref-acct-0001", 1_000_000)
        var lookups = 0
        val sender = tracker(app)
        sender.start { lookups++; 900L }
        assertEquals(1, lookups)
        repeat(3) { assertEquals(900L, sender.botId(1L)) }
        assertEquals(1, lookups)

        writeXml(app, "ref-acct-0002", 2_000_000)
        assertEquals(900L, sender.botId(1L))
        assertEquals(2, lookups)
    }

    @Test
    fun aFailingDbLookupIsLoggedAndRetriedLater() {
        var lookups = 0
        var result: () -> Long? = { throw IllegalStateException("db closed") }
        val sender = SenderTracker(
            sources = { emptyList() }, readReferer = { null }, clock = { now }, log = { logs.add(it) }, botIdRetryMs = 30_000
        )
        sender.start { lookups++; result() }
        assertEquals(5L, sender.botId(5L))
        assertEquals(1, lookups)
        // 간격 안에는 답장마다 DB 를 뒤지지 않는다
        now += 10_000
        assertEquals(5L, sender.botId(5L))
        assertEquals(1, lookups)
        // 간격이 지나면 다시 찾고, 찾으면 그 값
        result = { 808L }
        now += 30_000
        assertEquals(808L, sender.botId(5L))
        assertEquals(2, lookups)
        assertEquals(808L, sender.botId(5L))
        assertEquals(2, lookups)
        assertTrue(logs.any { it.contains("bot id lookup failed: java.lang.IllegalStateException: db closed") })
    }

    @Test
    fun startRegistersTheSenderSection() {
        val sender = SenderTracker(sources = { emptyList() }, readReferer = { "ref-section-01" })
        sender.start { 31L }
        val section = ExInfoSections.snapshot().getValue("sender").jsonObject
        assertTrue(section.containsKey("referer_hash"))
        assertEquals("31", section["recipient_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun hashesAreShortAndStable() {
        assertEquals(SenderTracker.hashOf("a"), SenderTracker.hashOf("a"))
        assertTrue(Regex("^sha256:[0-9a-f]{12}$").matches(SenderTracker.hashOf("ref-x")))
        assertTrue(SenderTracker.refererFiles(null).isEmpty())
        assertNull(SenderTracker.readRefererAt(null))
    }
}
