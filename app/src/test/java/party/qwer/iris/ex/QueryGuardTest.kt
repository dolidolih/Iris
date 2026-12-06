package party.qwer.iris.ex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryGuardTest {
    @Test
    fun allowsReads() {
        assertTrue(QueryGuard.isReadOnly("SELECT * FROM chat_logs WHERE _id > ?"))
        assertTrue(QueryGuard.isReadOnly("  -- note\n select 1"))
        assertTrue(QueryGuard.isReadOnly("/* x */ SELECT replace(message, 'a', 'b') FROM chat_logs"))
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT 1) SELECT * FROM t"))
        assertTrue(QueryGuard.isReadOnly("SELECT 'DELETE FROM x' AS s"))
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT 'update me' AS s) SELECT * FROM t"))
    }

    @Test
    fun rejectsWrites() {
        assertFalse(QueryGuard.isReadOnly("DELETE FROM chat_logs"))
        assertFalse(QueryGuard.isReadOnly("update chat_logs set v = 1"))
        assertFalse(QueryGuard.isReadOnly("/* SELECT */ DROP TABLE chat_logs"))
        assertFalse(QueryGuard.isReadOnly("WITH t AS (SELECT 1) DELETE FROM chat_logs"))
        assertFalse(QueryGuard.isReadOnly("WITH t AS (SELECT 1) REPLACE INTO x SELECT * FROM t"))
        assertFalse(QueryGuard.isReadOnly("PRAGMA writable_schema = 1"))
        assertFalse(QueryGuard.isReadOnly("ATTACH DATABASE 'x' AS y"))
        assertFalse(QueryGuard.isReadOnly(""))
    }

    @Test
    fun valuesAndExplainFollowTheSameRule() {
        assertTrue(QueryGuard.isReadOnly("VALUES (1), (2)"))
        assertTrue(QueryGuard.isReadOnly("EXPLAIN QUERY PLAN SELECT * FROM chat_logs"))
        assertFalse(QueryGuard.isReadOnly("EXPLAIN DELETE FROM chat_logs"))
        assertFalse(QueryGuard.isReadOnly("WITH t AS (SELECT 1) INSERT INTO x SELECT * FROM t"))
        assertFalse(QueryGuard.isReadOnly("WITH t AS (SELECT 1) UPDATE x SET v = 1"))
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT replace(a, 'x', 'y') AS a FROM s) SELECT a FROM t"))
    }

    @Test
    fun quotedIdentifiersAndLiteralsDoNotCount() {
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT 1 AS [delete]) SELECT * FROM t"))
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT 1 AS `update`) SELECT * FROM t"))
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT 1 AS \"insert\") SELECT * FROM t"))
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT 'it''s; delete' AS s) SELECT * FROM t"))
        // 따옴표 안에 숨긴 SELECT 로 쓰기 문을 통과시킬 수 없다.
        assertFalse(QueryGuard.isReadOnly("'SELECT' ; DELETE FROM chat_logs"))
        assertFalse(QueryGuard.isReadOnly("[SELECT] DELETE FROM chat_logs"))
        assertFalse(QueryGuard.isReadOnly("-- SELECT\nDELETE FROM chat_logs"))
    }

    @Test
    fun stripReplacesLiteralsAndCommentsWithSpaces() {
        assertEquals("a   b", QueryGuard.strip("a 'x''y' b"))
        assertEquals("a  \nb", QueryGuard.strip("a -- c\nb"))
        assertEquals("a   b", QueryGuard.strip("a /* c */ b"))
        assertEquals("a   b", QueryGuard.strip("a [c d] b"))
        // 닫히지 않은 리터럴·주석은 끝까지 걷어낸다.
        assertEquals("a  ", QueryGuard.strip("a 'never closed"))
        assertEquals("a  ", QueryGuard.strip("a /* never closed"))
        assertEquals("a  ", QueryGuard.strip("a [never closed"))
        assertEquals("a  ", QueryGuard.strip("a -- to the end"))
        assertEquals("a - b / c", QueryGuard.strip("a - b / c"))
        // 문장 끝에 걸린 기호 하나는 주석·리터럴의 시작이 아니다.
        assertEquals("a -", QueryGuard.strip("a -"))
        assertEquals("a /", QueryGuard.strip("a /"))
        assertEquals("a / b", QueryGuard.strip("a / b"))
        assertEquals("a  ", QueryGuard.strip("a 'closed at the very end'"))
        assertEquals("a  ", QueryGuard.strip("a 'ends inside an escape''"))
    }

    @Test
    fun nothingToRunIsNotARead() {
        assertFalse(QueryGuard.isReadOnly(""))
        assertFalse(QueryGuard.isReadOnly("   "))
        assertFalse(QueryGuard.isReadOnly("-- only a comment"))
        assertFalse(QueryGuard.isReadOnly("'SELECT 1'"))
    }

    @Test
    fun withAndExplainAreReadsOnlyWithoutAWriteBehindThem() {
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT 1) SELECT * FROM t"))
        assertTrue(QueryGuard.isReadOnly("WITH t AS (SELECT replace(a, 'x', 'y') FROM s) SELECT * FROM t"))
        assertTrue(QueryGuard.isReadOnly("EXPLAIN QUERY PLAN SELECT 1"))
        assertFalse(QueryGuard.isReadOnly("WITH t AS (SELECT 1) INSERT INTO s SELECT * FROM t"))
        assertFalse(QueryGuard.isReadOnly("WITH t AS (SELECT 1) UPDATE s SET a = 1"))
        assertFalse(QueryGuard.isReadOnly("WITH t AS (SELECT 1) DELETE FROM s"))
        assertFalse(QueryGuard.isReadOnly("WITH t AS (SELECT 1) REPLACE INTO s SELECT * FROM t"))
        assertFalse(QueryGuard.isReadOnly("EXPLAIN DELETE FROM s"))
        assertFalse(QueryGuard.isReadOnly("EXPLAIN UPDATE s SET a = 1"))
    }

    @Test
    fun writeSwitchIsOnlyTheWordOn() {
        assertTrue(QueryGuard.parseWriteEnabled("on"))
        assertTrue(QueryGuard.parseWriteEnabled(" ON "))
        assertFalse(QueryGuard.parseWriteEnabled(null))
        assertFalse(QueryGuard.parseWriteEnabled(""))
        assertFalse(QueryGuard.parseWriteEnabled("true"))
        assertFalse(QueryGuard.parseWriteEnabled("1"))
    }

    @Test
    fun checkThrowsForWritesUnlessTheSwitchIsOn() {
        QueryGuard.check("SELECT 1", write = false)
        QueryGuard.check("DELETE FROM chat_logs", write = true)
        assertTrue(QueryGuard.isAllowed("DELETE FROM chat_logs", write = true))
        assertFalse(QueryGuard.isAllowed("DELETE FROM chat_logs", write = false))

        val error = runCatching { QueryGuard.check("DELETE FROM chat_logs", write = false) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("IRIS_QUERY_WRITE"))
    }

    @Test
    fun defaultFollowsTheProcessEnvironment() {
        // 테스트를 돌리는 환경에 IRIS_QUERY_WRITE 가 어떻게 되어 있든, 기본값은 그 값을 따른다.
        val expected = QueryGuard.parseWriteEnabled(System.getenv("IRIS_QUERY_WRITE"))
        assertEquals(expected, QueryGuard.writeAllowed)
        assertEquals(expected, QueryGuard.isAllowed("DELETE FROM chat_logs"))
        assertEquals(!expected, runCatching { QueryGuard.check("DELETE FROM chat_logs") }.isFailure)
    }
}
