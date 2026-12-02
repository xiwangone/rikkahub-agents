package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.R
import me.rerere.workspace.WorkspaceShellBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [backendSwitchNeedsConfirmation] 与 [backendDescriptionRes] 的覆盖：
 * 分段按钮切后端时的确认规则与选中项说明映射。
 */
class WorkspaceBackendSelectionTest {

    @Test
    fun `each backend maps to its own description string`() {
        assertEquals(
            R.string.workspace_detail_backend_proot_desc,
            backendDescriptionRes(WorkspaceShellBackend.PROOT),
        )
        assertEquals(
            R.string.workspace_detail_backend_root_chroot_desc,
            backendDescriptionRes(WorkspaceShellBackend.ROOT_CHROOT),
        )
        assertEquals(
            R.string.workspace_detail_backend_disabled_desc,
            backendDescriptionRes(WorkspaceShellBackend.DISABLED),
        )
    }

    @Test
    fun `switching to root chroot from another backend needs confirmation`() {
        assertTrue(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.PROOT,
                WorkspaceShellBackend.ROOT_CHROOT,
            ),
        )
        assertTrue(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.DISABLED,
                WorkspaceShellBackend.ROOT_CHROOT,
            ),
        )
    }

    @Test
    fun `already on root chroot needs no confirmation`() {
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.ROOT_CHROOT,
                WorkspaceShellBackend.ROOT_CHROOT,
            ),
        )
    }

    @Test
    fun `switching to proot or disabled needs no confirmation`() {
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.ROOT_CHROOT,
                WorkspaceShellBackend.PROOT,
            ),
        )
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.ROOT_CHROOT,
                WorkspaceShellBackend.DISABLED,
            ),
        )
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.PROOT,
                WorkspaceShellBackend.DISABLED,
            ),
        )
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.PROOT,
                WorkspaceShellBackend.PROOT,
            ),
        )
    }

    @Test
    fun `su unavailable reasons map to the no root fallback text`() {
        assertEquals(
            R.string.workspace_detail_chroot_fallback_no_root,
            chrootFallbackTextRes("su_not_accessible"),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback_no_root,
            chrootFallbackTextRes("su_unavailable: No such file or directory"),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback_no_root,
            chrootFallbackTextRes("probe_unavailable: su not accessible"),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback_no_root,
            chrootFallbackTextRes(
                "chroot requires root: su not accessible on this device. " +
                    "Grant this app root access in your root manager (e.g. Magisk) and retry.",
            ),
        )
    }

    @Test
    fun `helper scripts missing reasons map to the generic fallback text`() {
        assertEquals(
            R.string.workspace_detail_chroot_fallback,
            chrootFallbackTextRes("helper_scripts_missing"),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback,
            chrootFallbackTextRes("runner_unavailable: chroot helper scripts missing"),
        )
    }

    @Test
    fun `probe failed reasons map to the probe failed fallback text`() {
        assertEquals(
            R.string.workspace_detail_chroot_fallback_probe_failed,
            chrootFallbackTextRes("probe_failed(branch=B, fail=2)"),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback_probe_failed,
            chrootFallbackTextRes("chroot probe failed (2 checks)"),
        )
    }

    @Test
    fun `unknown or blank reasons fall back to the generic fallback text`() {
        assertEquals(
            R.string.workspace_detail_chroot_fallback,
            chrootFallbackTextRes(null),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback,
            chrootFallbackTextRes(""),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback,
            chrootFallbackTextRes("   "),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback,
            chrootFallbackTextRes("chroot probe: no workspace"),
        )
        assertEquals(
            R.string.workspace_detail_chroot_fallback,
            chrootFallbackTextRes("something unexpected"),
        )
    }

    @Test
    fun `fallback strings exist in all seven locales`() {
        val resDir = findResDir()
        val locales = listOf(
            "values",
            "values-zh",
            "values-b+zh+Hant",
            "values-ja",
            "values-ko-rKR",
            "values-ru",
            "values-ar",
        )
        val required = listOf(
            "workspace_detail_chroot_fallback",
            "workspace_detail_chroot_fallback_no_root",
            "workspace_detail_chroot_fallback_probe_failed",
        )
        for (locale in locales) {
            val file = java.io.File(resDir, "$locale/strings.xml")
            assertTrue("$locale/strings.xml is missing", file.isFile)
            val text = file.readText()
            for (name in required) {
                assertTrue("$locale/strings.xml is missing string $name", text.contains("<string name=\"$name\""))
            }
        }
    }

    /**
     * 单测的工作目录不固定（模块目录或仓库根）：从当前目录向上找 app/src/main/res。
     * 资源缺失构建期不报错（会回退默认语言），所以用文件级断言把七语齐全钉住。
     */
    private fun findResDir(): java.io.File {
        var dir: java.io.File? = java.io.File("").absoluteFile
        while (dir != null) {
            val direct = java.io.File(dir, "src/main/res")
            if (java.io.File(direct, "values/strings.xml").isFile) return direct
            val underApp = java.io.File(dir, "app/src/main/res")
            if (java.io.File(underApp, "values/strings.xml").isFile) return underApp
            dir = dir.parentFile
        }
        error("cannot locate app res dir from ${java.io.File("").absolutePath}")
    }
}
