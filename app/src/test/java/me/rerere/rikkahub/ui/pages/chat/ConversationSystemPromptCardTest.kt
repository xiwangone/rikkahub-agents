package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import me.rerere.rikkahub.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 会话系统提示编辑框的 saved state 回归：大段提示词不再写进 saved state。
 *
 * 根因：编辑框文本之前用 rememberSaveable 持有，切后台时整段提示词被写进
 * saved state，文本过大触发 TransactionTooLargeException 导致进程崩溃。
 * 提示词已实时持久化（保存按钮走 onSystemPromptChange），无需再走 saved state，
 * 因此改用 remember；展开态仍是布尔值，继续用 rememberSaveable。
 *
 * 本用例用 StateRestorationTester 模拟一次状态保存/恢复：恢复后编辑内容
 * 应回落到初始提示词（证明文本没进 saved state），而展开态应保留（证明
 * 布尔开关仍走 saved state）。全部用例写进同一个 @Test：Robolectric 每个
 * @Test 都新建 Application，拆成多个方法时后几个在 onCreate 即抛
 * KoinApplicationAlreadyStartedException（同类情况见 DeferredTextFieldTest
 * 的注释）。另用普通 Application 代替 RikkaHubApp：后者的 onCreate 会
 * startKoin，全量单测里别的测试类先起了 Koin 时这里再起即抛。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class ConversationSystemPromptCardTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `edited prompt is not restored from saved state but expanded state is`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val buttonLabel = context.getString(R.string.chat_page_conversation_system_prompt)
        val initialPrompt = "PROMPT-" + "x".repeat(5000)
        val promptHead = initialPrompt.substring(0, 100)
        val restorationTester = StateRestorationTester(composeRule)

        restorationTester.setContent {
            ConversationSystemPromptButton(
                customSystemPrompt = initialPrompt,
                onSystemPromptChange = {},
            )
        }

        // 展开编辑面板，改掉文本。
        composeRule.onNodeWithText(buttonLabel + " ✎").performClick()
        composeRule.onNodeWithText(initialPrompt).performTextReplacement("EDITED")
        // 注意：此版本里输入框节点的 Text 属性是 label 文案，值在 EditableText 里，
        // assertTextEquals 断言的是 Text 属性，用它会误判；用存在性断言即可。
        composeRule.onNodeWithText("EDITED").assertIsDisplayed()

        // 模拟一次切后台的状态保存/恢复。
        restorationTester.emulateSavedInstanceStateRestore()

        // 编辑内容没有进 saved state：恢复后回到初始提示词。
        composeRule.onNodeWithText("EDITED").assertDoesNotExist()
        composeRule.onNodeWithText(promptHead, substring = true).assertExists()
        // 展开态仍走 saved state：面板还在，输入框可见（上面一行已证明）。
    }
}
