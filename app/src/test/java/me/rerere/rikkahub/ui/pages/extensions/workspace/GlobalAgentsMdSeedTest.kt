package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.app.Application
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 全局 AGENTS.md 模板的“复活”回归：启动时已有内容直接 return、不写标记，
 * 用户之后清空文件，下次启动又会生成模板。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class GlobalAgentsMdSeedTest {

    @Test
    fun `existing content writes the marker instead of reseeding`() {
        val context = RuntimeEnvironment.getApplication()
        val target = File(context.filesDir, "AGENTS.md")
        val marker = File(context.filesDir, ".agents-template-seeded")
        target.delete()
        marker.delete()
        try {
            target.writeText("# my own instructions\n")
            seedGlobalAgentsTemplateIfNeeded(context)
            assertTrue("marker must be written when content already exists", marker.isFile)
            assertEquals("# my own instructions\n", target.readText())

            // 用户之后清空文件：有标记在，下次启动不再生成模板。
            target.delete()
            seedGlobalAgentsTemplateIfNeeded(context)
            assertFalse("template must not come back after the user clears the file", target.exists())
        } finally {
            target.delete()
            marker.delete()
        }
    }

    @Test
    fun `marker alone skips seeding`() {
        val context = RuntimeEnvironment.getApplication()
        val target = File(context.filesDir, "AGENTS.md")
        val marker = File(context.filesDir, ".agents-template-seeded")
        target.delete()
        marker.delete()
        try {
            marker.writeText("seeded")
            seedGlobalAgentsTemplateIfNeeded(context)
            assertFalse(target.exists())
        } finally {
            target.delete()
            marker.delete()
        }
    }
}
