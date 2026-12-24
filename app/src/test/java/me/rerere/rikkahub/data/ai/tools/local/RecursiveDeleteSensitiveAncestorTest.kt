package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import me.rerere.rikkahub.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume
import org.junit.Before
import org.junit.Test

class RecursiveDeleteSensitiveAncestorTest {

    @Before
    fun requirePosixPathSemantics() {
        Assume.assumeTrue(
            "POSIX path semantics required for canonical-path prefix checks",
            File.separatorChar == '/',
        )
    }

    @Test
    fun `recursive delete blocks app sandbox ancestor containing sensitive directories`() {
        val appRoot = "/data/data/${BuildConfig.APPLICATION_ID}"

        // The ordinary path guard intentionally leaves this parent available to
        // listing, reading, and non-recursive operations; only recursive deletion
        // needs to account for protected descendants.
        assertNull(PathSafetyGuard.check(appRoot))

        val violation = PathSafetyGuard.checkRecursiveDelete(appRoot)
        assertNotNull(violation)
        assertEquals("path_blocked", violation!!.code)
    }

    @Test
    fun `recursive delete blocks files ancestor but allows unrelated app directory`() {
        val appFiles = "/data/data/${BuildConfig.APPLICATION_ID}/files"
        assertNull(PathSafetyGuard.check(appFiles))
        assertNotNull(PathSafetyGuard.checkRecursiveDelete(appFiles))

        val ordinaryDirectory = "/data/data/${BuildConfig.APPLICATION_ID}/cache"
        assertNull(PathSafetyGuard.check(ordinaryDirectory))
        assertNull(PathSafetyGuard.checkRecursiveDelete(ordinaryDirectory))
    }
}
