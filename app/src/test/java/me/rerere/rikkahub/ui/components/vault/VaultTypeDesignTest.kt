package me.rerere.rikkahub.ui.components.vault

import me.rerere.rikkahub.data.vault.CredentialType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultTypeDesignTest {

    @Test
    fun `every known type has a distinct icon`() {
        val icons = CredentialType.KNOWN.map { vaultTypeDesign(it).icon }
        assertEquals(CredentialType.KNOWN.size, icons.distinct().size)
    }

    @Test
    fun `known types never fall into the other design`() {
        val other = vaultTypeDesign("")
        CredentialType.KNOWN.forEach { type ->
            assertNotEquals(type, other.icon, vaultTypeDesign(type).icon)
        }
    }

    @Test
    fun `unclassified and unknown types get the designed other style`() {
        val other = vaultTypeDesign("")
        assertEquals(VaultTypeTone.RED, other.tone)
        assertEquals(VaultBadgeShape.CUT, other.shape)
        assertEquals(other, vaultTypeDesign("some-unknown-type"))
    }

    @Test
    fun `aliases resolve to their type design instead of other`() {
        assertEquals(vaultTypeDesign(CredentialType.SSH_KEY), vaultTypeDesign("ssh"))
        assertEquals(vaultTypeDesign(CredentialType.MULTI), vaultTypeDesign("multi-value"))
        assertEquals(vaultTypeDesign(CredentialType.API_KEY), vaultTypeDesign("api_key"))
        assertEquals(vaultTypeDesign(CredentialType.CUSTOM), vaultTypeDesign("custom"))
    }

    @Test
    fun `same tone types still differ by icon or shape`() {
        CredentialType.KNOWN.groupBy { vaultTypeDesign(it).tone }.values.forEach { types ->
            val designs = types.map { vaultTypeDesign(it) }
            assertEquals(types.size, designs.map { it.icon to it.shape }.distinct().size)
        }
    }

    @Test
    fun `group tones are designed and stable`() {
        assertEquals(VaultTypeTone.RED, vaultGroupTone("Other"))
        assertEquals(vaultGroupTone("CustomGroup"), vaultGroupTone("CustomGroup"))
        assertTrue(VaultTypeTone.entries.contains(vaultGroupTone("CustomGroup")))
    }
}
