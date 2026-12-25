package me.rerere.rikkahub.data.sync

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UniqueRestoreCacheFileTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `same display name gets a unique cache file each time`() {
        val cacheDir = tmp.newFolder("cache")
        val first = uniqueRestoreCacheFile(cacheDir, "backup_20260101.zip.enc")
        val second = uniqueRestoreCacheFile(cacheDir, "backup_20260101.zip.enc")
        assertTrue(first != null && second != null)
        assertNotEquals(first, second)
        // 后缀保留（解密按 .enc 识别），且都落在 cacheDir 内。
        assertTrue(first!!.name.endsWith("backup_20260101.zip.enc"))
        assertEquals(cacheDir.canonicalFile, first.parentFile)
        assertEquals(cacheDir.canonicalFile, second!!.parentFile)
    }

    @Test
    fun `traversal and blank display names are confined or rejected`() {
        val cacheDir = tmp.newFolder("cache2")
        val confined = uniqueRestoreCacheFile(cacheDir, "../../evil.zip")
        assertEquals(cacheDir.canonicalFile, confined!!.parentFile)
        assertTrue(confined.name.endsWith("evil.zip"))
        assertNull(uniqueRestoreCacheFile(cacheDir, ""))
        assertNull(uniqueRestoreCacheFile(cacheDir, "."))
        assertNull(uniqueRestoreCacheFile(cacheDir, ".."))
        assertTrue(File(cacheDir, "evil.zip").exists().not())
    }
}
