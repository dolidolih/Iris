package party.qwer.iris.ex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File

class IrisAuthTest {
    private val envToken = "env-token-0123456789"
    private val fileToken = "file-token-0123456789"

    @Test
    fun parsesBearerHeader() {
        assertEquals("abc", IrisAuth.fromAuthorizationHeader("Bearer abc"))
        assertEquals("abc", IrisAuth.fromAuthorizationHeader("bearer   abc "))
        assertNull(IrisAuth.fromAuthorizationHeader("Basic abc"))
        assertNull(IrisAuth.fromAuthorizationHeader("Bearer "))
        assertNull(IrisAuth.fromAuthorizationHeader("Bearer"))
        assertNull(IrisAuth.fromAuthorizationHeader(null))
    }

    @Test
    fun environmentTokenWinsOverTheFile() {
        val file = File(tempDir("auth"), "token").apply { writeText(fileToken) }
        val auth = TokenAuth(envOf("IRIS_TOKEN" to " $envToken "), { file })

        assertTrue(auth.enabled)
        assertTrue(auth.isAuthorized(envToken))
        assertFalse(auth.isAuthorized(fileToken))
        assertEquals("env", auth.source)
        assertEquals(fileToken, file.readText())
    }

    @Test
    fun tooShortEnvironmentTokenIsRefused() {
        val file = File(tempDir("auth"), "token").apply { writeText(fileToken) }
        val auth = TokenAuth(envOf("IRIS_TOKEN" to "short"), { file })

        assertFalse(auth.isAuthorized("short"))
        assertTrue(auth.isAuthorized(fileToken))
        assertEquals("file", auth.source)
    }

    @Test
    fun readsAnExistingTokenFile() {
        val file = File(tempDir("auth"), "token").apply { writeText("$fileToken\n") }
        val auth = TokenAuth(envOf(), { file })

        assertTrue(auth.isAuthorized(fileToken))
        assertEquals("file", auth.source)
    }

    @Test
    fun tokenFileEnvOverridesTheDefaultLocation() {
        val dir = tempDir("auth")
        val custom = File(dir, "custom").apply { writeText(fileToken) }
        val auth = TokenAuth(envOf("IRIS_TOKEN_FILE" to custom.path), { error("default location must not be used") })

        assertTrue(auth.isAuthorized(fileToken))
        assertEquals("file", auth.source)
    }

    @Test
    fun generatesAnOwnerOnlyTokenWhenNoneExists() {
        val dir = tempDir("auth")
        val file = File(dir, "token")
        val auth = TokenAuth(envOf(), { file })

        // 토큰을 모르면 들어올 수 없다 — 파일이 방금 만들어졌어도.
        assertFalse(auth.isAuthorized("anything-at-all-0123456789"))
        assertEquals("generated", auth.source)

        val generated = file.readText().trim()
        assertTrue(Regex("[0-9a-f]{64}").matches(generated))
        assertTrue(auth.isAuthorized(generated))
        assertEquals(OWNER_READ_WRITE, permissionsOf(file))
        assertEquals(listOf("token"), dir.list()!!.toList()) // 임시 파일이 남지 않는다

        // 다시 뜨면 같은 토큰을 파일에서 읽는다.
        val restarted = TokenAuth(envOf(), { file })
        assertTrue(restarted.isAuthorized(generated))
        assertEquals("file", restarted.source)
    }

    @Test
    fun generatedTokensDiffer() {
        val a = File(tempDir("auth"), "token")
        val b = File(tempDir("auth"), "token")
        TokenAuth(envOf(), { a }).describe()
        TokenAuth(envOf(), { b }).describe()
        assertFalse(a.readText() == b.readText())
    }

    @Test
    fun tooShortTokenFileIsReplaced() {
        val file = File(tempDir("auth"), "token").apply { writeText("short\n") }
        val auth = TokenAuth(envOf(), { file })

        assertFalse(auth.isAuthorized("short"))
        assertEquals("generated", auth.source)
        assertTrue(auth.isAuthorized(file.readText().trim()))
    }

    @Test
    fun unreadableTokenFileIsReplacedNotTrusted() {
        val file = File(tempDir("auth"), "token").apply { writeText(fileToken) }
        file.setReadable(false, false)
        assumeFalse("root reads any file", file.canRead())
        val auth = TokenAuth(envOf(), { file })

        assertFalse(auth.isAuthorized(fileToken))
        assertEquals("generated", auth.source)
    }

    @Test
    fun rejectsEverythingWhenThereIsNoPlaceForTheToken() {
        val auth = TokenAuth(envOf(), { null })

        assertFalse(auth.isAuthorized(null))
        assertFalse(auth.isAuthorized(""))
        assertFalse(auth.isAuthorized("anything-at-all-0123456789"))
        assertEquals("none", auth.source)
        assertEquals("IrisAuth{enabled source=none ready=false}", auth.describe())
    }

    @Test
    fun rejectsEverythingWhenTheTokenFileCannotBeWritten() {
        val missingDir = File(tempDir("auth"), "does-not-exist")
        val auth = TokenAuth(envOf("IRIS_TOKEN_FILE" to File(missingDir, "token").path), { null })

        assertFalse(auth.isAuthorized("anything-at-all-0123456789"))
        assertEquals("none", auth.source)
        assertFalse(missingDir.exists())
    }

    @Test
    fun comparesTheWholeToken() {
        val auth = TokenAuth(envOf("IRIS_TOKEN" to envToken), { null })

        assertTrue(auth.isAuthorized(envToken))
        assertFalse(auth.isAuthorized(null))
        assertFalse(auth.isAuthorized(""))
        assertFalse(auth.isAuthorized(envToken.dropLast(1)))
        assertFalse(auth.isAuthorized(envToken + "0"))
        assertFalse(auth.isAuthorized(envToken.dropLast(1) + "8")) // 같은 길이, 마지막 글자만 다름
        assertFalse(auth.isAuthorized(envToken.uppercase()))
        assertFalse(auth.isAuthorized(" $envToken"))
    }

    @Test
    fun nonAsciiTokensCompareAsUtf8() {
        val token = "토큰-열여섯-글자-이상-0123456789"
        val auth = TokenAuth(envOf("IRIS_TOKEN" to token), { null })

        assertTrue(auth.isAuthorized(token))
        assertFalse(auth.isAuthorized(token.replace('큰', '끈')))
    }

    @Test
    fun describeNeverContainsTheToken() {
        val auth = TokenAuth(envOf("IRIS_TOKEN" to envToken), { null })

        assertEquals("IrisAuth{enabled source=env ready=true}", auth.describe())
        assertFalse(auth.describe().contains(envToken))
    }

    @Test
    fun offOpensEverythingAndTouchesNoFile() {
        val file = File(tempDir("auth"), "token")
        for (value in listOf("off", " OFF ")) {
            val auth = TokenAuth(envOf("IRIS_AUTH" to value, "IRIS_TOKEN" to envToken), { file })

            assertFalse(auth.enabled)
            assertTrue(auth.isAuthorized(null))
            assertTrue(auth.isAuthorized("whatever"))
            assertEquals("none", auth.source)
            assertTrue(auth.describe().contains("DISABLED"))
        }
        assertFalse(file.exists())
    }

    @Test
    fun onlyTheWordOffDisables() {
        for (value in listOf("", "0", "false", "no", "on")) {
            assertTrue(value, TokenAuth(envOf("IRIS_AUTH" to value), { null }).enabled)
        }
    }
}
