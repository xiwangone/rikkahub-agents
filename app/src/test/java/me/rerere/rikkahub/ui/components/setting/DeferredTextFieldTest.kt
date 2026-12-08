package me.rerere.rikkahub.ui.components.setting

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 延迟写回输入框的行为回归：输入时只改本地草稿不写回，失焦时只提交一次末值。
 *
 * 根因：输入框的值直接取自设置（DataStore 回流），逐键写库会让回流的旧值把刚输入
 * 的字符顶回来（快速连删时尤其明显）。本组件用本地草稿即时响应输入，失焦时提交
 * 一次，离开页面时兜底提交。
 *
 * 全部用例写进同一个 @Test：Robolectric 每个 @Test 都新建 Application，拆成多个
 * 方法时后几个在 onCreate 即抛 KoinApplicationAlreadyStartedException（同类情况
 * 见 ChatInputIconSizeTest 的注释）。单方法只建一次 Application、Koin 只启动一次。
 * 另用普通 Application 代替 RikkaHubApp：后者的 onCreate 会 startKoin，全量单测
 * 里别的测试类先起了 Koin 时这里再起即抛（同类做法见 BrowserAuditTest）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class DeferredTextFieldTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `typing defers commit until focus loss and commits only the final value`() {
        var externalValue by mutableStateOf("us-east-1")
        var transform by mutableStateOf<(String) -> String>({ it })
        var acceptCommit by mutableStateOf(true)
        val commits = mutableListOf<String>()

        composeRule.setContent {
            Column {
                DeferredTextField(
                    value = externalValue,
                    onCommit = { text ->
                        commits += text
                        if (acceptCommit) {
                            externalValue = text
                            true
                        } else {
                            false
                        }
                    },
                    transform = transform,
                    modifier = Modifier.testTag("f1"),
                )
                DeferredTextField(
                    value = "other",
                    onCommit = { true },
                    modifier = Modifier.testTag("f2"),
                )
            }
        }

        val field1 = composeRule.onNodeWithTag("f1")
        val field2 = composeRule.onNodeWithTag("f2")

        // 场景 A：输入时只改草稿、不写回；失焦时提交一次末值。
        field1.performTextClearance()
        field1.performTextInput("eu-west-1")
        field1.assertTextEquals("eu-west-1")
        assertTrue("typing must not commit while focused", commits.isEmpty())
        field2.requestFocus()
        composeRule.waitForIdle()
        assertEquals(listOf("eu-west-1"), commits)
        field1.assertTextEquals("eu-west-1")

        // 场景 B：快速连输多段，失焦只提交一次末值。
        commits.clear()
        field1.requestFocus()
        field1.performTextInput("-a")
        field1.performTextInput("-b")
        field1.performTextInput("-c")
        field1.assertTextEquals("eu-west-1-a-b-c")
        assertTrue("rapid typing must not commit while focused", commits.isEmpty())
        field2.requestFocus()
        composeRule.waitForIdle()
        assertEquals(listOf("eu-west-1-a-b-c"), commits)

        // 场景 C：transform 在提交前规整（去首尾空白）。
        commits.clear()
        transform = { it.trim() }
        field1.requestFocus()
        field1.performTextClearance()
        field1.performTextInput("  ap-south-1  ")
        field1.assertTextEquals("  ap-south-1  ")
        field2.requestFocus()
        composeRule.waitForIdle()
        assertEquals(listOf("ap-south-1"), commits)
        field1.assertTextEquals("ap-south-1")
        transform = { it }

        // 场景 D：onCommit 拒绝时草稿回退到外部值。
        commits.clear()
        acceptCommit = false
        field1.requestFocus()
        field1.performTextClearance()
        field1.performTextInput("rejected-value")
        field2.requestFocus()
        composeRule.waitForIdle()
        assertEquals(listOf("rejected-value"), commits)
        field1.assertTextEquals("ap-south-1")
        acceptCommit = true

        // 场景 E：未聚焦时外部值变化，输入框跟随。
        externalValue = "followed-value"
        composeRule.waitForIdle()
        field1.assertTextEquals("followed-value")

        // 场景 F：句中空格输入时保留、提交时原样写回。
        // 根因：onValueChange 里立即 trim 时，刚打出的空格会被吃掉，多词输入
        // 会粘成一个词；延迟写回只在提交前规整，输入过程不碰空格。
        commits.clear()
        field1.requestFocus()
        field1.performTextClearance()
        field1.performTextInput("My Provider")
        field1.assertTextEquals("My Provider")
        assertTrue("spaces inside the text must survive typing", commits.isEmpty())
        field2.requestFocus()
        composeRule.waitForIdle()
        assertEquals(listOf("My Provider"), commits)
        field1.assertTextEquals("My Provider")
    }
}
