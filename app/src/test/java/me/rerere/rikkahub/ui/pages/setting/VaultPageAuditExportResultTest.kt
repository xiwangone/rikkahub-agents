package me.rerere.rikkahub.ui.pages.setting

import org.junit.Assert.assertEquals
import org.junit.Test

class VaultPageAuditExportResultTest {
    private val successTemplate = "Audit log exported (%1\$d entries)"
    private val failedTemplate = "Audit export failed: %1\$s"

    @Test
    fun `success reports the exported entry count`() {
        assertEquals(
            "Audit log exported (42 entries)",
            formatAuditExportResult(42, null, successTemplate, failedTemplate),
        )
    }

    @Test
    fun `failure reports the error message`() {
        assertEquals(
            "Audit export failed: disk full",
            formatAuditExportResult(
                42,
                IllegalStateException("disk full"),
                successTemplate,
                failedTemplate,
            ),
        )
    }

    @Test
    fun `failure without a message still reports failure`() {
        assertEquals(
            "Audit export failed: ",
            formatAuditExportResult(
                0,
                IllegalStateException(),
                successTemplate,
                failedTemplate,
            ),
        )
    }
}
