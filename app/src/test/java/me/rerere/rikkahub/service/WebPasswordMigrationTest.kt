package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.vault.VaultProviderKeyRefs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPasswordMigrationTest {
    @Test
    fun `enabled without password needs migration guidance`() {
        assertTrue(
            webPasswordMigrationNeeded(
                settingsLoaded = true,
                webServerEnabled = true,
                accessPasswordBlank = true,
            ),
        )
    }

    @Test
    fun `enabled with password needs no guidance`() {
        assertFalse(
            webPasswordMigrationNeeded(
                settingsLoaded = true,
                webServerEnabled = true,
                accessPasswordBlank = false,
            ),
        )
    }

    @Test
    fun `disabled service needs no guidance`() {
        assertFalse(
            webPasswordMigrationNeeded(
                settingsLoaded = true,
                webServerEnabled = false,
                accessPasswordBlank = true,
            ),
        )
    }

    @Test
    fun `unloaded settings never trigger guidance`() {
        assertFalse(
            webPasswordMigrationNeeded(
                settingsLoaded = false,
                webServerEnabled = true,
                accessPasswordBlank = true,
            ),
        )
    }

    @Test
    fun `unresolved reference before vault load is not blank`() {
        val unresolved = VaultProviderKeyRefs.Resolution.Unresolved("WEB_PW")
        assertFalse(webPasswordAccessBlank(unresolved, vaultInstalled = false))
        assertTrue(webPasswordAccessBlank(unresolved, vaultInstalled = true))
    }

    @Test
    fun `resolved and literal passwords keep blank semantics`() {
        assertFalse(
            webPasswordAccessBlank(
                VaultProviderKeyRefs.Resolution.Resolved("secret", "WEB_PW"),
                vaultInstalled = true,
            ),
        )
        assertTrue(
            webPasswordAccessBlank(
                VaultProviderKeyRefs.Resolution.Literal("  "),
                vaultInstalled = false,
            ),
        )
        assertTrue(
            webPasswordAccessBlank(
                VaultProviderKeyRefs.Resolution.Empty,
                vaultInstalled = false,
            ),
        )
    }

}
