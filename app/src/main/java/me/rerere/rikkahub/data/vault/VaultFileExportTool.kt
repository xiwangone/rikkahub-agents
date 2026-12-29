package me.rerere.rikkahub.data.vault

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.java.KoinJavaComponent.getKoin

/**
 * 文件型凭证注入工具（`vault_export_file` / `vault_delete_file_export`）。
 *
 * 与 `vault_export_env` 同一安全口径：需有效 Vault 会话授权 + 调用审批，落点经
 * 审批准备阶段解析并钉死（工作区 + 绝对路径），文件权限 600。返回值只含路径与
 * 元信息，不含文件内容。用完必须调 `vault_delete_file_export` 删除临时文件；
 * 删除失败显式回报，不静默。
 */

/** 导出文件名净化：只取 basename，空白回退占位名。 */
internal fun vaultFileExportSafeName(fileName: String): String =
    fileName.substringAfterLast('/').substringAfterLast('\\').trim()
        .ifBlank { "credential-file" }

/**
 * 注入落点相对路径（文件区内）：tmp/vault-files/<导出ID>/<原文件名>。
 * 每次导出分配独立 ID 目录、目录内保留原 basename：同名文件（如两份
 * kubeconfig 都叫 config）先后导出互不覆盖，按各自返回路径清理也互不影响。
 */
internal fun vaultFileExportRelativePath(
    fileName: String,
    exportId: String = java.util.UUID.randomUUID().toString(),
): String = "tmp/vault-files/$exportId/${vaultFileExportSafeName(fileName)}"

private val VAULT_EXPORT_ID = Regex(
    "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
)

/**
 * 删除目标校验：只允许删注入目录下的单个导出文件——新形态
 * tmp/vault-files/<导出ID>/<文件>，或旧形态 tmp/vault-files/<文件>
 * （存量导出仍须可删）。任意子目录名不放行。
 */
internal fun isVaultFileExportRelativePath(path: String): Boolean {
    val normalized = path.trim().trimStart('/')
    if (!normalized.startsWith("tmp/vault-files/")) return false
    val segments = normalized.removePrefix("tmp/vault-files/").split('/')
    fun isFileSegment(segment: String): Boolean =
        segment.isNotBlank() && !segment.contains('\\') && segment != "." && segment != ".."
    return when (segments.size) {
        1 -> isFileSegment(segments[0])
        2 -> VAULT_EXPORT_ID.matches(segments[0]) && isFileSegment(segments[1])
        else -> false
    }
}

/**
 * 从审批钉死的绝对路径回收相对路径：导出 ID 在审批准备阶段生成并随
 * 批准路径持久化，执行与重复准备都复用同一 ID，不重新生成。路径形态
 * 不符或 basename 与当前凭证建议名不一致（元数据在审批后被改）返回
 * null，调用方明确要求重新审批。
 */
internal fun vaultFileExportRelativePathFromApprovedPath(
    approvedPath: String?,
    fileName: String,
): String? {
    val path = approvedPath?.trim()?.replace('\\', '/') ?: return null
    val marker = "/tmp/vault-files/"
    val index = path.lastIndexOf(marker)
    val relative = when {
        index >= 0 -> "tmp/vault-files/" + path.substring(index + marker.length)
        path.startsWith("tmp/vault-files/") -> path
        else -> return null
    }
    if (!isVaultFileExportRelativePath(relative)) return null
    if (relative.substringAfterLast('/') != vaultFileExportSafeName(fileName)) return null
    return relative
}

/**
 * Pre-delete symlink check for the export file and its sidecars: every path
 * segment that exists must be a real directory (or the file itself), never a
 * symlink, so a planted link under tmp/vault-files cannot redirect the
 * delete outside that directory. Missing segments are fine (already gone).
 *
 * Boundary: this is a pre-check, not an atomic no-follow delete — a path
 * swapped between check and delete (TOCTOU) is not covered, because the
 * workspace backends expose no restricted-root atomic delete. The check
 * still removes the standing-symlink case, which needs no race to exploit.
 */
internal suspend fun isVaultFileExportDeletePathSafe(
    relativePath: String,
    listDirectory: suspend (String) -> List<WorkspaceFileEntry>,
): Boolean {
    if (!isVaultFileExportRelativePath(relativePath)) return false
    val basePath = relativePath.trim().trimStart('/')
    val listings = mutableMapOf<String, List<WorkspaceFileEntry>>()
    for (target in listOf(basePath, "$basePath.env", "$basePath.md")) {
        val segments = target.split('/')
        var parent = ""
        for ((index, segment) in segments.withIndex()) {
            val entries = listings.getOrPut(parent) { listDirectory(parent) }
            val entry = entries.firstOrNull { it.name == segment } ?: break
            if (entry.isSymlink) return false
            if (index < segments.lastIndex && !entry.isDirectory) return false
            parent = if (parent.isEmpty()) segment else "$parent/$segment"
        }
    }
    return true
}

