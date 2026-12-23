package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 授权段编解码与恢复前快照的纯逻辑契约：旧形态缺字段回落默认、非法段不静默
 * 当空集、快照保留份数与生成判定不误伤文件类恢复。
 */
class BackupGapsTest {

    @Test
    fun `tool approvals round-trip and sanitize workspace grants`() {
        val backup =
            ToolApprovalsBackup(
                alwaysAllowToolNames = listOf(" shell ", "workspace_local", "shell", ""),
                globalAutoApproveYolo = true,
                cleartextAlwaysHosts = listOf("192.168.1.10", "192.168.1.10"),
                externalAutomationEnabled = true,
                externalAutomationTrustedPackages = listOf("com.example.tasker"),
            )
        val parsed = MigrationPackage.parseToolApprovals(MigrationPackage.encodeToolApprovals(backup))

        assertEquals(listOf("shell"), parsed?.alwaysAllowToolNames)
        assertEquals(true, parsed?.globalAutoApproveYolo)
        assertEquals(listOf("192.168.1.10"), parsed?.cleartextAlwaysHosts)
        assertEquals(true, parsed?.externalAutomationEnabled)
        assertEquals(listOf("com.example.tasker"), parsed?.externalAutomationTrustedPackages)
    }

    @Test
    fun `tool approvals with missing fields fall back to defaults`() {
        val parsed = MigrationPackage.parseToolApprovals("""{"alwaysAllowToolNames":["shell"]}""")

        assertEquals(listOf("shell"), parsed?.alwaysAllowToolNames)
        assertEquals(false, parsed?.globalAutoApproveYolo)
        assertEquals(emptyList<String>(), parsed?.cleartextAlwaysHosts)
        assertEquals(false, parsed?.externalAutomationEnabled)
    }

    @Test
    fun `invalid tool approvals section is not treated as empty grants`() {
        assertNull(MigrationPackage.parseToolApprovals("this is not json"))
    }

    @Test
    fun `tool approvals count as logical and expand from settings and database`() {
        assertTrue(LogicalDomains.anySelected(listOf(LogicalDomains.TOOL_APPROVALS)))
        assertTrue(
            LogicalDomains.TOOL_APPROVALS in
                LogicalDomains.expandImpliedForEncryptedBackup(listOf("SETTINGS")),
        )
        assertTrue(
            LogicalDomains.TOOL_APPROVALS in
                LogicalDomains.expandImpliedForEncryptedBackup(listOf("DATABASE")),
        )
        assertTrue(
            LogicalDomains.shouldRestoreEntry(
                "${MigrationPackage.DIR}/${MigrationPackage.TOOL_APPROVALS_NAME}",
                setOf("SETTINGS"),
            ),
        )
        assertFalse(
            LogicalDomains.shouldRestoreEntry(
                "${MigrationPackage.DIR}/${MigrationPackage.TOOL_APPROVALS_NAME}",
                setOf("AVATARS"),
            ),
        )
    }

    @Test
    fun `providers-only selection restores the vault credentials section it backed up`() {
        // Backup expands PROVIDERS to include VAULT_CREDENTIALS; restore must
        // accept that section under the same selection.
        assertTrue(
            LogicalDomains.VAULT_CREDENTIALS in
                LogicalDomains.expandImpliedForEncryptedBackup(listOf(LogicalDomains.PROVIDERS)),
        )
        assertTrue(
            LogicalDomains.shouldRestoreEntry(
                "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}",
                setOf(LogicalDomains.PROVIDERS),
            ),
        )
        assertFalse(
            LogicalDomains.shouldRestoreEntry(
                "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}",
                setOf("AVATARS"),
            ),
        )
    }

    @Test
    fun `snapshot is needed only when restore overwrites settings database or logical domains`() {
        assertTrue(restoreNeedsSnapshot(listOf("settings.json"), setOf("SETTINGS"), includeSettings = true))
        assertTrue(
            restoreNeedsSnapshot(listOf("rikka_hub.db"), setOf("DATABASE"), includeSettings = false),
        )
        assertTrue(
            restoreNeedsSnapshot(
                listOf("migration/tool_approvals.json"),
                setOf("TOOL_APPROVALS"),
                includeSettings = false,
            ),
        )
        // File-only restore and unselected payloads must not create a snapshot.
        assertFalse(
            restoreNeedsSnapshot(listOf("avatars/a.png"), setOf("AVATARS"), includeSettings = false),
        )
        assertFalse(
            restoreNeedsSnapshot(listOf("settings.json"), setOf("AVATARS"), includeSettings = false),
        )
        assertFalse(
            restoreNeedsSnapshot(listOf("rikka_hub.db"), setOf("SETTINGS"), includeSettings = false),
        )
        assertFalse(
            restoreNeedsSnapshot(
                listOf("migration/MANIFEST.json"),
                setOf("SETTINGS"),
                includeSettings = false,
            ),
        )
    }

    @Test
    fun `snapshot pruning keeps the newest three`() {
        val dir = Files.createTempDirectory("restore_snapshot_prune").toFile()
        try {
            val files = (1..5).map { index ->
                File(dir, "migration_rollback_20261219_00000${index}_000.zip.enc").apply {
                    writeText("snapshot $index")
                    setLastModified(index * 1_000L)
                }
            }
            val pruned = restoreSnapshotsToPrune(files, keep = 3)

            assertEquals(files.take(2).map { it.name }.toSet(), pruned.map { it.name }.toSet())
            assertTrue(restoreSnapshotsToPrune(files.take(3), keep = 3).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `snapshot file name keeps the backup timestamp`() {
        assertEquals(
            "migration_rollback_20261219_120000_000.zip.enc",
            restoreSnapshotFileName("backup_20261219_120000_000.zip.enc"),
        )
        assertEquals(
            "migration_rollback_20261219_120000_000.zip",
            restoreSnapshotFileName("backup_20261219_120000_000.zip"),
        )
    }
}
