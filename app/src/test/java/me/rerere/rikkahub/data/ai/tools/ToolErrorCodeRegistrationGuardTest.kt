package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 防漂移：信封助手产出的字面量业务码必须登记在 [ToolErrors] 的分类表或
 * recovery 表中（两表并集），否则 category/recovery 只能落默认桶，模型拿到
 * 的恢复指引会失真。新增业务码时先在 ToolErrors 两表中登记（分类按
 * missing_/invalid_ 前缀→INVALID_PARAMS、_not_found 后缀/unknown_ 前缀→
 * RESOURCE_NOT_FOUND（unknown_tool 类→METHOD_NOT_FOUND）、_failed/_error
 * 后缀→INTERNAL_ERROR、_too_large 后缀→CONTENT_TOO_LARGE，其余无标准码者
 * →SERVER_ERROR），再写产出方。
 *
 * 扫描面（app + ai 主源码，ToolErrors.kt 自身除外）：
 * - 信封助手首参字面量：envelopeFor/partsFor/textFor/fmErrEnvelope/
 *   vaultErrorEnvelope/errEnv/errEnvelope/errorResponse/errorOutput/arcErr/
 *   unzipAbort/sessionErrorEnvelope/memoryError/acpApprovalFailed/
 *   appIconErrEnvelope/err/errorPayload；
 * - `error = "code"` / `error = if (...) "a" else "b"` 具名参数；
 * - 嵌套逐项结果的 `put("error", "code")`（含 if/else 两支）；
 * - 动态产出方的字面量源头：ParseResult.Err / TaskAuthCheck.Err /
 *   Result.Reject / useSkillError 第二参 / errorCode = / Violation("code")。
 *
 * 动态码 allowlist（产出方拿不到字面量，靠源头登记或显式清单覆盖）：
 * - `ToolErrors.classifyMessage(...)`：返回码在 [classifyCodes] 显式清单中
 *   逐个断言已登记（vault fail/pgpFail lambda 等走这条）；
 * - `parsed.error` / `checked.code`（WorkflowTools）：源头 ParseResult.Err /
 *   TaskAuthCheck.Err 字面量已被扫描覆盖；
 * - SubAgent Reject：源头 Result.Reject 字面量已被扫描覆盖；
 * - `contentOverwriteError(..., code)`：调用点字面量 file_exists /
 *   destination_exists 在 [classifyCodes] 清单中断言；
 * - fmErrEnvelope 的 Violation.code：Violation("code") 字面量已被扫描覆盖；
 * - SpeechToTextTool 的 recognizer errorName：外部系统给的名字（含空格走
 *   classifyMessage，snake_case 直通），无法静态登记，落默认桶；
 * - FileBatchTools 逐项 outcome error：字面量 not_found/destination_exists/
 *   io_error 均已登记（经其他产出方扫描覆盖）；
 * - ToolErrors 常量码（INVALID_ARGUMENT 等）：在 [classifyCodes] 清单中断言。
 */
class ToolErrorCodeRegistrationGuardTest {

    /** classifyMessage 返回码 + ToolErrors 常量码 + contentOverwriteError 调用点码。 */
    private val classifyCodes = setOf(
        // classifyMessage
        "already_exists", "authorization_required", "not_found", "permission_denied",
        "timeout", "service_unavailable", "invalid_argument", "tool_failed",
        // ToolErrors 常量
        "invalid_path", "hardline_blocked", "unsupported", "internal_error",
        "generation_failed", "interrupted", "tool_cancelled_wall_clock",
        "turn_budget_exhausted",
        // contentOverwriteError 调用点
        "file_exists", "destination_exists", "entry_exists",
    )

    private val helperCall = Regex(
        """\b(?:envelopeFor|partsFor|textFor|fmErrEnvelope|vaultErrorEnvelope|errEnv|""" +
            """errEnvelope|errorResponse|errorOutput|arcErr|unzipAbort|sessionErrorEnvelope|""" +
            """memoryError|acpApprovalFailed|appIconErrEnvelope|err|errorPayload)\s*\(\s*""" +
            """(?:error\s*=\s*)?"([A-Za-z][A-Za-z0-9_]*)"""",
    )
    private val errorNamedArg = Regex(
        """\berror\s*=\s*(?:if\s*\([^)]*\)\s*)?"([A-Za-z][A-Za-z0-9_]*)"(?:\s*else\s*"([A-Za-z][A-Za-z0-9_]*)")?""",
    )
    private val putError = Regex(
        """put\("error",\s*(?:if\s*\([^)]*\)\s*)?"([A-Za-z][A-Za-z0-9_]*)"(?:\s*else\s*"([A-Za-z][A-Za-z0-9_]*)")?""",
    )
    private val producerLiteral = Regex(
        """\b(?:ParseResult\.Err|TaskAuthCheck\.Err|Result\.Reject|Violation)\(\s*"([A-Za-z][A-Za-z0-9_]*)""" +
            """|\buseSkillError\([^,]+,\s*"([A-Za-z][A-Za-z0-9_]*)""" +
            """|\berrorCode\s*=\s*"([A-Za-z][A-Za-z0-9_]*)"""",
    )
    private val mapEntry = Regex(""""([A-Za-z][A-Za-z0-9_]*)"\s+to\s+\w+""")