fun vaultExportFileTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_export_file",
    description =
        "Inject a file credential (certificate / private-key file / kubeconfig / cloud credentials JSON / PKCS#12) " +
            "from the vault into the workspace as a temporary file with mode 600, so sandbox tools can use it " +
            "(e.g. kubectl --kubeconfig, curl --cert). Requires an active vault authorization and call approval. " +
            "The return value contains only the path and metadata, never the file content. " +
            "After use you MUST delete the temporary file with vault_delete_file_export.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "File credential name in the vault (type file-credential)")
                })
                put("env_name", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Environment variable name pointing at the temporary file " +
                            "(default by kind: KUBECONFIG / GOOGLE_APPLICATION_CREDENTIALS / SSL_CERT_FILE / ...). " +
                            "Also written to a <file>.env sidecar next to the file.",
                    )
                })
                put("workspace", buildJsonObject {
                    put("type", "string")
                    put("description", "Target workspace label (name#id-prefix, from workspace_list) or full id; a plain name is not accepted; default = first local workspace")
                })
                put("confirm", buildJsonObject {
                    put("type", "boolean")
                    put(
                        "description",
                        "Set true to confirm a remote (SSH) workspace as the destination for a plaintext credential file. " +
                            "Required when workspace names an SSH workspace; ignored for local workspaces.",
                    )
                })
            },
            required = listOf("name"),
        )
    },
    needsApproval = { true },
    prepareForApproval = { input ->
        val wsRepository =
            runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
        if (wsRepository == null) {
            ToolApprovalPreparation.Failed(listOf(UIMessagePart.Text("❌ Workspace unavailable")))
        } else {
            // 审批落点文件名取决于凭证元数据；准备阶段只读元数据（不解密），
            // 名字查不到时用占位名，执行阶段再明确报错。
            val params = input.jsonObjectOrNull ?: JsonObject(emptyMap())
            val name = params.optString("name").orEmpty()
            val entry = runCatching { repository.getByName(name) }.getOrNull()
            val fileName = entry?.let {
                VaultFileExportFormat.suggestedFileName(it.name, CredentialMeta.decode(it.metaJson))
            } ?: "credential-file"
            // 重复准备（审批恢复）时复用已钉死路径里的导出 ID，
            // 否则新 ID 会让落点与已批准路径不一致而误报目标已变更。
            val approvedPath = params[VAULT_EXPORT_TARGET_PATH_ARG]
                ?.let { (it as? JsonPrimitive)?.contentOrNull }
            val relativePath = vaultFileExportRelativePathFromApprovedPath(approvedPath, fileName)
                ?: vaultFileExportRelativePath(fileName)
            prepareVaultExportApprovalInput(wsRepository, input, relativePath)
        }
    },
    execute = { params ->
        runVaultExportFile(context, repository, params.jsonObjectOrNull ?: JsonObject(emptyMap()))
    },
)

