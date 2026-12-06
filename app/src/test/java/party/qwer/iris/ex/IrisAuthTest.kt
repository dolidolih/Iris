package party.qwer.iris.ex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IrisAuthTest {
    @Test
    fun parsesBearerHeader() {
        assertEquals("abc", IrisAuth.fromAuthorizationHeader("Bearer abc"))
        assertEquals("abc", IrisAuth.fromAuthorizationHeader("bearer   abc "))
        assertNull(IrisAuth.fromAuthorizationHeader("Basic abc"))
        assertNull(IrisAuth.fromAuthorizationHeader("Bearer "))
        assertNull(IrisAuth.fromAuthorizationHeader(null))
    }
}
