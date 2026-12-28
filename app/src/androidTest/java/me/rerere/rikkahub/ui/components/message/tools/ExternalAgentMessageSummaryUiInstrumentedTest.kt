package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalAgentMessageSummaryUiInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun subagentSuccessSummaryRendersTaskStatusAndResult() {
        val context = toolContext(
            toolName = "subagent_dispatch",
            input = """{"task":"Review the synthetic patch","agent":"reviewer"}""",
            content = """{"status":"SUCCEEDED","result":"Synthetic result: looks good"}""",
        )

        composeRule.setContent {
            TestTheme {
                Column {
                    SubagentDispatchToolUI.Summary(context)
                }
            }
        }

        composeRule.onNodeWithText("Status: Completed").assertIsDisplayed()
        composeRule.onNodeWithText("Review the synthetic patch").assertIsDisplayed()
        composeRule.onNodeWithText("Synthetic result: looks good").assertIsDisplayed()
    }

    @Test
    fun acpSuccessSummaryRendersReturnedText() {
        val context = toolContext(
            toolName = "acp_subagent",
            input = """{"task":"Inspect synthetic fixture"}""",
            content = """{"success":true,"text":"Synthetic ACP success output"}""",
        )

        composeRule.setContent {
            TestTheme {
                Column {
                    AcpSubagentToolUI.Summary(context)
                }
            }
        }

        composeRule.onNodeWithText("Status: Completed").assertIsDisplayed()
        composeRule.onNodeWithText("Inspect synthetic fixture").assertIsDisplayed()
        composeRule.onNodeWithText("Synthetic ACP success output").assertIsDisplayed()
    }

    @Test
    fun acpFailureSummaryKeepsPartialOutputVisible() {
        val context = toolContext(
            toolName = "acp_subagent",
            input = """{"task":"Run synthetic failure fixture"}""",
            content = """{"message":"Synthetic command failed","data":{"error":"timeout","partial_text":"Synthetic partial output before timeout"}}""",
        )

        composeRule.setContent {
            TestTheme {
                Column {
                    AcpSubagentToolUI.Summary(context)
                }
            }
        }

        composeRule.onNodeWithText("Status: Failed").assertIsDisplayed()
        composeRule.onNodeWithText("Run synthetic failure fixture").assertIsDisplayed()
        composeRule.onNodeWithText("Synthetic partial output before timeout").assertIsDisplayed()
    }

    private fun toolContext(toolName: String, input: String, content: String): ToolUIContext {
        val tool = UIMessagePart.Tool(
            toolCallId = "synthetic-visual-test",
            toolName = toolName,
            input = input,
        )
        return ToolUIContext(
            tool = tool,
            arguments = Json.parseToJsonElement(input),
            content = Json.parseToJsonElement(content),
            loading = false,
        )
    }

    @Composable
    private fun TestTheme(content: @Composable () -> Unit) {
        MaterialTheme(colorScheme = lightColorScheme(), content = content)
    }
}
