package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposeStepsToolTest {

    private fun echoTool(name: String, needsApproval: Boolean = false): Tool = Tool(
        name = name,
        description = "echo",
        needsApproval = { needsApproval },
        execute = { input ->
            listOf(UIMessagePart.Text("""{"success":true,"echo":$input,"id":"$name-1"}"""))
        },
    )

    private fun failingTool(name: String): Tool = Tool(
        name = name,
        description = "fails",
        execute = {
            listOf(
                UIMessagePart.Text(
                    ToolErrors.textFor("not_found", "missing thing"),
                ),
            )
        },
    )

    private fun run(tools: List<Tool>, inputJson: String): kotlinx.serialization.json.JsonObject =
        runBlocking {
            Json.parseToJsonElement(
                runComposeSteps(tools, Json.parseToJsonElement(inputJson)),
            ).jsonObject
        }

    @Test
    fun `steps run in order and ref passes typed values`() {
        val result = run(
            listOf(echoTool("first_tool"), echoTool("second_tool")),
            """{"steps":[
                {"tool":"first_tool","args":{"n":41}},
                {"tool":"second_tool","args":{"from":"${'$'}ref:0.id","count":"${'$'}ref:0.echo.n"}}
            ]}""",
        )
        assertEquals("true", checkNotNull(result["success"]).jsonPrimitive.content)
        assertEquals(
            listOf("0:first_tool", "1:second_tool"),
            checkNotNull(result["applied"]).jsonArray.map { it.jsonPrimitive.content },
        )
        val secondStep = checkNotNull(result["steps"]).jsonArray[1].jsonObject
        val secondEcho = checkNotNull(secondStep["output"]).jsonObject["echo"]
            ?.jsonObject ?: error("missing echo")
        assertEquals("first_tool-1", checkNotNull(secondEcho["from"]).jsonPrimitive.content)
        assertEquals("41", checkNotNull(secondEcho["count"]).jsonPrimitive.content)
    }

    @Test
    fun `when failure runs recovery and ungated steps skip after failure`() {
        val result = run(
            listOf(failingTool("bad_tool"), echoTool("plain_tool"), echoTool("recovery_tool")),
            """{"steps":[
                {"tool":"bad_tool","args":{}},
                {"tool":"plain_tool","args":{}},
                {"tool":"recovery_tool","args":{},"when":{"step":0,"status":"failure"}}
            ]}""",
        )
        val statuses = checkNotNull(result["steps"]).jsonArray.map {
            checkNotNull(it.jsonObject["status"]).jsonPrimitive.content
        }
        assertEquals(listOf("failure", "skipped", "success"), statuses)
        assertEquals("true", checkNotNull(result["partial"]).jsonPrimitive.content)
        assertEquals(
            listOf("2:recovery_tool"),
            checkNotNull(result["applied"]).jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `when field equals gates on output values`() {
        val result = run(
            listOf(echoTool("first_tool"), echoTool("second_tool")),
            """{"steps":[
                {"tool":"first_tool","args":{}},
                {"tool":"second_tool","args":{},"when":{"step":0,"field":"id","equals":"nope"}}
            ]}""",
        )
        assertEquals(
            "skipped",
            checkNotNull(
                checkNotNull(result["steps"]).jsonArray[1].jsonObject["status"],
            ).jsonPrimitive.content,
        )
    }

    @Test
    fun `per-call confirmation steps are refused before anything runs`() {
        var ran = false
        val marker = Tool(
            name = "marker_tool",
            description = "marker",
            execute = {
                ran = true
                listOf(UIMessagePart.Text("""{"success":true}"""))
            },
        )
        val result = run(
            listOf(marker, echoTool("delete_file")),
            """{"steps":[
                {"tool":"marker_tool","args":{}},
                {"tool":"delete_file","args":{"path":"/tmp/x"}}
            ]}""",
        )
        assertTrue(!ran)
        assertTrue(result.toString().contains("per-call confirmation"))
    }

    @Test
    fun `dry run delete step is allowed as preview`() {
        val result = run(
            listOf(echoTool("delete_file")),
            """{"steps":[{"tool":"delete_file","args":{"path":"/tmp/x","dry_run":true}}]}""",
        )
        assertEquals("true", checkNotNull(result["success"]).jsonPrimitive.content)
    }

    @Test
    fun `unknown and nested steps are refused`() {
        val unknown = run(
            listOf(echoTool("first_tool")),
            """{"steps":[{"tool":"nope_tool","args":{}}]}""",
        )
        assertTrue(unknown.toString().contains("unknown_tool"))
        val nested = run(
            listOf(echoTool("compose_steps")),
            """{"steps":[{"tool":"compose_steps","args":{"steps":[]}}]}""",
        )
        assertTrue(nested.toString().contains("cannot run inside compose_steps"))
    }

    @Test
    fun `step count cap is enforced`() {
        val steps = (1..51).joinToString(",") { """{"tool":"first_tool","args":{}}""" }
        val result = run(listOf(echoTool("first_tool")), """{"steps":[$steps]}""")
        assertTrue(result.toString().contains("1..50"))
    }

    @Test
    fun `embedded refs render inside larger strings and keys`() {
        val result = run(
            listOf(echoTool("first_tool"), echoTool("second_tool")),
            """{"steps":[
                {"tool":"first_tool","args":{"n":41}},
                {"tool":"second_tool","args":{
                    "cmd":"echo ${'$'}ref:0.id count=${'$'}ref:0.echo.n done",
                    "obj":"x ${'$'}ref:0.echo y",
                    "${'$'}ref:0.id":"keyed"
                }}
            ]}""",
        )
        assertEquals("true", checkNotNull(result["success"]).jsonPrimitive.content)
        val secondEcho = checkNotNull(result["steps"]).jsonArray[1].jsonObject["output"]
            ?.jsonObject?.get("echo")?.jsonObject ?: error("missing echo")
        assertEquals(
            "echo first_tool-1 count=41 done",
            checkNotNull(secondEcho["cmd"]).jsonPrimitive.content,
        )
        assertEquals(
            """x {"n":41} y""",
            checkNotNull(secondEcho["obj"]).jsonPrimitive.content,
        )
        assertEquals("keyed", checkNotNull(secondEcho["first_tool-1"]).jsonPrimitive.content)
    }

    @Test
    fun `chat scope eligibility covers read and write batches`() {
        fun eligible(json: String) =
            isComposeStepsChatScopeEligible(Json.parseToJsonElement(json))
        assertTrue(eligible("""{"steps":[{"tool":"list_files","args":{}},{"tool":"read_file","args":{}}]}"""))
        assertTrue(eligible("""{"steps":[{"tool":"delete_file","args":{"dry_run":true}}]}"""))
        assertTrue(eligible("""{"steps":[{"tool":"list_files","args":{}},{"tool":"write_text_file","args":{}}]}"""))
        assertTrue(eligible("""{"steps":[{"tool":"workspace_shell","args":{}}]}"""))
        assertTrue(!eligible("""{"steps":[]}"""))
        assertTrue(!eligible("""{"steps":[{"tool":""}]}"""))
    }

    @Test
    fun `approval is asked only when a step asks`() {
        val readOnly = composeStepsTool { listOf(echoTool("first_tool")) }
        assertTrue(
            !readOnly.needsApproval(
                Json.parseToJsonElement("""{"steps":[{"tool":"first_tool","args":{}}]}"""),
            ),
        )
        val writing = composeStepsTool { listOf(echoTool("first_tool", needsApproval = true)) }
        assertTrue(
            writing.needsApproval(
                Json.parseToJsonElement("""{"steps":[{"tool":"first_tool","args":{}}]}"""),
            ),
        )
    }
    @Test
    fun `path gated step with ref asks approval, others do not`() {
        val tool = composeStepsTool {
            listOf(echoTool("workspace_write_file"), echoTool("read_file"))
        }
        fun asks(json: String) = tool.needsApproval(Json.parseToJsonElement(json))
        assertTrue(
            asks(
                """{"steps":[{"tool":"read_file","args":{}},""" +
                    """{"tool":"workspace_write_file","args":{"path":"/workspace/${'$'}ref:0.name","content":"x"}}]}""",
            ),
        )
        assertTrue(
            asks(
                """{"steps":[{"tool":"workspace_write_file","args":{"path":{"${'$'}ref":"0.path"}}}]}""",
            ),
        )
        assertTrue(
            !asks("""{"steps":[{"tool":"workspace_write_file","args":{"path":"/workspace/a.txt"}}]}"""),
        )
        assertTrue(
            !asks("""{"steps":[{"tool":"read_file","args":{"path":"/workspace/${'$'}ref:0.name"}}]}"""),
        )
    }

}