package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.delay
import me.rerere.rikkahub.R
import me.rerere.workspace.WorkspaceFileEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 新建文件夹按钮防重入（Robolectric + Compose 测试）。
 *
 * 覆盖两点：
 * - 快速双击新建按钮只建一次：第二次点击被进行中守卫拦住（按钮禁用 + onClick 内 early return），
 *   onCreateFolder 只收到一次调用；旧行为会建两次，第二建因同名已存在而报失败。
 * - 进行中按钮禁用：创建未完成时按钮是禁用态，完成后恢复可点。
 *
 * 守卫是声明式 Compose state（与本批其他按钮同口径），其余按钮不再逐一建 UI 测试；
 * 行为由编译 + 全量单测覆盖。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class WorkspaceCreateFolderGuardTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun setDialog(
        calls: MutableList<String>,
        onConfirm: (String) -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            MaterialTheme {
                WorkspaceDirectoryPickerDialog(
                    blockedPath = null,
                    startPath = "/workspace",
                    onListDirectories = {
                        listOf(
                            WorkspaceFileEntry(
                                path = "/workspace/existing",
                                name = "existing",
                                isDirectory = true,
                                sizeBytes = 0,
                                updatedAt = 0,
                            ),
                        )
                    },
                    onConfirm = onConfirm,
                    onDismiss = {},
                    onCreateFolder = { _, name ->
                        calls += name
                        // 模拟真实建文件夹耗时：把竞态窗口撑开，第二次点击必然落在进行中。
                        delay(500)
                        Result.success("/workspace/$name")
                    },
                )
            }
        }
        // 先输名字：按钮在名字为空时本就是禁用态（newTrimmed.isNotBlank() 为 false），
        // 输名字前等它 enabled 永远等不到；输完再等，名字非空 + 目录已加载才可点。
        composeRule
            .onNode(hasSetTextAction())
            .performTextInput("newfolder")
        composeRule.waitUntil(timeoutMillis = 5000) {
            runCatching {
                composeRule
                    .onNodeWithText(context.getString(R.string.workspace_detail_create_folder_and_move))
                    .assertIsEnabled()
            }.isSuccess
        }
    }

    @Test
    fun `double tap on create folder only creates once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calls = mutableListOf<String>()
        var confirmed: String? = null
        setDialog(calls) { confirmed = it }

        val createText = context.getString(R.string.workspace_detail_create_folder_and_move)
        // 同一手势里连点两次：第二次点击落在进行中，必须被拦住。
        composeRule.onNodeWithText(createText).performTouchInput {
            click()
            click()
        }
        // 进行中按钮是禁用态。
        composeRule.onNodeWithText(createText).assertIsNotEnabled()
        composeRule.waitUntil(timeoutMillis = 5000) { confirmed != null }
        assertEquals(listOf("newfolder"), calls)
        assertEquals("/workspace/newfolder", confirmed)
        // 完成后按钮恢复可点。
        composeRule.onNodeWithText(createText).performClick()
        composeRule.waitUntil(timeoutMillis = 5000) { calls.size == 2 }
        assertEquals(listOf("newfolder", "newfolder"), calls)
    }
}
