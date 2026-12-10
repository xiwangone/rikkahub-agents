package me.rerere.rikkahub.ui.components.vault

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.di.viewModelModule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 回归：对话框里输完凭据直接点确认，草稿静默丢失。
 *
 * 根因：SecretRefField 打字只改本地草稿、失焦才写回；确认按钮的 onClick 与
 * 失焦回调不在同一帧，点确认时父级读到的仍是旧值（口令字段显示已填、
 * 落库却是 NULL；输完先点另一个字段强制失焦再确认才正确）。
 *
 * 修法：SecretRefFieldState 句柄——父级在确认前调 commitAll() 同步提交全部
 * 草稿再读值。场景 A 断言修法后确认能读到刚输的值；场景 B 断言不带句柄时
 * 确认读到的仍是旧值（缺陷本身；时序依赖焦点回调）。
 * 两个场景各一个 @Test 方法：同一方法内调两次 setContent 会抛
 * "Activity has already set content"（compose-test 规则限制）。
 *
 * Koin 安排：同 BackendProviderConfigureTest（@Before 先 stopKoin 再 startKoin，
 * 模块 appModule/viewModelModule/dataSourceModule/repositoryModule；@After stopKoin）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class SecretRefFieldDraftLossTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setUp() {
        runCatching { stopKoin() }
        startKoin {
            androidContext(ApplicationProvider.getApplicationContext())
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }
    }

    @After
    fun tearDown() {
        runCatching { stopKoin() }
    }

    @Test
    fun `confirm after typing captures the secret with handle`() {
        // 场景 A：带句柄 + 确认前 commitAll → 确认读到刚输的值。
        var secretA by mutableStateOf("")
        var capturedA: String? = null
        composeRule.setContent {
            val state = remember { SecretRefFieldState() }
            Column {
                SecretRefField(
                    value = secretA,
                    onValueChange = { secretA = it },
                    label = "Password",
                    modifier = Modifier.testTag("secretA"),
                    state = state,
                )
                Button(
                    onClick = {
                        state.commitAll()
                        capturedA = secretA
                    },
                    modifier = Modifier.testTag("confirmA"),
                ) { Text("Confirm") }
            }
        }
        composeRule.onNodeWithTag("secretA").performTextInput("Test1234")
        composeRule.onNodeWithTag("confirmA").performClick()
        assertEquals("Test1234", capturedA)
    }

    @Test
    fun `confirm after typing loses the secret without handle`() {
        // 场景 B：不带句柄 → 确认时读到的仍是旧值（缺陷本身）。
        var secretB by mutableStateOf("")
        var capturedB: String? = null
        composeRule.setContent {
            Column {
                SecretRefField(
                    value = secretB,
                    onValueChange = { secretB = it },
                    label = "Password",
                    modifier = Modifier.testTag("secretB"),
                )
                Button(
                    onClick = { capturedB = secretB },
                    modifier = Modifier.testTag("confirmB"),
                ) { Text("Confirm") }
            }
        }
        composeRule.onNodeWithTag("secretB").performTextInput("Test1234")
        composeRule.onNodeWithTag("confirmB").performClick()
        assertEquals("", capturedB)
    }
}
