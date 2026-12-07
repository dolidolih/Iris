package party.qwer.iris.ex

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException

class KakaoStateTest {
    private var now = 5_000L
    private val logs = ArrayList<String>()
    private val reasons = ArrayList<String>()

    private var pkg: () -> KakaoPackage? = { KakaoPackage("26.10.0", 2610000, "2026-12-01 03:00:00") }
    private var proc: () -> KakaoProcess? = { KakaoProcess(1234, 1_700_000_000_000) }
    private var mtime: () -> Long? = { 42L }
    private var startOf: (Int) -> Long? = { pid -> proc()?.takeIf { it.pid == pid }?.startMs }

    private fun watch() = KakaoWatch(
        packageInfo = { pkg() },
        process = { proc() },
        startOf = { pid -> startOf(pid) },
        refererMtime = { mtime() },
        onChange = { reasons.add(it) },
        clock = { now },
        log = { logs.add(it) }
    )

    @Test
    fun theFirstPollIsABaselineAndChangesTriggerARefresh() {
        val watch = watch()
        assertEquals(KakaoInfo(null, null, null, null, null, null, 0, null, 0, null, null, null), watch.info())

        assertEquals(emptyList<String>(), watch.poll())
        assertTrue(logs.single().startsWith("KakaoState: version=26.10.0(2610000)"))
        assertEquals(emptyList<String>(), watch.poll())
        assertTrue(reasons.isEmpty())

        // 자동 업데이트: 버전·업데이트 시각이 바뀌고 프로세스가 다시 떴다.
        pkg = { KakaoPackage("26.10.1", 2610100, "2026-12-07 04:00:00") }
        proc = { KakaoProcess(5678, 1_700_000_100_000) }
        now += 30_000
        assertEquals(listOf("version", "last_update_time", "process"), watch.poll())
        assertEquals(listOf("kakao:version,last_update_time,process"), reasons)
        assertTrue(logs.last().startsWith("KakaoState: changed [version,last_update_time,process]"))

        // 설정 파일만 다시 쓰였다.
        mtime = { 43L }
        assertEquals(listOf("referer_mtime"), watch.poll())

        val info = watch.info()
        assertEquals(KakaoInfo("26.10.1", 2610100, "2026-12-07 04:00:00", 5678, 1_700_000_100_000, 43, 4, now, 2, "referer_mtime", now, null), info)
        val json = watch.infoJson().jsonObject
        assertEquals("26.10.1", json["version_name"]!!.jsonPrimitive.content)
    }

    @Test
    fun aFailedReadDoesNotLookLikeAChange() {
        val watch = watch()
        watch.poll()
        pkg = { throw IOException("dumpsys gone") }
        proc = { throw IOException("proc gone") }
        mtime = { throw IOException("stat gone") }
        assertEquals(listOf("referer_mtime"), watch.poll()) // mtime 은 값이 없어진 것으로 본다
        val info = watch.info()
        assertEquals("26.10.0", info.version_name)
        assertEquals(1234, info.pid)
        assertEquals(
            "package: java.io.IOException: dumpsys gone; process: java.io.IOException: proc gone; referer mtime: java.io.IOException: stat gone",
            info.last_error
        )
    }

    /** 업데이트 없이 카카오톡 프로세스만 다시 뜬 경우 — 다시 읽기를 부른다. */
    @Test
    fun aProcessRestartWithoutAnUpdateTriggersARefresh() {
        val watch = watch()
        watch.poll()
        proc = { KakaoProcess(1234, 1_700_000_500_000) } // 같은 PID 가 다시 쓰여도 시작 시각이 다르다
        assertEquals(listOf("process"), watch.poll())
        proc = { KakaoProcess(4321, 1_700_000_500_000) }
        assertEquals(listOf("process"), watch.poll())
        assertEquals(listOf("kakao:process", "kakao:process"), reasons)
        assertEquals(1_700_000_500_000L, watch.info().process_start_ms)
        assertEquals("process", watch.info().last_change)
    }

    /** 답장 직전 확인: 시작 시각이 그대로면 아무것도 하지 않고, 바뀌었으면 바로 다시 읽게 한다. */
    @Test
    fun aRestartIsCaughtRightBeforeASend() {
        val watch = watch()
        watch.poll()
        assertFalse(watch.checkProcess())
        assertEquals(1L, watch.info().polls)

        // 카카오톡이 같은 PID 로, 혹은 다른 PID 로 다시 떴다
        proc = { KakaoProcess(1234, 1_700_000_900_000) }
        assertTrue(watch.checkProcess())
        assertEquals(listOf("kakao:process"), reasons)
        assertFalse(watch.checkProcess())

        // 프로세스가 사라졌다 → 확인하고, 없는 동안에는 답장마다 /proc 를 뒤지지 않는다
        proc = { null }
        assertTrue(watch.checkProcess())
        assertFalse(watch.checkProcess())

        // stat 을 못 읽는 경우는 정기 확인에 맡긴다
        proc = { KakaoProcess(7, null) }
        watch.poll()
        startOf = { throw IOException("denied") }
        assertFalse(watch.checkProcess())
        startOf = { 1L }
        assertTrue(watch.checkProcess())
    }

