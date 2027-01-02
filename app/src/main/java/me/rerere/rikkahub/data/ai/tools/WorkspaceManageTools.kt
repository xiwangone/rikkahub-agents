package me.rerere.rikkahub.data.ai.tools

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.common.http.optStringList
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshWorkspaceDraft
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.vault.VAULT_REF_PREFIX
import me.rerere.workspace.sandbox.SandboxConfig
import me.rerere.workspace.sandbox.SandboxProviderType
import me.rerere.workspace.ssh.SshAuthType

/**
 * 远程工作区（SSH）与云沙箱的新建/编辑/删除工具面。
 *
 * 此前助手只能用 workspace_list 看、workspace_shell 用，新建与改配置全靠
 * 用户进设置页手填。这里照 save_ssh_host 的部分编辑模式补齐：给 workspace
 * （label 或 id）即编辑、省略的字段沿用已存值；不给即新建。
 *
 * 凭据红线：参数里只接受 `$$凭证名` 引用，明文一律拒绝（不进参数、不回显）；
 * 没入凭证库的凭据先由用户在凭证库建条目，再用引用指向它。编辑时省略
 * 引用字段表示沿用已存引用。三个工具都在 ToolApprovalDefaults 的逐次确认
 * 集合里（与 save_ssh_host 同口径：它们决定凭据发往何处）。
 */

private fun err(message: String, hint: String): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        ToolErrors.envelopeFor(error = "invalid_argument", message = message, hint = hint).toString(),
    ),
)

private fun ok(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject(block).toString()))

/** 引用字段校验：只接受 `$$NAME`；明文拒绝并说明先入凭证库。空串表示清除/沿用由调用方定。 */
internal fun requireVaultRef(value: String?, field: String): String? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    require(text.startsWith(VAULT_REF_PREFIX) && text.length > VAULT_REF_PREFIX.length) {
        "$field must be a vault reference (\$\$NAME), not a plaintext secret; " +
            "create the credential in the vault first, then reference it"
    }
    return text
}

/**
 * 由工具参数 + 已存配置拼 SSH 工作区草稿（部分编辑）。
 * 新建时 name/host/username/remote_dir 必填；编辑时省略沿用。
 */
internal fun sshWorkspaceDraftFromParams(
    p: JsonObject,
    existingName: String?,
    existing: SshWorkspaceSettings?,
): SshWorkspaceDraft {
    val name = requiredText(p, "name", existingName)
    val host = requiredText(p, "host", existing?.host)
    val username = requiredText(p, "username", existing?.username)
    val remoteDir = requiredText(p, "remote_dir", existing?.remoteDir)
    val authType = parseAuthType(p, existing)
    val platform = parsePlatform(p, existing)
    // 引用字段：给了就校验形态；省略传空串，仓储层沿用已存引用。
    val passwordRef = requireVaultRef(p.optString("password_ref"), "password_ref") ?: ""
    val privateKeyRef = requireVaultRef(p.optString("private_key_ref"), "private_key_ref") ?: ""
    val passphraseRef = requireVaultRef(p.optString("passphrase_ref"), "passphrase_ref") ?: ""
    val jumpHost = when {
        "jump_host" !in p -> existing?.jumpHost ?: ""
        else -> p.optString("jump_host")?.trim() ?: ""
    }
    val fallbackTexts = p.optStringList("fallback_addresses")
        ?: existing?.fallbackAddresses?.map { it.displayAddress(existing.port) }
        ?: emptyList()
    return SshWorkspaceDraft(
        name = name,
        host = host,
        port = p.optInt("port") ?: existing?.port ?: 22,
        username = username,
        authType = authType,
        passwordRef = passwordRef,
        privateKeyRef = privateKeyRef,
        passphraseRef = passphraseRef,
        remoteDir = remoteDir,
        platform = platform,
        // 主机密钥信任沿用已存值：改地址不等于换机器，信任重置走专门入口。
        hostKey = existing?.hostKey,
        jumpHost = jumpHost,
        jumpHostKey = existing?.jumpHostKey,
        fallbackAddressTexts = fallbackTexts,
    )
}

