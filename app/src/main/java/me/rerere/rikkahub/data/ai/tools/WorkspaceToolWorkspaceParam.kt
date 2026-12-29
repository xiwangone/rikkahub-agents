package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.repository.WorkspaceRepository

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonElement
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.workspace.WorkspaceLayout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put

/**
 * 可选参数 `workspace`：本次调用要操作的目标工作区 label（`name#id前8位`，
 * 取自 `workspace_list`），完整 id 亦可。
 *
 * 省略时使用助手绑定的工作区。纯名称不是标识：工作区改名或删除后名称可被
 * 另一个工作区复用，只用名称旧调用会静默落到另一台机器上。label 对不上
 * （含纯名称）一律报错（**不静默回退**），错误里列出可用 label 供重试。
 */
internal fun JsonObjectBuilder.putWorkspaceProperty() {
    put("workspace", buildJsonObject {
        put("type", "string")
        put(
            "description",
            "Optional target workspace label (name#id-prefix, from workspace_list) or full id. A plain name is not accepted: names can be reused after rename or deletion. Defaults to the assistant's bound workspace; an unmatched label or id is an error.",
        )
    })
}

/**
 * 解析本次调用的目标工作区 id（label 或完整 id）。
 *
 * - 未传或与绑定区 id 相同 → 返回 [boundId]（零开销，不查库）
 * - 传了 label / 其他 id → 必须是**已存在**的工作区，否则抛错（**不静默回退**）
 * - 传了纯名称 → 抛错并给出对应 label：名称可被复用，无法确认指代的是哪个
 *   工作区（[WorkspaceRepository.resolveWorkspaceId]）
 */