    /** 카카오톡이 떠 있지 않았다가 뜬 경우 — 정기 확인을 꺼 두어도 답장 직전에 잡는다 (5초에 한 번만 /proc 을 훑음). */
    @Test
    fun aProcessThatStartsLaterIsFoundBeforeASend() {
        var scans = 0
        proc = { scans++; null }
        val watch = watch()
        watch.poll()
        assertEquals(1, scans)
        assertFalse(watch.checkProcess())
        assertEquals(2, scans)
        assertFalse(watch.checkProcess()) // 5초 안에는 다시 훑지 않는다
        assertEquals(2, scans)

        proc = { scans++; KakaoProcess(42, 9L) }
        now += 5_000
        assertTrue(watch.checkProcess())
        assertEquals(listOf("kakao:process"), reasons)
        assertEquals(42, watch.info().pid)

        // 훑다가 실패해도 답장은 막지 않는다
        val failing = KakaoWatch({ null }, { throw IOException("denied") }, { null }, { null }, {}, { 0 }, {})
        assertFalse(failing.checkProcess())
    }

    @Test
    fun aPackageReadErrorKeepsThePreviousVersion() {
        val watch = watch()
        watch.poll()
        pkg = { KakaoPackage(null, null, null, "dumpsys: denied") }
        assertEquals(emptyList<String>(), watch.poll())
        assertEquals("26.10.0", watch.info().version_name)
        assertEquals("package: dumpsys: denied", watch.info().last_error)
    }

    @Test
    fun dumpsysReadNeverThrows() {
        assertEquals(KakaoPackage("1.0", null, null), Dumpsys.read { cmd -> assertEquals(Dumpsys.COMMAND, cmd); "versionName=1.0" })
        assertEquals(KakaoPackage(null, null, null, "no package info in dumpsys output"), Dumpsys.read { "" })
        assertEquals(KakaoPackage(null, null, null, "java.io.IOException: nope"), Dumpsys.read { throw IOException("nope") })
    }

    @Test
    fun kakaoTalkStoppingAndStartingCounts() {
        proc = { null }
        pkg = { null }
        val watch = watch()
        watch.poll()
        assertTrue(logs.single().contains("version=null(null) lastUpdateTime=null pid=null processStartMs=null"))
        proc = { KakaoProcess(99, null) }
        assertEquals(listOf("process"), watch.poll())
        proc = { null }
        assertEquals(listOf("process"), watch.poll())
        assertNull(watch.info().pid)
        // 처음 실패 → 지난 값 없음
        val failing = KakaoWatch({ throw IOException("x") }, { throw IOException("y") }, { null }, { null }, {}, { 0 }, {})
        failing.poll()
        assertNull(failing.info().version_name)
        assertNull(failing.info().pid)
    }

    @Test
    fun snapshotsCompareFieldByField() {
        val a = KakaoSnapshot(KakaoPackage("1", 1, "t"), null, null)
        assertEquals(listOf("version"), a.diff(a.copy(pkg = KakaoPackage("1", 2, "t"))))
        assertEquals(listOf("version", "last_update_time"), a.diff(a.copy(pkg = null)))
        assertEquals(listOf("version", "last_update_time"), a.copy(pkg = null).diff(a))
        assertEquals(emptyList<String>(), a.diff(a))
    }

    @Test
    fun startPollsOnceRegistersAndSchedules() {
        val watch = watch()
        var scheduled: Pair<Long, Runnable>? = null
        watch.start(10_000) { ms, task -> scheduled = ms to task }
        assertEquals(10_000L, scheduled!!.first)
        assertEquals(1L, watch.info().polls)
        scheduled!!.second.run()
        assertEquals(2L, watch.info().polls)
        assertTrue(ExInfoSections.snapshot().containsKey("kakao"))

        val once = watch()
        once.start(0) { _, _ -> fail("interval 0 must not schedule") }
        assertEquals(1L, once.info().polls)
    }