private fun sshDraftFromSettings(name: String, s: SshWorkspaceSettings): SshWorkspaceDraft =
    SshWorkspaceDraft(
        name = name,
        host = s.host,
        port = s.port,
        username = s.username,
        authType = s.authType,
        passwordRef = s.passwordRef ?: "",
        privateKeyRef = s.privateKeyRef ?: "",
        passphraseRef = s.passphraseRef ?: "",
        remoteDir = s.remoteDir,
        platform = s.platform,
        hostKey = s.hostKey,
        jumpHost = s.jumpHost ?: "",
        jumpHostKey = s.jumpHostKey,
        fallbackAddressTexts = s.fallbackAddresses.map { it.displayAddress(s.port) },
    )

private fun requiredText(p: JsonObject, key: String, existing: String?): String =
    p.optString(key)?.trim()?.takeIf { it.isNotEmpty() } ?: existing
        ?: throw IllegalArgumentException("$key is required for a new remote workspace")

private fun parseAuthType(p: JsonObject, existing: SshWorkspaceSettings?): SshAuthType =
    when (val raw = p.optString("auth_type")?.trim()?.lowercase()) {
        null, "" -> existing?.authType ?: SshAuthType.PRIVATE_KEY
        "password" -> SshAuthType.PASSWORD
        "private_key" -> SshAuthType.PRIVATE_KEY
        "none" -> SshAuthType.NONE
        else -> throw IllegalArgumentException("auth_type must be password, private_key or none: $raw")
    }

private fun parsePlatform(p: JsonObject, existing: SshWorkspaceSettings?): SshPlatform =
    when (val raw = p.optString("platform")?.trim()?.lowercase()) {
        null, "" -> existing?.platform ?: SshPlatform.AUTO
        "auto" -> SshPlatform.AUTO
        "linux" -> SshPlatform.LINUX
        "windows" -> SshPlatform.WINDOWS
        else -> throw IllegalArgumentException("platform must be auto, linux or windows: $raw")
    }

private fun parseProviderType(p: JsonObject, existing: SandboxConfig?): SandboxProviderType =
    when (val raw = p.optString("provider_type")?.trim()?.lowercase()) {
        null, "" -> existing?.providerType
            ?: throw IllegalArgumentException("provider_type is required (e2b, qwen, custom or self_hosted)")
        "e2b" -> SandboxProviderType.E2B
        "qwen" -> SandboxProviderType.QWEN
        "custom" -> SandboxProviderType.CUSTOM
        "self_hosted" -> SandboxProviderType.SELF_HOSTED
        else -> throw IllegalArgumentException("provider_type must be e2b, qwen, custom or self_hosted: $raw")
    }

/**
 * 由工具参数 + 已存配置拼沙箱配置（部分编辑）。
 * 新建云档须 provider_type + api_key_ref（CUSTOM 还须 endpoint，QWEN 还须 template，
 * 由 SandboxConfig 自身校验兜底）；编辑时 provider_type 不可改（换档等于换服务，
 * 新建一个再删旧的），省略字段沿用。
 */
internal fun sandboxConfigFromParams(
    p: JsonObject,
    existing: SandboxConfig?,
): SandboxConfig {
    val provider = parseProviderType(p, existing)
    require(existing == null || provider == existing.providerType) {
        "provider_type cannot be changed on an existing sandbox; create a new workspace instead"
    }
    fun textField(key: String, current: String?): String? = when {
        key !in p -> current
        else -> p.optString(key)?.trim()?.takeIf { it.isNotEmpty() }
    }
    val declaredPorts = (p["declared_ports"] as? JsonArray)?.map { element ->
        (element as? JsonPrimitive)?.intOrNull
            ?: throw IllegalArgumentException("declared_ports must be an array of integers")
    } ?: existing?.declaredPorts ?: emptyList()
    return SandboxConfig(
        providerType = provider,
        endpoint = textField("endpoint", existing?.endpoint),
        template = textField("template", existing?.template),
        idleTimeoutSeconds = p.optInt("idle_timeout_seconds")
            ?: existing?.idleTimeoutSeconds ?: SandboxConfig.DEFAULT_IDLE_TIMEOUT_SECONDS,
        // 公网开关走仓储的专门入口（云档已有会话须确认重置），这里沿用现值不直接改。
        allowPublicTraffic = existing?.allowPublicTraffic ?: false,
        apiKeyRef = requireVaultRef(p.optString("api_key_ref"), "api_key_ref") ?: existing?.apiKeyRef,
        credentialInjectionAllowed = p.optBoolean("credential_injection_allowed")
            ?: existing?.credentialInjectionAllowed ?: false,
        publicHostBase = textField("public_host_base", existing?.publicHostBase),
        declaredPorts = declaredPorts,
    )
}

