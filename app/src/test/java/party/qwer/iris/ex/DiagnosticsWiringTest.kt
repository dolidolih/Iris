package party.qwer.iris.ex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import party.qwer.iris.WorkDirs
import java.io.File

/**
 * 데몬이 쓰는 기본 연결 — [ExLog], [SenderState], [KakaoState] 싱글턴을 가짜 없이 부른다.
 * 기기 밖이라 카카오톡 폴더·dumpsys 가 없으므로 "없을 때" 동작을 확인한다 (DefaultWiringTest 와 같은 방식).
 */
class DiagnosticsWiringTest {
    @Test
    fun exLogWrapsStdoutAndWritesToTheWorkDir() {
        val out = System.out
        val err = System.err
        try {
            // 이 JVM 에서 ExLog.start 를 부르는 테스트는 이것 하나다.
            assertTrue(ExLog.start())
            assertFalse(ExLog.start()) // 두 번 감싸지 않는다
            val marker = "wiring-marker-${System.nanoTime()}"
            println(marker)
            System.err.println("$marker-err")
            // Gradle 은 IRIS_* 를 지우고 IRIS_WORK_DIR 만 빌드 폴더로 준다 — 기본 설정(파일 켬)이다.
            val file = ExLog.hub!!.file!!.file
            assertEquals(File(WorkDirs.sub("logs"), "iris.log"), file)
            val text = file.readText()
            assertTrue(text.contains("INFO $marker"))
            assertTrue(text.contains("ERROR $marker-err"))
            assertTrue(ExLog.ring.since(0, ExDiagnostics.MAX_LIMIT).entries.any { it.message == marker })
            assertTrue(ExInfoSections.snapshot().containsKey("logs"))
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
    }

    @Test
    fun startWiresTheSingletons() {
        ExDiagnostics.start { null }
        assertEquals("start", SenderState.info().last_refresh_reason)
        assertTrue(KakaoState.info().polls >= 1)
        assertTrue(ExInfoSections.snapshot().keys.containsAll(setOf("sender", "kakao")))
    }

    @Test
    fun senderStateWithoutKakaoTalkUsesTheStartupValues() {
        assertEquals("startup-value", SenderState.referer("startup-value"))
        assertEquals(12L, SenderState.botId(12L))
        assertNull(SenderState.sourceMtimeMs())
        assertFalse(SenderState.info().referer_known)
    }

    @Test
    fun kakaoStateWithoutKakaoTalkRecordsTheMissingPieces() {
        KakaoState.poll()
        val info = KakaoState.info()
        assertNull(info.version_name)
        assertNull(info.pid)
        assertTrue(info.last_error!!.startsWith("package: "))
        assertSame(KakaoState, KakaoState)
        // 이 JVM 이 도는 리눅스의 /proc — init(1) 은 언제나 있다
        assertTrue(ProcStat.startMs(1)!! > 0)
        assertFalse(KakaoState.checkProcess()) // 카카오톡을 본 적이 없다
    }

    @Test
    fun kakaoChangesRefreshTheSenderSingleton() {
        refreshSender("kakao:test")
        assertEquals("kakao:test", SenderState.info().last_refresh_reason)
    }

    /**
     * 두 싱글턴이 서로를 가리킨다. 어느 쪽이 먼저 초기화되어도 상대를 null 로 붙잡지 않아야 한다 —
     * 묶인 참조(SenderState::refresh)였다면 SenderState 를 먼저 건드린 데몬에서 KakaoState 의 referer mtime·refresh 가
     * NullPointerException 이 된다. 새 클래스로더에서 초기화 순서를 정해 확인한다.
     */
    @Test
    fun singletonsWorkWhicheverIsInitializedFirst() {
        for (first in listOf("SenderState", "KakaoState")) {
            val urls = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
            java.net.URLClassLoader(urls.toTypedArray(), ClassLoader.getSystemClassLoader().parent).use { loader ->
                fun instance(name: String) = Class.forName("party.qwer.iris.ex.$name", true, loader).getField("INSTANCE").get(null)
                instance(first)
                val sender = instance("SenderState")
                val kakao = instance("KakaoState")
                // SenderState.referer → beforeSend → KakaoState.checkProcess
                assertEquals("x-fallback", sender.javaClass.getMethod("referer", String::class.java).invoke(sender, "x-fallback"))
                kakao.javaClass.getMethod("poll").invoke(kakao)
                val info = kakao.javaClass.getMethod("info").invoke(kakao)
                val error = info.javaClass.getMethod("getLast_error").invoke(info) as String?
                assertFalse("$first first: $error", error.orEmpty().contains("referer mtime"))
                val refresh = Class.forName("party.qwer.iris.ex.KakaoStateKt", true, loader).getDeclaredMethod("refreshSender", String::class.java)
                refresh.isAccessible = true
                refresh.invoke(null, "order-test")
                val senderInfo = sender.javaClass.getMethod("info").invoke(sender)
                assertEquals("order-test", senderInfo.javaClass.getMethod("getLast_refresh_reason").invoke(senderInfo))
            }
        }
    }
}
