package me.rerere.workspace

import me.rerere.workspace.ssh.parseStatusOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 状态输出解析：空 id 段不产出幽灵条目；重复 id 后段覆盖前段（钉住既有语义）。 */
class RemoteBackgroundTaskFollowupTest {

    @Test
    fun `blank id segment produces no entry`() {
        val parsed = parseStatusOutput(
            """
            __RIKKAHUB_BG_TASK_BEGIN__${" "}
            BG_STATUS=EXITED
            BG_EXITCODE=0
            __RIKKAHUB_BG_TASK_END__
            """.trimIndent()
        )
        assertEquals(emptyMap<String, Any>(), parsed)
    }

    @Test
    fun `blank id segment does not swallow the next task`() {
        val parsed = parseStatusOutput(
            """
            __RIKKAHUB_BG_TASK_BEGIN__${"  "}
            BG_STATUS=EXITED
            __RIKKAHUB_BG_TASK_END__
            __RIKKAHUB_BG_TASK_BEGIN__ rbg_abcd1234
            BG_STATUS=RUNNING
            __RIKKAHUB_BG_TASK_END__
            """.trimIndent()
        )
        assertEquals(setOf("rbg_abcd1234"), parsed.keys)
        assertEquals(true, parsed.getValue("rbg_abcd1234").running)
    }

    @Test
    fun `duplicate id segment overwrites the earlier one`() {
        val parsed = parseStatusOutput(
            """
            __RIKKAHUB_BG_TASK_BEGIN__ rbg_abcd1234
            BG_STATUS=EXITED
            BG_EXITCODE=0
            __RIKKAHUB_BG_TASK_END__
            __RIKKAHUB_BG_TASK_BEGIN__ rbg_abcd1234
            BG_STATUS=RUNNING
            __RIKKAHUB_BG_TASK_END__
            """.trimIndent()
        )
        assertEquals(1, parsed.size)
        assertFalse(parsed.containsKey(""))
        assertEquals(true, parsed.getValue("rbg_abcd1234").running)
    }
}
