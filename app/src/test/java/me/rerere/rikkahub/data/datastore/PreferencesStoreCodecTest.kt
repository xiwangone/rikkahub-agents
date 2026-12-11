package me.rerere.rikkahub.data.datastore

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PreferencesStoreCodecTest {

    @Test
    fun `parseUuidPrefOrNull returns null for empty or blank input`() {
        assertNull(parseUuidPrefOrNull(null))
        assertNull(parseUuidPrefOrNull(""))
        assertNull(parseUuidPrefOrNull("   "))
    }

    @Test
    fun `parseUuidPrefOrNull rejects malformed stored values`() {
        assertThrows(IllegalArgumentException::class.java) { parseUuidPrefOrNull("not-a-uuid") }
        assertThrows(IllegalArgumentException::class.java) { parseUuidPrefOrNull("123") }
        assertThrows(IllegalArgumentException::class.java) {
            parseUuidPrefOrNull("  c0f69c03-7d45-4fd6-b915-4fba2b5988ee  ")
        }
    }

    @Test
    fun `parseUuidPrefOrNull parses a stored uuid`() {
        val text = "c0f69c03-7d45-4fd6-b915-4fba2b5988ee"
        assertEquals(Uuid.parse(text), parseUuidPrefOrNull(text))
    }
}