private suspend fun runVaultExportFile(
    context: android.content.Context,
    repository: CredentialVaultRepository,
    o: JsonObject,
): List<UIMessagePart> {
    val fail: (String) -> List<UIMessagePart> = { msg ->
        ToolErrors.partsFor(ToolErrors.classifyMessage(msg), msg)
    }
    val name = o.optString("name")?.trim().orEmpty()
    if (name.isEmpty()) return fail("Missing credential name")
    val sessionManager = VaultSessionManager(context)
    if (!sessionManager.hasActiveAuthorization()) {
        return fail(
            "Not authorized: complete Vault authorization first (next to the session input box, " +
                "30 minutes or always valid), then call this tool",
        )
    }
    val resolver = CredentialResolver(
        repository,
        isAuthorized = { n -> sessionManager.hasActiveAuthorization(n) },
        biometricGate = vaultBiometricGate(context),
    )
    val granted = when (
        val r = resolver.resolve(name, CredentialPurpose.FILE_EXPORT, caller = "ai-tool")
    ) {
        is CredentialResolution.Granted -> r
        else -> return fail(r.message)
    }
    val entry = granted.entry
    if (entry.type != CredentialType.FILE) {
        return fail(
            "Credential $name is not a file credential (type=${entry.type.ifBlank { "unclassified" }}); " +
                "use vault_export_env for text credentials",
        )
    }
    val bytes = VaultFileCredential.decodeValue(granted.value)
        ?: return fail("File credential $name content is corrupted (cannot decode); re-import the file")
    val meta = CredentialMeta.decode(entry.metaJson)
    val fileName = VaultFileExportFormat.suggestedFileName(entry.name, meta)
    // 导出 ID 已在审批准备阶段生成并钉死在批准路径里；执行阶段只回收，
    // 不新生成，保证落点与审批展示一致且每次导出目录独立。
    val approvedPath = o[VAULT_EXPORT_TARGET_PATH_ARG]
        ?.let { (it as? JsonPrimitive)?.contentOrNull }
    val relativePath = vaultFileExportRelativePathFromApprovedPath(approvedPath, fileName)
        ?: return fail("Missing approved export path; request approval again")
    val envName = VaultFileExportFormat.envVarName(
        VaultFileExportFormat.kindOf(meta),
        o.optString("env_name"),
    ) ?: return fail("Invalid env_name (letters, digits and underscore, not starting with a digit)")

    val wsRepository =
        runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
            ?: return fail("Workspace unavailable")
    val destination = resolveVaultExportDestination(wsRepository, o, relativePath)
        .getOrElse { return fail(it.message ?: "Cannot resolve target workspace") }
    val writeResult = runCatching {
        wsRepository.writeAbsoluteBytes(
            destination.target.id,
            destination.path,
            bytes,
            overwrite = true,
            mode = VAULT_EXPORT_FILE_MODE,
        )
    }.onFailure {
        if (it is CancellationException) throw it
        AppLog.w("VaultTools", "Failed to write vault file export", it)
    }
    if (writeResult.isFailure) {
        // 失败原因透传给调用方（如目标后端无法落实 600 权限而拒绝写入），
        // 不只报笼统失败；后端错误文案不含文件内容。
        val reason = writeResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
        return fail(
            "Failed to write the temporary credential file" +
                (reason?.let { ": $it" } ?: ""),
        )
    }

    val sidecarFailures = writeVaultExportSidecars(wsRepository, destination, envName, entry, meta)

    return listOf(
        UIMessagePart.Text(
            buildJsonObject {
                put("name", entry.name)
                put("kind", meta["file_kind"].orEmpty())
                put("sizeBytes", bytes.size)
                put("workspace", destination.target.name)
                put("workspaceId", destination.target.id)
                put("path", destination.path)
                put("relativePath", relativePath)
                put("mode", VAULT_EXPORT_FILE_MODE)
                put("env", buildJsonObject { put(envName, destination.path) })
                put("envFile", destination.path + ".env")
                put("metadataFile", destination.path + ".md")
                if (sidecarFailures.isNotEmpty()) {
                    put("sidecarFailures", sidecarFailures.joinToString(","))
                }
                put(
                    "hint",
                    "⚠ Plaintext credential file written to workspace '${destination.target.name}' at ${destination.path} " +
                        "(mode 600, env " + envName + " points at it; source the .env sidecar or export it yourself). " +
                        "Use it there, then MUST delete it with vault_delete_file_export " +
                        "(workspaceId=${destination.target.id}, relativePath=$relativePath). " +
                        "Tell the user where the plaintext file is until it is deleted.",
                )
            }.toString(),
        ),
    )
}

/**
 * 环境变量指向临时文件 + 伴随说明：.env 可 source，.md 带名称/描述/类型/过期上下文。
 * 返回写入失败的伴随后缀列表，调用方在结果里显式回报，不静默。
 */
private suspend fun writeVaultExportSidecars(
    wsRepository: WorkspaceRepository,
    destination: VaultExportDestination,
    envName: String,
    entry: VaultCredentialEntity,
    meta: Map<String, String>,
): List<String> {
    val sidecarFailures = mutableListOf<String>()
    val envContent = "export " + envName + "='" + destination.path.replace("'", "'\\''") + "'\n"
    val mdContent = VaultFileExportFormat.metadataMarkdown(
        entryName = entry.name,
        description = entry.description,
        type = entry.type,
        meta = meta,
        exportedAtMs = System.currentTimeMillis(),
    )
    listOf(".env" to envContent, ".md" to mdContent).forEach { (suffix, content) ->
        runCatching {
            wsRepository.writeAbsoluteBytes(
                destination.target.id,
                destination.path + suffix,
                content.toByteArray(Charsets.UTF_8),
                overwrite = true,
                mode = VAULT_EXPORT_FILE_MODE,
            )
        }.onFailure {
            if (it is CancellationException) throw it
            AppLog.w("VaultTools", "Failed to write vault file sidecar $suffix", it)
            sidecarFailures += suffix
        }
    }
    return sidecarFailures
}