internal suspend fun resolveTargetWorkspaceId(
    workspaceRepository: WorkspaceRepository,
    args: JsonObject,
    boundId: String,
    excludedIds: Set<String> = emptySet(),
): String {
    val requested = (args["workspace"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (requested.isEmpty() || requested == boundId) {
        // 主区被排除时工具本不下发；兜底拒绝，不静默放行。
        if (boundId in excludedIds) error("workspace is excluded for this assistant")
        return boundId
    }
    workspaceRepository.resolveWorkspaceId(requested)?.let { resolved ->
        // 排除的工作区对助手不可达，错误里不泄露其 label。
        if (resolved in excludedIds) error("unknown workspace label or id: $requested")
        return resolved
    }

    val all = workspaceRepository.getAll().filter { it.id !in excludedIds }
    val known = all.joinToString(", ") { "${it.label()} (${it.id})" }
    val byName = all.filter { it.name.equals(requested, ignoreCase = true) }
    error(
        when {
            byName.isNotEmpty() ->
                "workspace name alone is not an identifier: $requested; " +
                    "use the label ${byName.joinToString(", ") { it.label() }} (or the full id). known: $known"
            '#' in requested ->
                "workspace label does not match any workspace: $requested " +
                    "(renamed or deleted since the label was issued?). known: $known"
            else ->
                "unknown workspace label or id: $requested " +
                    "(use workspace_list to see available workspaces). known: $known"
        },
    )
}

/** 单个工作区的审批判定材料：布局（可写区）与该工作区自己的审批开关覆盖。 */
internal data class WorkspaceApprovalTarget(
    val layout: WorkspaceLayout?,
    val overrides: Map<String, Boolean>,
)

/**
 * 按**目标工作区**判定工具审批的上下文。
 *
 * 工具的 `needsApproval` 是同步闭包、拿不到仓库，所以装配工具时预载全部
 * 工作区的 layout/overrides；调用时先从参数 `workspace` 解析目标（id 精确
 * 命中、label 大小写不敏感唯一命中，与执行期 [resolveTargetWorkspaceId]
 * 同口径），再用目标工作区的开关与可写区判定。未知/纯名称/畸形目标一律
 * fail-closed 需要审批——执行期本来就会报错，审批层先拦住不放行。
 */
internal class WorkspaceApprovalContext(
    private val boundId: String,
    private val targets: Map<String, WorkspaceApprovalTarget>,
    private val labelToIds: Map<String, List<String>>,
    /** 助手级排除的工作区 id：执行期解析拒绝、审批 fail-closed。 */
    val excludedIds: Set<String> = emptySet(),
) {
    private fun targetFor(args: JsonElement): WorkspaceApprovalTarget? {
        val obj = args.jsonObjectOrNull ?: return null
        val raw = obj["workspace"] ?: return targets[boundId]
        val primitive = raw as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        val requested = primitive.content.trim()
        if (requested.isEmpty() || requested == boundId) return targets[boundId]
        targets[requested]?.let { return it }
        val ids = labelToIds[requested.lowercase()] ?: return null
        return ids.singleOrNull()?.let { targets[it] }
    }

    /** 目标工作区的开关（含中央门）是否要求审批；目标解析不了时需要审批。 */
    fun needsApproval(toolName: String, args: JsonElement): Boolean {
        val target = targetFor(args) ?: return true
        return resolveWorkspaceToolApprovalWithCentral(toolName, target.overrides)
    }

    /** 带单路径参数的写工具：开关要求审批，或路径落在目标工作区可写区之外。 */
    fun needsApprovalForPath(toolName: String, args: JsonElement): Boolean {
        val target = targetFor(args) ?: return true
        if (resolveWorkspaceToolApprovalWithCentral(toolName, target.overrides)) return true
        val layout = target.layout ?: return true
        return args.pathOutsideWritableRoots(layout, "path")
    }

    /** 双路径写工具 (move/copy)：源或目标任一落在可写区之外就要审批，解析失败同样要。 */
    fun needsApprovalForPaths(toolName: String, args: JsonElement, vararg names: String): Boolean {
        val target = targetFor(args) ?: return true
        if (resolveWorkspaceToolApprovalWithCentral(toolName, target.overrides)) return true
        val layout = target.layout ?: return true
        return names.any { args.pathOutsideWritableRoots(layout, it) }
    }

    /** 多文件编辑：任一文件路径落在目标工作区可写区之外就要审批，解析失败同样要。 */
    fun needsApprovalForApplyEdits(args: JsonElement): Boolean {
        val target = targetFor(args) ?: return true
        if (resolveWorkspaceToolApprovalWithCentral("workspace_apply_edits", target.overrides)) {
            return true
        }
        val layout = target.layout ?: return true
        val files = args.jsonObjectOrNull?.get("files")?.jsonArrayOrNull ?: return true
        return files.any { it.pathOutsideWritableRoots(layout, "path") }
    }
}

/**
 * 多区绑定时把工具 schema 的 `workspace` 参数必填化并加 enum（绑定集 label）。
 *
 * 单区（[boundLabels] 不足两个）原样返回，签名不变。没有 `workspace` 属性的
 * 工具（如 workspace_list、agent-tools）原样返回——agent-tools 在模块边界外，
 * 只打主工作区，装配处在描述里明示。enum 只列绑定集 label，但执行期仍接受
 * 全部已建工作区的 label/id（不收紧可达范围）。
 */
internal fun requireWorkspaceParam(schema: InputSchema?, boundLabels: List<String>): InputSchema? {
    if (boundLabels.size < 2 || schema !is InputSchema.Obj) return schema
    val workspaceProp = schema.properties["workspace"] as? JsonObject ?: return schema
    val properties = buildJsonObject {
        schema.properties.forEach { (key, value) ->
            if (key == "workspace") {
                put(key, buildJsonObject {
                    workspaceProp.forEach { (k, v) -> if (k != "description" && k != "enum") put(k, v) }
                    put(
                        "description",
                        "Required target workspace label. This conversation binds multiple workspaces: " +
                            boundLabels.joinToString(", ") +
                            ". Always pass the label of the workspace you mean to operate on; " +
                            "a plain name is not accepted.",
                    )
                    put("enum", buildJsonArray { boundLabels.forEach { add(JsonPrimitive(it)) } })
                })
            } else {
                put(key, value)
            }
        }
    }
    val required = (schema.required.orEmpty() + "workspace").distinct()
    return InputSchema.Obj(properties = properties, required = required)
}