private suspend fun resolveTarget(
    repo: WorkspaceRepository,
    p: JsonObject,
    excludedIds: Set<String>,
): WorkspaceEntity? {
    val requested = p.optString("workspace")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val id = repo.resolveWorkspaceId(requested)
        ?: throw IllegalArgumentException(
            "Unknown workspace: $requested (use a label or id from workspace_list; known: ${repo.describeWorkspaces()})",
        )
    require(id !in excludedIds) { "Workspace is excluded for this assistant: $requested" }
    return repo.getById(id)
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putWorkspaceFields(w: WorkspaceEntity) {
    put("label", w.label())
    put("id", w.id)
    put("name", w.name)
    put("type", w.typeLabel())
}

/** Shared argument/state/IO error mapping for the workspace manage tools. */
private suspend fun workspaceManageResult(
    hint: String,
    block: suspend () -> List<UIMessagePart>,
): List<UIMessagePart> = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: IllegalArgumentException) {
    err(e.message ?: "invalid argument", hint)
} catch (e: IllegalStateException) {
    err(e.message ?: "invalid state", hint)
} catch (e: IOException) {
    err(e.message ?: "io failure", hint)
}

private suspend fun executeSaveRemoteWorkspace(
    repo: WorkspaceRepository,
    excludedIds: Set<String>,
    conversationId: kotlin.uuid.Uuid?,
    p: JsonObject,
): List<UIMessagePart> = workspaceManageResult(
    "Check workspace_list for current values, fix the arguments and retry. " +
        "Credential fields take \$\$NAME vault references only.",
) {
    val target = resolveTarget(repo, p, excludedIds)
    requireSshEditableTarget(target)
    val previousSsh = target?.sshSettings()
    val previousName = target?.name
    val draft = sshWorkspaceDraftFromParams(p, previousName, previousSsh)
    val saved = repo.saveSsh(target?.id, draft)
    recordRemoteWorkspaceUndo(repo, target, previousSsh, previousName, saved, conversationId)
    remoteWorkspaceSavedOk(saved)
}

private fun requireSshEditableTarget(target: WorkspaceEntity?) {
    val isSelfHostedSandbox = target?.isSandbox() == true &&
        runCatching { target.sandboxSettings().providerType == SandboxProviderType.SELF_HOSTED }
            .getOrDefault(false)
    require(target == null || target.isSsh() || isSelfHostedSandbox) {
        "Not an SSH workspace: ${target?.label()} (local and cloud sandbox workspaces are not edited here)"
    }
}

private fun recordRemoteWorkspaceUndo(
    repo: WorkspaceRepository,
    target: WorkspaceEntity?,
    previousSsh: SshWorkspaceSettings?,
    previousName: String?,
    saved: WorkspaceEntity,
    conversationId: kotlin.uuid.Uuid?,
) {
    if (target != null && (previousSsh == null || previousName == null)) return
    ConfigUndoStore.record(
        "save_remote_workspace: ${saved.name}",
        conversationId,
        canUndo = { repo.getById(saved.id) == saved },
    ) {
        if (repo.getById(saved.id) != saved) throw ConfigUndoConflictException()
        if (target != null && previousSsh != null && previousName != null) {
            repo.saveSsh(target.id, sshDraftFromSettings(previousName, previousSsh))
        } else if (target == null) {
            repo.delete(saved.id)
        }
    }
}

private fun remoteWorkspaceSavedOk(saved: WorkspaceEntity): List<UIMessagePart> = ok {
    put("success", true)
    putWorkspaceFields(saved)
    saved.sshSettings()?.let { s ->
        put("host", s.host)
        put("port", s.port)
        put("username", s.username)
        put("remoteDir", s.remoteDir)
        put("fallbackAddresses", buildJsonArray {
            s.fallbackAddresses.forEach { add(JsonPrimitive(it.displayAddress(s.port))) }
        })
    }
    put("connectivityChecked", false)
    put("note", "Connectivity is not tested while saving; verify with workspace_shell on the returned label.")
}

