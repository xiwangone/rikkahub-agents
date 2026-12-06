package me.rerere.rikkahub.ui.pages.setting

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 凭证库备份恢复/导出结果文案（[formatVaultRestoreResult]、[formatVaultBackupResult]、
 * [formatVaultExportResult]）：失败数必须如实报出来，不能用解析出的总数冒充成功数。
 * 渲染行为由 UI 层负责；这里只验证计数与文案选择的映射。
 */
class VaultRestoreResultTest {

    private val restoreSuccess = "Restored %1\$d credentials"
    private val restorePartial = "Restored %1\$d credentials, %2\$d failed"

    @Test
    fun `restore all succeeded uses success template with total`() {
        assertEquals(
            "Restored 3 credentials",
            formatVaultRestoreResult(VaultRestoreOutcome(3, emptyList()), restoreSuccess, restorePartial),
        )
    }

    @Test
    fun `restore empty uses success template with zero`() {
        assertEquals(
            "Restored 0 credentials",
            formatVaultRestoreResult(VaultRestoreOutcome(0, emptyList()), restoreSuccess, restorePartial),
        )
    }

    @Test
    fun `restore partial reports succeeded and failed counts plus failed names`() {
        assertEquals(
            "Restored 2 credentials, 1 failed\napi-key",
            formatVaultRestoreResult(
                VaultRestoreOutcome(2, listOf("api-key")),
                restoreSuccess,
                restorePartial,
            ),
        )
    }

    @Test
    fun `restore partial joins several failed names`() {
        assertEquals(
            "Restored 1 credentials, 2 failed\naaa, bbb",
            formatVaultRestoreResult(
                VaultRestoreOutcome(1, listOf("aaa", "bbb")),
                restoreSuccess,
                restorePartial,
            ),
        )
    }

    @Test
    fun `restore partial caps failed names at five with ellipsis`() {
        assertEquals(
            "Restored 0 credentials, 7 failed\nn1, n2, n3, n4, n5…",
            formatVaultRestoreResult(
                VaultRestoreOutcome(0, listOf("n1", "n2", "n3", "n4", "n5", "n6", "n7")),
                restoreSuccess,
                restorePartial,
            ),
        )
    }

    @Test
    fun `restore outcome total and hasFailures`() {
        val ok = VaultRestoreOutcome(2, emptyList())
        assertEquals(2, ok.total)
        assertEquals(false, ok.hasFailures)
        val partial = VaultRestoreOutcome(2, listOf("x"))
        assertEquals(3, partial.total)
        assertEquals(true, partial.hasFailures)
    }

    @Test
    fun `backup export with nothing skipped uses success template`() {
        assertEquals(
            "Backed up 4 credentials",
            formatVaultBackupResult(4, 0, "Backed up %1\$d credentials", "Backed up %1\$d credentials, skipped %2\$d"),
        )
    }

    @Test
    fun `backup export with skipped entries uses partial template`() {
        assertEquals(
            "Backed up 4 credentials, skipped 2",
            formatVaultBackupResult(4, 2, "Backed up %1\$d credentials", "Backed up %1\$d credentials, skipped %2\$d"),
        )
    }

    @Test
    fun `general export with nothing skipped uses success template`() {
        assertEquals(
            "Exported 3 credentials to csv format",
            formatVaultExportResult(3, "csv", 0, "Exported %1\$d credentials to %2\$s format", "Exported %1\$d credentials to %2\$s format, skipped %3\$d"),
        )
    }

    @Test
    fun `general export with skipped entries uses partial template`() {
        assertEquals(
            "Exported 3 credentials to csv format, skipped 1",
            formatVaultExportResult(3, "csv", 1, "Exported %1\$d credentials to %2\$s format", "Exported %1\$d credentials to %2\$s format, skipped %3\$d"),
        )
    }
}
