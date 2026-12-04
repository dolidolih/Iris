package party.qwer.iris

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class PathUtilsAccountDirTest {
    @get:Rule
    val temp = TemporaryFolder()

    @After
    fun tearDown() {
        PathUtils.invalidate()
        UserDbSaltStore.invalidateCache()
    }

    @Test
    fun legacyFlatLayoutReturnsNullAccountDir() {
        val root = temp.newFolder("kakao-flat")
        File(root, "databases").mkdirs()
        File(root, "databases/KakaoTalk.db").writeText("db")
        File(root, "aot").writeText("legacy-aot")
        val appPath = root.absolutePath + "/"

        assertNull(PathUtils.resolveAccountDirFor(appPath, envAccountDir = null))
        assertEquals(File(root, "databases"), PathUtils.getDbDir(appPath))
        assertEquals(File(root, "databases/KakaoTalk.db"), PathUtils.getDbFile("KakaoTalk.db", appPath))
        assertEquals(File(root, "aot"), PathUtils.getAotFile(appPath))
    }

    @Test
    fun fresh2610LayoutResolvesAccountSubdirectory() {
        val root = temp.newFolder("kakao-2610")
        val hash = "f9223d8c2a2ce10c"
        File(root, "databases/$hash").mkdirs()
        File(root, "databases/$hash/KakaoTalk.db").writeText("db")
        File(root, "databases/$hash/crypto_user_database").writeText("enc")
        File(root, hash).mkdirs()
        File(root, "$hash/aot").writeText("scoped-aot")
        val appPath = root.absolutePath + "/"

        assertEquals(hash, PathUtils.resolveAccountDirFor(appPath, envAccountDir = null))
        assertEquals(File(root, "databases/$hash"), PathUtils.getDbDir(appPath))
        assertEquals(File(root, "databases/$hash/").path + "/", PathUtils.getDbDirPath(appPath))
        assertEquals(File(root, "databases/$hash/crypto_user_database"), PathUtils.getDbFile("crypto_user_database", appPath))
        assertEquals(File(root, "$hash/aot"), PathUtils.getAotFile(appPath))
    }

    @Test
    fun picksMostRecentlyModifiedCandidateWhenMultipleExist() {
        val root = temp.newFolder("kakao-multi")
        File(root, "databases").mkdirs()
        val legacyDb = File(root, "databases/KakaoTalk.db").apply {
            writeText("old")
            setLastModified(1_000_000L)
        }
        val oldHash = "1111111111111111"
        File(root, "databases/$oldHash").mkdirs()
        File(root, "databases/$oldHash/KakaoTalk.db").apply {
            writeText("older")
            setLastModified(2_000_000L)
        }
        val newHash = "f9223d8c2a2ce10c"
        File(root, "databases/$newHash").mkdirs()
        File(root, "databases/$newHash/KakaoTalk.db").apply {
            writeText("new")
            setLastModified(2_000_000L)
        }
        File(root, "databases/$newHash/KakaoTalk.db-wal").apply {
            writeText("wal")
            setLastModified(3_000_000L)
        }
        val appPath = root.absolutePath + "/"

        assertEquals(newHash, PathUtils.resolveAccountDirFor(appPath, envAccountDir = null))

        // If legacy DB is newer than subdirs, legacy wins.
        legacyDb.setLastModified(4_000_000L)
        assertNull(PathUtils.resolveAccountDirFor(appPath, envAccountDir = null))
    }

    @Test
    fun explicitEnvOverrideWorksAndRejectsUnsafeValues() {
        val root = temp.newFolder("kakao-env")
        val hashA = "aaaaaaaaaaaaaaaa"
        val hashB = "bbbbbbbbbbbbbbbb"
        File(root, "databases/$hashA").mkdirs()
        File(root, "databases/$hashA/KakaoTalk.db").apply {
            writeText("a")
            setLastModified(1_000_000L)
        }
        File(root, "databases/$hashB").mkdirs()
        File(root, "databases/$hashB/KakaoTalk.db").apply {
            writeText("b")
            setLastModified(2_000_000L)
        }
        val appPath = root.absolutePath + "/"

        assertEquals(hashA, PathUtils.resolveAccountDirFor(appPath, envAccountDir = hashA))
        assertNull(PathUtils.sanitizedAccountDir("../etc"))
        assertNull(PathUtils.sanitizedAccountDir("abc'def"))
        // Invalid env falls back to auto-detection (hashB is newer).
        assertEquals(hashB, PathUtils.resolveAccountDirFor(appPath, envAccountDir = "../etc"))
    }

    @Test
    fun userDbSaltStoreReadsFromScopedFeaturesDataStore() {
        val root = temp.newFolder("kakao-salt-2610")
        val hash = "f9223d8c2a2ce10c"
        val dsDir = File(root, "files/datastore/$hash").apply { mkdirs() }
        val expectedSeed = 123456789012345L
        File(dsDir, "Features.preferences_pb").writeBytes(longPreferenceMap("userDbPassPhraseSalt", expectedSeed))

        val loaded = UserDbSaltStore.loadSeedFrom(root.absolutePath + "/", hash)
        assertEquals(expectedSeed, loaded)
    }

    @Test
    fun userDbSaltStoreFallsBackToLegacyFeatureDataStore() {
        val root = temp.newFolder("kakao-salt-legacy")
        val dsDir = File(root, "files/datastore").apply { mkdirs() }
        val expectedSeed = 98765432109876L
        File(dsDir, "Feature_DataStore.pref.preferences_pb").writeBytes(
            longPreferenceMap("userDbPassPhraseSalt", expectedSeed)
        )

        val loaded = UserDbSaltStore.loadSeedFrom(root.absolutePath + "/", null)
        assertEquals(expectedSeed, loaded)
    }

    private fun longPreferenceMap(key: String, value: Long): ByteArray {
        val valueMsg = ByteArrayOutputStream().apply {
            writeVarint((4L shl 3) or 0L) // field 4 (long), wiretype 0
            writeVarint(value)
        }.toByteArray()
        val entryMsg = ByteArrayOutputStream().apply {
            val kb = key.toByteArray(Charsets.UTF_8)
            writeVarint((1L shl 3) or 2L)
            writeVarint(kb.size.toLong())
            write(kb)
            writeVarint((2L shl 3) or 2L)
            writeVarint(valueMsg.size.toLong())
            write(valueMsg)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            writeVarint((1L shl 3) or 2L)
            writeVarint(entryMsg.size.toLong())
            write(entryMsg)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeVarint(v: Long) {
        var x = v
        while (true) {
            if ((x and 0x7fL.inv()) == 0L) {
                write(x.toInt())
                return
            }
            write(((x and 0x7fL) or 0x80L).toInt())
            x = x ushr 7
        }
    }
}