private suspend fun executeSaveSandboxWorkspace(
    repo: WorkspaceRepository,
    excludedIds: Set<String>,
    conversationId: kotlin.uuid.Uuid?,
    p: JsonObject,
): List<UIMessagePart> = workspaceManageResult(
    "Check workspace_list for current values, fix the arguments and retry. " +
        "api_key_ref takes a \$\$NAME vault reference only.",
) {
    val target = resolveTarget(repo, p, excludedIds)
    if (target == null) {
        val created = createSandboxFromParams(repo, p, excludedIds)
        ConfigUndoStore.record(
            "save_sandbox_workspace: ${created.name}",
            conversationId,
            canUndo = { repo.getById(created.id) == created },
        ) {
            if (repo.getById(created.id) != created) throw ConfigUndoConflictException()
            repo.delete(created.id)
        }
        sandboxWorkspaceSavedOk(created)
    } else {
        editSandboxWorkspace(repo, p, target, conversationId)
    }
}

private suspend fun editSandboxWorkspace(
    repo: WorkspaceRepository,
    p: JsonObject,
    target: WorkspaceEntity,
    conversationId: kotlin.uuid.Uuid?,
): List<UIMessagePart> {
    require(target.isSandbox()) { "Not a sandbox workspace: ${target.label()}" }
    val previousConfig = target.sandboxSettings()
    val previousName = target.name
    val config = sandboxConfigFromParams(p, previousConfig)
    var current = repo.updateSandboxConfig(target.id, config)
    current = renameSandboxIfRequested(repo, p, current)
    applySandboxPublicTrafficIfRequested(
        repo, p, target, current, previousConfig, previousName, conversationId,
    )?.let { return it }
    if (current != target) {
        recordSandboxUndo(repo, target, previousConfig, previousName, current, conversationId)
    }
    return sandboxWorkspaceSavedOk(current)
}

private suspend fun renameSandboxIfRequested(
    repo: WorkspaceRepository,
    p: JsonObject,
    current: WorkspaceEntity,
): WorkspaceEntity {
    val newName = p.optString("name")?.trim()?.takeIf { it.isNotEmpty() && it != current.name }
        ?: return current
    repo.rename(current.id, newName)
    return repo.getById(current.id) ?: current
}

/** Public-traffic toggle result when requested; null when the argument is absent. */
private suspend fun applySandboxPublicTrafficIfRequested(
    repo: WorkspaceRepository,
    p: JsonObject,
    target: WorkspaceEntity,
    currentBefore: WorkspaceEntity,
    previousConfig: SandboxConfig,
    previousName: String,
    conversationId: kotlin.uuid.Uuid?,
): List<UIMessagePart>? {
    val allowed = p.optBoolean("allow_public_traffic") ?: return null
    val result = repo.setSandboxPublicTraffic(
        currentBefore.id,
        allowed,
        resetConfirmed = p.optBoolean("reset_confirmed") == true,
    )
    val current = repo.getById(currentBefore.id) ?: currentBefore
    if (current != target) {
        recordSandboxUndo(repo, target, previousConfig, previousName, current, conversationId)
    }
    return ok {
        put("success", true)
        putWorkspaceFields(current)
        put("publicTrafficChange", result.name)
        if (result.name == "REQUIRES_RESET") {
            put("note", "Public traffic unchanged: live cloud session would be discarded; retry with reset_confirmed=true to proceed")
        }
    }
}

private fun recordSandboxUndo(
    repo: WorkspaceRepository,
    target: WorkspaceEntity,
    previousConfig: SandboxConfig,
    previousName: String,
    expected: WorkspaceEntity,
    conversationId: kotlin.uuid.Uuid?,
) {
    ConfigUndoStore.record(
        "save_sandbox_workspace: ${expected.name}",
        conversationId,
        canUndo = { repo.getById(target.id) == expected },
    ) {
        if (repo.getById(target.id) != expected) throw ConfigUndoConflictException()
        repo.updateSandboxConfig(target.id, previousConfig)
        if (expected.name != previousName) repo.rename(target.id, previousName)
    }
}

private fun sandboxWorkspaceSavedOk(saved: WorkspaceEntity): List<UIMessagePart> = ok {
    put("success", true)
    putWorkspaceFields(saved)
    runCatching { saved.sandboxSettings() }.getOrNull()?.let { c ->
        put("sandboxProvider", c.providerType.name)
        put("allowPublicTraffic", c.allowPublicTraffic)
        put("declaredPorts", buildJsonArray { c.declaredPorts.sorted().forEach { add(JsonPrimitive(it)) } })
    }
}

