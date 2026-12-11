package me.rerere.rikkahub.data.ai.tools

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
import kotlinx.serialization.json.put

/**
 * 可选参数 `workspace`：本次调用要操作的目标工作区名（或 id，取自 `workspace_list`）。
 * 优先传名字，名字唯一命中时按名字解析；id 仍可用（重名时用 id 区分）。
 *
 * 省略时使用助手绑定的工作区；传了未知名字或 id 会报错（**不静默回退**），避免"以为操作 A、
 * 实际落在 B"这类静默失败 —— 该参数此前未在 schema 中声明，
 * 传入即被 JSON 丢弃，所有跨区调用静默作用到当前绑定区。
 */
internal fun JsonObjectBuilder.putWorkspaceProperty() {
    put("workspace", buildJsonObject {
        put("type", "string")
        put(
            "description",
            "Optional target workspace name (or id, from workspace_list). Prefer the name; it is resolved when it uniquely matches a workspace. Defaults to the assistant's bound workspace; an unknown name or id is an error.",
        )
    })
}

/**
 * 解析本次调用的目标工作区 id（名字或 id 都接受）。
 *
 * - 未传或与绑定区相同 → 返回 [boundId]（零开销，不查库）
 * - 传了其他 id → 必须是**已存在**的工作区，否则抛错（**不静默回退**）
 * - 传了名字 → 唯一命中按名字解析（[WorkspaceRepository.resolveWorkspaceId]）
 */
internal suspend fun resolveTargetWorkspaceId(
    workspaceRepository: WorkspaceRepository,
    args: JsonObject,
    boundId: String,
): String {
    val requested = (args["workspace"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (requested.isEmpty() || requested == boundId) return boundId
    if (workspaceRepository.getById(requested) != null) return requested

    // 名字兜底：模型经常把 `workspace_list` 里的 **name**（乃至发行版名）当 id 传进来。
    // 老逻辑只认 id，这种调用会直接 error → 子代理按宪法「无法完成就只回一段说明」收尾，
    // 用户看到的就是「零产物 + 一句话」。名字唯一命中时按名字解析；不唯一/无命中才报错，
    // 并把可用「name (id)」列进错误里，让模型下一次能传对。
    workspaceRepository.resolveWorkspaceId(requested)?.let { return it }

    val all = workspaceRepository.getAll()
    val byName = all.filter { it.name.equals(requested, ignoreCase = true) }
    val known = all.joinToString(", ") { "${it.name} (${it.id})" }
    error(
        if (byName.size > 1) {
            "ambiguous workspace name: $requested matches ${byName.size} workspaces; pass an id. known: $known"
        } else {
            "unknown workspace id or name: $requested (use workspace_list to see available workspaces). known: $known"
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
 * 命中、名字大小写不敏感唯一命中，与执行期 [resolveTargetWorkspaceId]
 * 同口径），再用目标工作区的开关与可写区判定。未知/重名/畸形目标一律
 * fail-closed 需要审批——执行期本来就会报错，审批层先拦住不放行。
 */
internal class WorkspaceApprovalContext(
    private val boundId: String,
    private val targets: Map<String, WorkspaceApprovalTarget>,
    private val nameToIds: Map<String, List<String>>,
) {
    private fun targetFor(args: JsonElement): WorkspaceApprovalTarget? {
        val obj = args.jsonObjectOrNull ?: return null
        val raw = obj["workspace"] ?: return targets[boundId]
        val primitive = raw as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        val requested = primitive.content.trim()
        if (requested.isEmpty() || requested == boundId) return targets[boundId]
        targets[requested]?.let { return it }
        val ids = nameToIds[requested.lowercase()] ?: return null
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
