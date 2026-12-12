package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceStorageArea

internal const val VAULT_EXPORT_FILE_MODE = "600"
internal const val VAULT_EXPORT_TARGET_NAME_ARG = "_approval_workspace_name"
internal const val VAULT_EXPORT_TARGET_PATH_ARG = "_approval_absolute_path"

internal data class VaultExportDestination(
    val target: VaultWorkspaceTarget,
    val path: String,
)

/** Resolve the workspace and canonical absolute path without reading or decrypting any credentials. */
internal suspend fun prepareVaultExportApprovalInput(
    wsRepository: WorkspaceRepository,
    input: JsonElement,
    relativePath: String,
): ToolApprovalPreparation {
    val params = input.jsonObjectOrNull ?: JsonObject(emptyMap())
    val destination = resolveVaultExportDestinationInternal(wsRepository, params, relativePath)
        .getOrElse { return ToolApprovalPreparation.Failed(listOf(UIMessagePart.Text("❌ ${it.message ?: "Cannot resolve export target"}"))) }
    val suppliedPath = params[VAULT_EXPORT_TARGET_PATH_ARG]?.let { (it as? JsonPrimitive)?.contentOrNull }
    if (suppliedPath != null && suppliedPath != destination.path) {
        return ToolApprovalPreparation.Failed(
            listOf(UIMessagePart.Text("❌ Export target changed; request approval again.")),
        )
    }
    val prepared = buildJsonObject {
        params.forEach { (key, value) -> put(key, value) }
        put("workspace", destination.target.id)
        put(VAULT_EXPORT_TARGET_NAME_ARG, destination.target.name)
        put(VAULT_EXPORT_TARGET_PATH_ARG, destination.path)
    }
    return ToolApprovalPreparation.Prepared(prepared)
}

/** Resolve and re-check the exact target persisted on the approved tool message. */
internal suspend fun resolveVaultExportDestination(
    wsRepository: WorkspaceRepository,
    params: JsonObject,
    relativePath: String,
): Result<VaultExportDestination> {
    val destination = resolveVaultExportDestinationInternal(wsRepository, params, relativePath)
    if (destination.isFailure) return destination
    val expectedPath = params[VAULT_EXPORT_TARGET_PATH_ARG]?.let { (it as? JsonPrimitive)?.contentOrNull }
        ?: return Result.failure(IllegalStateException("Missing approved export path; request approval again."))
    if (expectedPath != destination.getOrThrow().path) {
        return Result.failure(IllegalStateException("Export target changed after approval; request approval again."))
    }
    return destination
}

private suspend fun resolveVaultExportDestinationInternal(
    wsRepository: WorkspaceRepository,
    params: JsonObject,
    relativePath: String,
): Result<VaultExportDestination> {
    val target = resolveVaultWorkspace(wsRepository, params.optString("workspace")).getOrElse {
        return Result.failure(it)
    }
    remoteTargetNeedsConfirm(target, params.optBoolean("confirm") ?: false)?.let {
        return Result.failure(IllegalStateException(it))
    }
    val layout = wsRepository.layout(target.id)
        ?: return Result.failure(IllegalStateException("Workspace unavailable: ${target.name}"))
    return Result.success(
        VaultExportDestination(
            target = target,
            path = layout.absolutePath(WorkspaceStorageArea.FILES, relativePath),
        ),
    )
}

/** Keep the 0600 policy at one testable boundary used by both plaintext export tools. */
internal suspend fun writeVaultExportFile(
    workspaceId: String,
    absolutePath: String,
    content: String,
    writeAbsoluteText: suspend (String, String, String, Boolean, String) -> Unit,
) {
    writeAbsoluteText(workspaceId, absolutePath, content, true, VAULT_EXPORT_FILE_MODE)
}