private suspend fun executeDeleteWorkspace(
    repo: WorkspaceRepository,
    excludedIds: Set<String>,
    p: JsonObject,
): List<UIMessagePart> = workspaceManageResult(
    "Check workspace_list and retry; for a stuck sandbox session, " +
        "retry with force=true only if the user agrees.",
) {
    val target = resolveTarget(repo, p, excludedIds)
        ?: throw IllegalArgumentException("workspace is required")
    val deleted = repo.delete(target.id, force = p.optBoolean("force") == true)
    ok {
        put("success", deleted)
        put("label", target.label())
        if (!deleted) put("note", "Workspace was not deleted (already gone or termination refused)")
    }
}

fun createWorkspaceManageTools(
    repo: WorkspaceRepository,
    excludedIds: Set<String> = emptySet(),
    conversationId: kotlin.uuid.Uuid? = null,
): List<Tool> = listOf(
    saveRemoteWorkspaceTool(repo, excludedIds, conversationId),
    saveSandboxWorkspaceTool(repo, excludedIds, conversationId),
    deleteWorkspaceTool(repo, excludedIds),
)
private fun saveRemoteWorkspaceTool(
    repo: WorkspaceRepository,
    excludedIds: Set<String>,
    conversationId: kotlin.uuid.Uuid?,
): Tool = Tool(
    name = "save_remote_workspace",
    description = "Create or edit an SSH remote workspace. Omit 'workspace' to create (name, host, username, remote_dir required); " +
        "pass 'workspace' (label or id from workspace_list) to edit in place — omitted fields keep stored values, " +
        "so one aspect (e.g. remote_dir, fallback_addresses, or a credential reference) can change alone. " +
        "Credentials are vault references only: password_ref / private_key_ref / passphrase_ref take '\$\$NAME' " +
        "(create the entry in the credential vault first); plaintext secrets are rejected and never echoed. " +
        "fallback_addresses replaces the alternate dial list when present (empty clears). " +
        "After saving, verify with workspace_shell on the returned label (saving does not test the connection).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("workspace", strProp("Existing workspace label or id to edit; omit to create"))
                put("name", strProp("Workspace name (required when creating; on edit renames)"))
                put("host", strProp("Hostname or IP"))
                put("port", intProp("SSH port, default 22"))
                put("username", strProp("SSH username"))
                put("remote_dir", strProp("Absolute remote working directory"))
                put("auth_type", strProp("password, private_key or none"))
                put("password_ref", strProp("Vault reference \$\$NAME holding the password"))
                put("private_key_ref", strProp("Vault reference \$\$NAME holding the private key"))
                put("passphrase_ref", strProp("Vault reference \$\$NAME holding the key passphrase"))
                put("jump_host", strProp("Saved SSH host name used as jump host; empty clears"))
                put("platform", strProp("auto, linux or windows"))
                put("fallback_addresses", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Alternate dial addresses for the same machine ('host', 'host:port', '[ipv6]:port'), at most 5; present replaces, omitted keeps")
                })
            },
            required = emptyList(),
        )
    },
    // 逐次确认：决定凭据发往何处，与 save_ssh_host 同口径；装配出口另有统一包装兜底。
    needsApproval = { true },
    execute = { input ->
        executeSaveRemoteWorkspace(repo, excludedIds, conversationId, input.jsonObjectOrNull ?: JsonObject(emptyMap()))
    },
)

