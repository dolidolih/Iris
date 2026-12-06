package party.qwer.iris.ex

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
}
