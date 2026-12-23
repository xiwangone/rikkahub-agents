package me.rerere.rikkahub

import me.rerere.rikkahub.utils.InternalShareHandoff
import me.rerere.rikkahub.utils.capSharedText
import me.rerere.rikkahub.utils.isAcceptableSharedStream
import me.rerere.rikkahub.utils.normalizeSharedStreams
import me.rerere.rikkahub.utils.normalizeSharedUris
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedUrisTest {
    @Test
    fun `dedupes blanks and caps shared images`() {
        val input = listOf("", "content://a", "content://a") + (1..12).map { "content://$it" }
        val result = normalizeSharedUris(input)
        assertEquals(9, result.size)
        assertEquals("content://a", result.first())
    }
    @Test
    fun `dropped count reports cap overflow only`() {
        val over = normalizeSharedStreams((1..12).map { "content://$it" })
        assertEquals(9, over.uris.size)
        assertEquals(3, over.droppedCount)
        val under = normalizeSharedStreams(listOf("content://a", "content://a", ""))
        assertEquals(1, under.uris.size)
        assertEquals(0, under.droppedCount)
    }

    private val ownPackage = "excp.rikkahub.agents"
    private val privatePrefixes = listOf("/data/user/0/$ownPackage", "/data/data/$ownPackage")

    private fun acceptable(uri: String) =
        isAcceptableSharedStream(uri, ownPackage, privatePrefixes)

    @Test
    fun `external content uris are accepted`() {
        assertTrue(acceptable("content://media/external/images/media/123"))
        assertTrue(acceptable("content://com.android.providers.downloads.documents/document/1"))
        assertTrue(acceptable("android.resource://com.example.app/drawable/icon"))
    }

    @Test
    fun `own provider uris are rejected`() {
        assertFalse(acceptable("content://$ownPackage.fileprovider/upload/secret.txt"))
        assertFalse(acceptable("content://$ownPackage.documents/document/root%3Afile"))
        assertFalse(acceptable("content://$ownPackage/anything"))
        assertFalse(acceptable("android.resource://$ownPackage/drawable/icon"))
    }

    @Test
    fun `file uris into the private dir are rejected, external ones kept`() {
        assertFalse(acceptable("file:///data/user/0/$ownPackage/files/datastore/settings"))
        assertFalse(acceptable("file:///data/data/$ownPackage/shared_prefs/x.xml"))
        // Percent-encoded and dot-segment spellings of the same private path.
        assertFalse(acceptable("file:///data/user/0/%65xcp.rikkahub.agents/files/x"))
        assertFalse(acceptable("file:///sdcard/../data/user/0/$ownPackage/files/x"))
        assertTrue(acceptable("file:///storage/emulated/0/Download/report.pdf"))
        assertTrue(acceptable("file:///data/user/0/com.other.app/files/x"))
    }

    @Test
    fun `unsupported schemes are rejected`() {
        assertFalse(acceptable("https://example.com/file.pdf"))
        assertFalse(acceptable("rikkahub://open"))
        assertFalse(acceptable("not a uri"))
        assertFalse(acceptable("content:///no-authority"))
    }

    @Test
    fun `internal handoff token is single use and bound to the uri`() {
        val uri = "content://$ownPackage.fileprovider/cache/photos/a.jpg"
        val token = InternalShareHandoff.register(uri)
        assertFalse(InternalShareHandoff.consume("wrong-token", uri))
        assertFalse(InternalShareHandoff.consume(token, "content://$ownPackage.fileprovider/cache/photos/b.jpg"))
        assertTrue(InternalShareHandoff.consume(token, uri))
        assertFalse(InternalShareHandoff.consume(token, uri))
    }

    @Test
    fun `shared text is capped with a truncation marker`() {
        assertEquals("short", capSharedText("short", 10))
        val capped = capSharedText("a".repeat(50), 10)
        assertTrue(capped.startsWith("a".repeat(10)))
        assertTrue(capped.contains("[truncated]"))
    }
}
