package me.rerere.rikkahub.data.vault

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.WorkspaceFileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Biometric-lock surfaces that must not leak plaintext: the editor gate
 * decision, the tool-export filter, and the export-file delete pre-check.
 */
class VaultBiometricLockExportTest {

    private fun quad(name: String, meta: Map<String, String>): VaultExporter.Quad =
        VaultExporter.Quad(
            name = name,
            plaintext = "fake-$name",
            description = "",
            group = "Other",
            metaJson = CredentialMeta.encode(meta),
        )

    @Test
    fun `editor needs biometric for global entry or field lock`() {
        assertFalse(vaultEditorNeedsBiometric(false, ""))
        assertTrue(vaultEditorNeedsBiometric(true, ""))
        assertTrue(
            vaultEditorNeedsBiometric(
                false,
                CredentialMeta.encode(mapOf("biometric_lock" to "true")),
            ),
        )
        assertTrue(
            vaultEditorNeedsBiometric(
                false,
                CredentialMeta.encode(mapOf("field_biometric" to "pass")),
            ),
        )
        assertFalse(
            vaultEditorNeedsBiometric(
                false,
                CredentialMeta.encode(mapOf("field_names" to "pass")),
            ),
        )
    }

    @Test
    fun `export filter skips locked entries whole and reports names`() {
        val result = dropBiometricLockedForExport(
            listOf(
                quad("PLAIN_CRED", mapOf("endpoint" to "https://example.com")),
                quad("ENTRY_LOCKED", mapOf("biometric_lock" to "true")),
                quad(
                    "FIELD_LOCKED",
                    mapOf("field_names" to "pass,note", "field_biometric" to "pass"),
                ),
            ),
        )
        assertEquals(listOf("PLAIN_CRED"), result.exportable.map { it.name })
        assertEquals(listOf("ENTRY_LOCKED", "FIELD_LOCKED"), result.skippedNames)
    }

    @Test
    fun `export filter keeps unlocked entries untouched`() {
        val quads = listOf(quad("PLAIN_CRED", emptyMap()))
        val result = dropBiometricLockedForExport(quads)
        assertEquals(quads, result.exportable)
        assertTrue(result.skippedNames.isEmpty())
    }

    private fun entry(name: String, dir: Boolean, link: Boolean = false) =
        WorkspaceFileEntry(
            path = name,
            name = name,
            isDirectory = dir,
            sizeBytes = 0,
            updatedAt = 0,
            isSymlink = link,
        )

    @Test
    fun `delete path check accepts real directories and files`() = runBlocking {
        val listings = mapOf(
            "" to listOf(entry("tmp", dir = true)),
            "tmp" to listOf(entry("vault-files", dir = true)),
            "tmp/vault-files" to listOf(entry("cred.pem", dir = false)),
        )
        assertTrue(
            isVaultFileExportDeletePathSafe("tmp/vault-files/cred.pem") { listings[it].orEmpty() },
        )
    }

    @Test
    fun `delete path check rejects symlinked directory or file`() = runBlocking {
        val dirLink = mapOf(
            "" to listOf(entry("tmp", dir = true)),
            "tmp" to listOf(entry("vault-files", dir = true, link = true)),
        )
        assertFalse(
            isVaultFileExportDeletePathSafe("tmp/vault-files/cred.pem") { dirLink[it].orEmpty() },
        )
        val fileLink = mapOf(
            "" to listOf(entry("tmp", dir = true)),
            "tmp" to listOf(entry("vault-files", dir = true)),
            "tmp/vault-files" to listOf(entry("cred.pem.env", dir = false, link = true)),
        )
        assertFalse(
            isVaultFileExportDeletePathSafe("tmp/vault-files/cred.pem") { fileLink[it].orEmpty() },
        )
    }

    @Test
    fun `delete path check rejects paths outside the export directory`() = runBlocking {
        assertFalse(isVaultFileExportDeletePathSafe("tmp/other/cred.pem") { emptyList() })
        assertFalse(isVaultFileExportDeletePathSafe("tmp/vault-files/sub/cred.pem") { emptyList() })
    }
}