    private fun repoRoot(): File {
        // gradle test 的 workingDir 是模块目录（app/），仓库根在其上一级；
        // 从仓库根运行时 workingDir 本身即根。两种都认。
        val candidates = listOf(File("."), File(".."))
        return candidates.firstOrNull {
            File(it, "app/src/main/java/me/rerere/rikkahub/data/ai/tools/ToolErrors.kt").isFile
        } ?: error("repo root not found from ${File(".").absolutePath}")
    }

    private fun mapKeys(toolErrorsText: String, begin: String, end: String): List<String> {
        val section = toolErrorsText.substringAfter(begin).substringBefore(end)
        return mapEntry.findAll(section).map { it.groupValues[1] }.toList()
    }

    private fun scanFile(file: File, root: File, record: (String, String) -> Unit) {
        val text = file.readText()
        val where = file.relativeTo(root).path
        val codes = listOf(helperCall, errorNamedArg, putError, producerLiteral)
            .flatMap { regex -> regex.findAll(text) }
            .flatMap { match -> match.groupValues.drop(1) }
            .filter { group -> group.isNotEmpty() }
        codes.forEach { code -> record(code, where) }
    }

    @Test
    fun `literal error codes are registered in category or recovery map`() {
        val root = repoRoot()
        val toolErrors = File(
            root,
            "app/src/main/java/me/rerere/rikkahub/data/ai/tools/ToolErrors.kt",
        ).readText()
        val categoryKeys = mapKeys(toolErrors, "CATEGORY_MAP_BEGIN", "CATEGORY_MAP_END")
        val recoveryKeys = mapKeys(toolErrors, "RECOVERY_MAP_BEGIN", "RECOVERY_MAP_END")

        // 重复键在 mapOf 里静默覆盖，先拦住（invalid_range 曾重复登记）。
        for ((name, keys) in listOf("CATEGORY_MAP" to categoryKeys, "RECOVERY_MAP" to recoveryKeys)) {
            val duplicates = keys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            assertTrue("$name has duplicate keys: $duplicates", duplicates.isEmpty())
        }
        val registered = categoryKeys.toSet() + recoveryKeys.toSet()

        val unregistered = sortedMapOf<String, MutableList<String>>()
        fun record(code: String, where: String) {
            if (code !in registered) unregistered.getOrPut(code) { mutableListOf() } += where
        }
        for (code in classifyCodes) record(code, "classifyCodes explicit list")

        for (module in listOf("app", "ai")) {
            val srcRoot = File(root, "$module/src/main/java")
            if (!srcRoot.isDirectory) continue
            srcRoot.walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.name != "ToolErrors.kt" }
                .forEach { file -> scanFile(file, root) { code, where -> record(code, where) } }
        }

        assertTrue(
            "Unregistered literal error codes (register in ToolErrors category/recovery maps):\n" +
                unregistered.entries.joinToString("\n") { (code, places) ->
                    "  $code <- ${places.distinct().take(3).joinToString(", ")}"
                },
            unregistered.isEmpty(),
        )
    }

    @Test
    fun `recovery spot checks for previously mislabelled codes`() {
        // 安全底线/解压上限：重试无意义。
        assertTrue(ToolErrors.recoveryFor("blocked_by_safety_floor") == ToolErrors.RECOVERY_ABORT)
        assertTrue(ToolErrors.recoveryFor("zip_bomb") == ToolErrors.RECOVERY_ABORT)
        // 服务不可用：瞬时故障可重试。
        assertTrue(ToolErrors.recoveryFor("service_unavailable") == ToolErrors.RECOVERY_RETRY)
        assertTrue(ToolErrors.recoveryFor("search_failed") == ToolErrors.RECOVERY_RETRY)
        assertTrue(ToolErrors.recoveryFor("network_error") == ToolErrors.RECOVERY_RETRY)
        // 已存在冲突：改名/overwrite 后再调。
        for (code in listOf("destination_exists", "file_exists", "entry_exists", "already_exists")) {
            assertTrue(code, ToolErrors.recoveryFor(code) == ToolErrors.RECOVERY_FIX_PARAM)
        }
        // 部分删除/删除失败：核对剩余项与路径权限后再调，不无脑重试也不放弃。
        assertTrue(ToolErrors.recoveryFor("partial_delete") == ToolErrors.RECOVERY_FIX_PARAM)
        assertTrue(ToolErrors.recoveryFor("delete_failed") == ToolErrors.RECOVERY_FIX_PARAM)
        // 键盘动作可能已部分应用；先核验当前状态，不盲目重放。
        assertTrue(ToolErrors.recoveryFor("keyboard_operation_failed") == ToolErrors.RECOVERY_FIX_PARAM)
        assertTrue(ToolErrors.recoveryFor("keyboard_operation_outcome_unknown") == ToolErrors.RECOVERY_FIX_PARAM)
        // 显式登记的四码分类。
        assertTrue(ToolErrors.categoryFor("permission_denied") == ToolErrors.SERVER_ERROR)
        assertTrue(ToolErrors.categoryFor("timeout") == ToolErrors.SERVER_ERROR)
        assertTrue(ToolErrors.categoryFor("keyboard_operation_outcome_unknown") == ToolErrors.SERVER_ERROR)
        assertTrue(ToolErrors.categoryFor("invalid_path") == ToolErrors.INVALID_PARAMS)
        assertTrue(ToolErrors.categoryFor("unsupported") == ToolErrors.SERVER_ERROR)
        assertTrue(ToolErrors.categoryFor("authorization_required") == ToolErrors.SERVER_ERROR)
    }
}