private fun saveSandboxWorkspaceTool(
    repo: WorkspaceRepository,
    excludedIds: Set<String>,
    conversationId: kotlin.uuid.Uuid?,
): Tool = Tool(
    name = "save_sandbox_workspace",
    description = "Create or edit a sandbox workspace. Omit 'workspace' to create: cloud tiers (provider_type e2b/qwen/custom) " +
        "need api_key_ref as a '\$\$NAME' vault reference (custom also endpoint, qwen also template); self_hosted needs " +
        "source_workspace (label or id of an existing SSH workspace whose connection becomes the host). " +
        "Pass 'workspace' to edit in place — omitted fields keep stored values; provider_type cannot change. " +
        "allow_public_traffic toggles public port access (cloud tier with a live session needs reset_confirmed=true, " +
        "which discards session files). Plaintext API keys are rejected and never echoed. " +
        "Sessions are created on first use; verify with workspace_shell on the returned label.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("workspace", strProp("Existing sandbox workspace label or id to edit; omit to create"))
                put("name", strProp("Workspace name (required when creating; on edit renames)"))
                put("provider_type", strProp("e2b, qwen, custom or self_hosted"))
                put("source_workspace", strProp("Self-hosted only: SSH workspace label or id used as host"))
                put("endpoint", strProp("Control-plane endpoint (custom tier; https, or http on loopback/private)"))
                put("template", strProp("Template/image name"))
                put("api_key_ref", strProp("Vault reference \$\$NAME holding the sandbox API key"))
                put("idle_timeout_seconds", intProp("Idle seconds before the session pauses; 0 disables"))
                put("allow_public_traffic", boolProp("Allow public access to declared ports"))
                put("reset_confirmed", boolProp("Confirm discarding the live cloud session when toggling public traffic"))
                put("credential_injection_allowed", boolProp("Allow vault values to be injected into sandbox commands (still approval-gated per use)"))
                put("public_host_base", strProp("Self-hosted public host suffix for port links; empty clears"))
                put("declared_ports", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "integer") })
                    put("description", "Declared port mappings; present replaces, omitted keeps")
                })
            },
            required = emptyList(),
        )
    },
    // 逐次确认：决定凭据发往何处，与 save_ssh_host 同口径；装配出口另有统一包装兜底。
    needsApproval = { true },
    execute = { input ->
        executeSaveSandboxWorkspace(repo, excludedIds, conversationId, input.jsonObjectOrNull ?: JsonObject(emptyMap()))
    },
)

private suspend fun createSandboxFromParams(
    repo: WorkspaceRepository,
    p: JsonObject,
    excludedIds: Set<String>,
): WorkspaceEntity {
    val name = p.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw IllegalArgumentException("name is required for a new sandbox workspace")
    val config = sandboxConfigFromParams(p, null)
    if (config.providerType != SandboxProviderType.SELF_HOSTED) {
        return repo.createSandboxCloud(name, config)
    }
    val sourceRequested = p.optString("source_workspace")?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw IllegalArgumentException("source_workspace is required for self_hosted")
    val sourceId = repo.resolveWorkspaceId(sourceRequested)
        ?: throw IllegalArgumentException("Unknown source workspace: $sourceRequested")
    require(sourceId !in excludedIds) { "Source workspace is excluded for this assistant" }
    return repo.createSandboxSelfHosted(name, sourceId, config)
}

private fun deleteWorkspaceTool(repo: WorkspaceRepository, excludedIds: Set<String>): Tool = Tool(
    name = "delete_workspace",
    description = "Delete a workspace (local, SSH remote or sandbox) by label or id from workspace_list. " +
        "Sandbox sessions are terminated first; if termination fails the delete is refused unless force=true. " +
        "Local workspace files are removed with the record. This is irreversible.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("workspace", strProp("Workspace label or id to delete"))
                put("force", boolProp("Delete even if sandbox session termination fails"))
            },
            required = listOf("workspace"),
        )
    },
    // 逐次确认：决定凭据发往何处，与 save_ssh_host 同口径；装配出口另有统一包装兜底。
    needsApproval = { true },
    execute = { input ->
        executeDeleteWorkspace(repo, excludedIds, input.jsonObjectOrNull ?: JsonObject(emptyMap()))
    },
)

/** workspace_list 的 SSH 编辑面读摘要：连接参数与引用名（只回引用名不回值）。 */
internal fun kotlinx.serialization.json.JsonObjectBuilder.putSshListFields(
    workspace: me.rerere.rikkahub.data.db.entity.WorkspaceEntity,
) {
    val s = workspace.sshSettings() ?: return
    put("sshHost", s.host)
    put("sshPort", s.port)
    put("sshUsername", s.username)
    put("remoteDir", s.remoteDir)
    put("authType", s.authType.name.lowercase())
    s.passwordRef?.let { put("passwordRef", it) }
    s.privateKeyRef?.let { put("privateKeyRef", it) }
    s.passphraseRef?.let { put("passphraseRef", it) }
    s.jumpHost?.let { put("jumpHost", it) }
    put("fallbackAddresses", buildJsonArray {
        s.fallbackAddresses.forEach { add(JsonPrimitive(it.displayAddress(s.port))) }
    })
}

private fun strProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun intProp(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

private fun boolProp(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}
