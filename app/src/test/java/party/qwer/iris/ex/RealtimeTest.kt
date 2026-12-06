package party.qwer.iris.ex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealtimeTest {
    @Test
    fun watchesOnlyTheMessageDatabaseFiles() {
        assertTrue(ChangeFilter.isRelevant("KakaoTalk.db"))
        assertTrue(ChangeFilter.isRelevant("KakaoTalk.db-wal"))
        assertTrue(ChangeFilter.isRelevant("KakaoTalk.db-journal"))
        assertFalse(ChangeFilter.isRelevant("KakaoTalk.db-shm"))
        assertFalse(ChangeFilter.isRelevant("KakaoTalk2.db-wal"))
        assertFalse(ChangeFilter.isRelevant(null))
    }

    @Test
    fun burstOfSignalsBecomesOneQueuedRun() {
        val queue = ArrayList<Runnable>()
        var runs = 0
        val coalescer = Coalescer({ queue.add(it) }, Runnable { runs++ })

        assertTrue(coalescer.signal())
        assertFalse(coalescer.signal())
        assertFalse(coalescer.signal())
        assertEquals(1, queue.size)

        queue.removeAt(0).run()
        assertEquals(1, runs)
    }

    @Test
    fun signalDuringARunSchedulesOneMore() {
        val queue = ArrayList<Runnable>()
        var runs = 0
        lateinit var coalescer: Coalescer
        coalescer = Coalescer({ queue.add(it) }, Runnable {
            runs++
            // 실행 중에 온 변경은 놓치면 안 된다 — 한 번 더 예약되어야 한다.
            if (runs == 1) assertTrue(coalescer.signal())
        })

        coalescer.signal()
        queue.removeAt(0).run()
        assertEquals(1, queue.size)
        queue.removeAt(0).run()
        assertEquals(2, runs)
        assertTrue(queue.isEmpty())
    }

    @Test
    fun rejectedSubmitDoesNotStayPending() {
        var accept = false
        val queue = ArrayList<Runnable>()
        val coalescer = Coalescer({ if (!accept) throw IllegalStateException("shut down") else queue.add(it) }, Runnable {})

        assertFalse(coalescer.signal())
        accept = true
        assertTrue(coalescer.signal())
        assertEquals(1, queue.size)
    }
}