fun vaultDeleteFileExportTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_delete_file_export",
    description =
        "Delete a temporary credential file previously injected by vault_export_file. " +
            "Only files under tmp/vault-files/ in the given workspace can be deleted. " +
            "Deletion failure is reported explicitly.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("workspaceId", buildJsonObject {
                    put("type", "string")
                    put("description", "Workspace id returned by vault_export_file")
                })
                put("relativePath", buildJsonObject {
                    put("type", "string")
                    put("description", "relativePath returned by vault_export_file (tmp/vault-files/<export-id>/<file>)")
                })
            },
            required = listOf("workspaceId", "relativePath"),
        )
    },
    needsApproval = { false },
    execute = { params ->
        val o = params.jsonObjectOrNull ?: JsonObject(emptyMap())
        val workspaceId = o.optString("workspaceId")?.trim().orEmpty()
        val relativePath = o.optString("relativePath")?.trim().orEmpty()
        when {
            workspaceId.isEmpty() || relativePath.isEmpty() ->
                listOf(UIMessagePart.Text("❌ " + "Missing workspaceId or relativePath"))
            !isVaultFileExportRelativePath(relativePath) ->
                listOf(UIMessagePart.Text("❌ " + "Refusing to delete outside tmp/vault-files/: $relativePath"))
            else -> {
                val wsRepository =
                    runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }
                        .getOrNull()
                if (wsRepository == null) {
                    listOf(UIMessagePart.Text("❌ " + "Workspace unavailable"))
                } else {
                    val basePath = relativePath.trimStart('/')
                    val safeToDelete = runCatching {
                        isVaultFileExportDeletePathSafe(relativePath) { directory ->
                            wsRepository.listFiles(workspaceId, WorkspaceStorageArea.FILES, directory)
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        AppLog.w("VaultTools", "Failed to verify vault file export delete path", e)
                    }.getOrDefault(false)
                    if (!safeToDelete) {
                        return@Tool listOf(
                            UIMessagePart.Text(
                                "❌ Refusing to delete $relativePath: a path segment is a symlink or " +
                                    "could not be verified; delete it manually and tell the user",
                            ),
                        )
                    }
                    // 主文件 + .env/.md 伴随一并删；任一失败都显式回报（明文可能残留）
                    val results = listOf(basePath, "$basePath.env", "$basePath.md").map { target ->
                        target to runCatching {
                            wsRepository.deleteFile(
                                workspaceId,
                                WorkspaceStorageArea.FILES,
                                target,
                                recursive = false,
                            )
                        }.onFailure {
                            if (it is CancellationException) throw it
                            AppLog.w("VaultTools", "Failed to delete vault file export $target", it)
                        }.getOrNull()
                    }
                    val failedDeletes = results.filter { it.second != true }.map { it.first }
                    if (failedDeletes.isEmpty()) {
                        // 尽力移除本次导出的空 ID 目录；目录非空或删除失败不影响
                        // 文件已删的结论，只留日志（目录本身不含秘密）。
                        val exportDir = basePath.substringBeforeLast('/', "")
                        if (exportDir.startsWith("tmp/vault-files/")) {
                            runCatching {
                                wsRepository.deleteFile(
                                    workspaceId,
                                    WorkspaceStorageArea.FILES,
                                    exportDir,
                                    recursive = false,
                                )
                            }.onFailure {
                                if (it is CancellationException) throw it
                                AppLog.w("VaultTools", "Failed to remove empty vault export dir $exportDir", it)
                            }
                        }
                        repository.logAccess(relativePath, "ai-tool", "export_file_deleted")
                        listOf(UIMessagePart.Text("✅ Deleted temporary credential file: $relativePath"))
                    } else {
                        // 删除失败必须显式提示：明文文件可能仍在工作区
                        listOf(
                            UIMessagePart.Text(
                                "❌ Failed to delete temporary credential file(s) ${failedDeletes.joinToString(", ")} — " +
                                    "it may still exist in the workspace; delete it manually (rm -f) and tell the user",
                            ),
                        )
                    }
                }
            }
        }
    },
)