    @Test
    fun theDefaultSchedulerKeepsPolling() {
        val watch = watch()
        watch.start(20)
        val deadline = System.currentTimeMillis() + 5_000
        while (watch.info().polls < 3 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(watch.info().polls >= 3)
    }

    @Test
    fun pollIntervalFromEnv() {
        assertEquals(30_000L, KakaoWatch.intervalFrom(null))
        assertEquals(0L, KakaoWatch.intervalFrom(" OFF "))
        assertEquals(0L, KakaoWatch.intervalFrom("0"))
        assertEquals(0L, KakaoWatch.intervalFrom("-1"))
        assertEquals(1_000L, KakaoWatch.intervalFrom("10"))
        assertEquals(60_000L, KakaoWatch.intervalFrom("60000"))
        assertEquals(30_000L, KakaoWatch.intervalFrom("soon"))
    }

    // ── dumpsys ─────────────────────────────

    @Test
    fun dumpsysPackageOutputIsParsed() {
        val text = """
            Packages:
              Package [com.kakao.talk] (abc123):
                userId=10123
                versionCode=2610100 minSdk=28 targetSdk=35
                versionName=26.10.1
                timeStamp=2026-12-07 04:00:00
                firstInstallTime=2026-01-01 00:00:00
                lastUpdateTime=2026-12-07 04:00:01
        """.trimIndent()
        assertEquals(KakaoPackage("26.10.1", 2610100, "2026-12-07 04:00:01"), Dumpsys.parsePackage(text))
        assertNull(Dumpsys.parsePackage(null))
        assertNull(Dumpsys.parsePackage("Unable to find package: com.kakao.talk"))
        assertEquals(KakaoPackage(null, null, "x"), Dumpsys.parsePackage("lastUpdateTime=x"))
    }

    @Test
    fun commandsRunWithATimeout() {
        val dir = tempDir("cmd")
        assertEquals("versionName=1\n", CommandRunner.run(listOf("sh", "-c", "echo versionName=1"), dir))
        assertEquals("x\n", CommandRunner.run(listOf("echo", "x"), null))
        assertTrue(dir.list()!!.isEmpty()) // 임시 출력 파일은 지운다
        try {
            CommandRunner.run(listOf("sh", "-c", "exit 3"), dir)
            fail()
        } catch (e: IOException) {
            assertEquals("sh exited with 3", e.message)
        }
        try {
            CommandRunner.run(listOf("sleep", "5"), dir, timeoutMs = 100)
            fail()
        } catch (e: IOException) {
            assertEquals("sleep timed out", e.message)
        }
        try {
            CommandRunner.run(listOf("no-such-command-iris-ex"), dir)
            fail()
        } catch (e: IOException) {
            assertTrue(dir.list()!!.isEmpty())
        }
    }

    // ── /proc ─────────────────────────────

    private fun fakeProc(): File {
        val root = tempDir("proc")
        fun proc(pid: Int, cmdline: String, stat: String?) {
            val dir = File(root, "$pid").apply { mkdirs() }
            File(dir, "cmdline").writeText(cmdline)
            if (stat != null) File(dir, "stat").writeText(stat)
        }
        // starttime(22번째) = 12345 tick = 123.45초
        val fields = (3..52).map { if (it == 22) "12345" else "0" }.joinToString(" ")
        proc(300, "com.kakao.talk:push\u0000", null)
        proc(200, "com.kakao.talk\u0000\u0000", "200 (com.kakao) talk) $fields\n")
        proc(100, "zygote64\u0000", null)
        File(root, "self").mkdirs()
        File(root, "stat").writeText("cpu  1 2 3\nbtime 1700000000\nprocesses 5\n")
        return root
    }

    @Test
    fun theMainProcessIsFoundAndItsStartTimeComputed() {
        val root = fakeProc()
        assertEquals(KakaoProcess(200, 1_700_000_000_000 + 123_450), ProcStat.find(root, "com.kakao.talk"))
        assertNull(ProcStat.find(root, "com.example"))
        assertNull(ProcStat.find(File(root, "nope"), "com.kakao.talk"))
    }

    @Test
    fun brokenProcFilesAreTolerated() {
        val root = fakeProc()
        // cmdline 을 읽을 수 없는 프로세스는 건너뛴다
        File(root, "50").mkdirs()
        File(root, "50/cmdline").mkdirs()
        assertEquals(200, ProcStat.find(root, "com.kakao.talk")!!.pid)
        // stat 이 짧거나 btime 이 없으면 시작 시각은 모른다
        File(root, "200/stat").writeText("200 (x) S 1\n")
        assertNull(ProcStat.startMs(root, 200))
        assertNull(ProcStat.startMs(root, 300))
    }
}
