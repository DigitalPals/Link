package nl.digitalpals.link.sip

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The databases older builds' Linphone left in the app's files folder are deleted at start. */
class OldLinphoneFilesTest {
    private val dir: File = Files.createTempDirectory("link-files").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun removesLinphonesDatabasesAndNothingElse() {
        val old = listOf("linphone.db", "linphone.db-journal", "zrtp-secrets.db", "zrtp-secrets.db-wal", "call-history.db", "friends.db")
        old.forEach { File(dir, it).writeText("x") }
        // Link's own files and Linphone's unpacked resources stay.
        val keep = listOf("credentials.bin", "recents.json", "share/linphone/rootca.pem")
        keep.forEach { File(dir, it).apply { parentFile?.mkdirs() }.writeText("x") }

        assertEquals(old.size, OldLinphoneFiles.remove(dir))
        old.forEach { assertFalse(it, File(dir, it).exists()) }
        keep.forEach { assertTrue(it, File(dir, it).exists()) }
    }

    @Test
    fun nothingThereIsFine() {
        assertEquals(0, OldLinphoneFiles.remove(dir))
        assertEquals(0, OldLinphoneFiles.remove(File(dir, "missing")))
    }
}
