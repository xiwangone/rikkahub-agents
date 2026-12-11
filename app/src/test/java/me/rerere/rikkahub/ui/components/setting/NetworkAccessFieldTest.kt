package me.rerere.rikkahub.ui.components.setting

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * CIDR entry splitting for the network access field. This layer only splits,
 * trims and de-duplicates; it does not validate CIDR syntax, so malformed
 * entries pass through unchanged for later validation.
 */
class NetworkAccessFieldTest {

    @Test
    fun parseCidrEntriesSplitsTrimsAndDeduplicates() {
        assertEquals(
            listOf("10.0.0.0/8", "192.168.0.0/16"),
            parseCidrEntries(" 10.0.0.0/8 , 192.168.0.0/16 , 10.0.0.0/8 "),
        )
        // Newlines and fullwidth commas are separators too.
        assertEquals(
            listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"),
            parseCidrEntries("10.0.0.0/8\n172.16.0.0/12\uFF0C192.168.0.0/16"),
        )
    }

    @Test
    fun parseCidrEntriesEmptyInputYieldsEmptyList() {
        assertEquals("empty input", emptyList<String>(), parseCidrEntries(""))
        assertEquals("blank input", emptyList<String>(), parseCidrEntries("   "))
        assertEquals("separators only", emptyList<String>(), parseCidrEntries(",,\n\uFF0C,"))
    }

    @Test
    fun parseCidrEntriesKeepsMalformedEntriesUnchanged() {
        // No syntax validation at this layer: invalid entries are kept as typed.
        assertEquals(
            listOf("not-a-cidr", "999.999.0.0/99"),
            parseCidrEntries("not-a-cidr, 999.999.0.0/99"),
        )
    }
}
