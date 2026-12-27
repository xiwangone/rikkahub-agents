package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid

/**
 * 绑定集：主工作区（会话覆盖优先）+ 助手级额外绑定 + 会话级额外绑定，去重保序。
 *
 * 绑定集不收紧可达范围——workspace_* 工具仍可按 label 打到全部已建工作区，
 * 审批按目标工作区判定。绑定集的作用是让模型明确知道本会话绑定了哪几台机器
 * （系统提示逐个介绍 label），并在多区时把工具的 workspace 参数必填化，
 * 避免模型默认落到主区却以为在操作另一台。
 */
fun boundWorkspaceIds(
    mainWorkspaceId: Uuid?,
    assistantExtraIds: Set<Uuid>,
    conversationExtraIds: Set<Uuid> = emptySet(),
): List<Uuid> = buildList {
    mainWorkspaceId?.let { add(it) }
    (assistantExtraIds + conversationExtraIds).forEach { id ->
        if (id != mainWorkspaceId && id !in this) add(id)
    }
}

/** 助手视角的绑定集（无会话覆盖时）。 */
fun Assistant.boundWorkspaceIds(conversationExtraIds: Set<Uuid> = emptySet()): List<Uuid> =
    boundWorkspaceIds(workspaceId, extraWorkspaceIds, conversationExtraIds)
