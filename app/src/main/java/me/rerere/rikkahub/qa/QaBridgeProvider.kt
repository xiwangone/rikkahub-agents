package me.rerere.rikkahub.qa

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.tools.LocalToolPresets
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellBackend
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.uuid.Uuid

internal fun <T : Any> setupWorkspaceAfterBackendValidation(
    backend: String?,
    createWorkspace: () -> T,
    setBackend: (WorkspaceShellBackend) -> Unit,
): T? {
    val targetBackend =
        backend?.let { value ->
            WorkspaceShellBackend.entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }
        }
    if (backend != null && targetBackend == null) return null

    val workspace = createWorkspace()
    targetBackend?.let(setBackend)
    return workspace
}

/**
 * ADB CLI 自动化桥接 ContentProvider（authority = `${applicationId}.qa_bridge`）。
 *
 * 调用示例：
 * `adb shell content call --uri content://<pkg>.qa_bridge --method get_state`
 * `adb shell content call --uri content://<pkg>.qa_bridge --method set_yolo --arg '{"enabled":true}'`
 *
 * 安全门控：
 * 1. 仅允许 `SHELL_UID`、`ROOT_UID` 或本应用自身 UID 调用，第三方 App 一律拒绝；
 * 2. 写操作（`configure_provider`、`enable_local_tools`、`setup_workspace`、`set_yolo`）
 *    与 `dismiss_test_warning` 在 debug / FLAG_TEST_ONLY 构建中自动放行；在普通正式包中必须先由用户
 *    在设置中手动开启「AI 自动化模式（实验）」后才放行。`dismiss_test_warning` 只对测试包有意义
 *    （警告弹窗只在测试包渲染），测试包里门控恒过，正式包开关关时返回 `ai_automation_mode_disabled`；
 * 3. `get_state` 在开关关且非测试包时只回最小状态（包名、是否测试包、开关状态），不透提供商 /
 *    助手 / 工作区数量与 YOLO 状态；测试包与开关开时保持完整状态。
 */
class QaBridgeProvider : ContentProvider() {
    companion object {
        const val KEY_JSON = "json"
        private val WRITE_METHODS =
            setOf(
                "configure_provider",
                "enable_local_tools",
                "setup_workspace",
                "set_yolo",
                // restore_backup 只校验归档可读、不写任何数据，故不列入写方法；
                // 真正的恢复尚未实现，返回体里显式标注 implemented=false。
            )

        /**
         * 与写操作共享开关门控的方法。`dismiss_test_warning` 只对测试包有意义（警告弹窗只在测试包渲染，
         * 测试包里门控恒过，测试流程不受影响）；正式包开关关时它此前会返回成功，尽管对应弹窗根本不会出现。
         */
        internal val MODE_GATED_METHODS = WRITE_METHODS + "dismiss_test_warning"
    }

    private val json = Json { ignoreUnknownKeys = true }

    override fun onCreate(): Boolean = true

    override fun call(
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle {
        val ctx = context ?: return errorBundle("context_unavailable")
        val callerUid = Binder.getCallingUid()
        if (!QaBuildPolicy.isTrustedCallerUid(callerUid)) {
            QaEventLogger.emit(
                event = "qa_bridge_call",
                fields = mapOf("method" to method, "allowed" to false, "caller_uid" to callerUid, "reason" to "untrusted_uid"),
                context = ctx,
            )
            return errorBundle("forbidden_caller_uid", "Only ADB shell (SHELL_UID/ROOT_UID) may call QaBridgeProvider.")
        }

        val koin = GlobalContext.getOrNull() ?: return errorBundle("koin_not_ready")
        val settingsStore = koin.getOrNull<SettingsStore>() ?: return errorBundle("settings_store_unavailable")
        val isTestBuild = QaBuildPolicy.isTestBuild(ctx)
        val aiAutoEnabled = settingsStore.settingsFlow.value.aiAutomationModeEnabled

        if (method in MODE_GATED_METHODS && !QaBuildPolicy.isWriteAllowed(isTestBuild, aiAutoEnabled)) {
            QaEventLogger.emit(
                event = "qa_bridge_call",
                fields = mapOf("method" to method, "allowed" to false, "caller_uid" to callerUid, "reason" to "mode_disabled"),
                context = ctx,
            )
            return errorBundle(
                error = "ai_automation_mode_disabled",
                hint = "Enable AI Automation Mode in Settings -> Tool Approvals, or install a debug/testOnly build.",
            )
        }

        QaEventLogger.emit(
            event = "qa_bridge_call",
            fields = mapOf("method" to method, "allowed" to true, "caller_uid" to callerUid),
            context = ctx,
        )

        return runCatching {
            when (method) {
                "get_state" -> handleGetState(ctx, settingsStore, koin, isTestBuild, aiAutoEnabled)
                "dismiss_test_warning" -> {
                    QaReminder.dismissTestWarning()
                    okBundle(mapOf("test_warning_dismissed" to JsonPrimitive(true)))
                }
                "set_yolo" -> handleSetYolo(arg, koin)
                "configure_provider" -> handleConfigureProvider(arg, settingsStore)
                "enable_local_tools" -> handleEnableLocalTools(arg, settingsStore)
                "setup_workspace" -> handleSetupWorkspace(arg, koin)
                "restore_backup" -> handleRestoreBackup(arg)
                else -> errorBundle("unknown_method", "Unsupported method: $method")
            }
        }.getOrElse { e ->
            errorBundle("execution_failed", e.message ?: e::class.java.simpleName)
        }
    }

    private fun handleGetState(
        ctx: android.content.Context,
        settingsStore: SettingsStore,
        koin: org.koin.core.Koin,
        isTestBuild: Boolean,
        aiAutomationModeEnabled: Boolean,
    ): Bundle {
        if (!QaBuildPolicy.isFullStateAllowed(isTestBuild, aiAutomationModeEnabled)) {
            return okBundle(
                mapOf(
                    "package_name" to JsonPrimitive(ctx.packageName),
                    "is_test_build" to JsonPrimitive(isTestBuild),
                    "ai_automation_mode" to JsonPrimitive(aiAutomationModeEnabled),
                ),
            )
        }
        val settings = settingsStore.settingsFlow.value
        val approvalPrefs = koin.getOrNull<ToolApprovalPreferences>()
        val yolo = approvalPrefs?.let { runBlocking { it.currentYolo() } } ?: false
        val wsRepo = koin.getOrNull<WorkspaceRepository>()
        val workspaces = wsRepo?.let { runBlocking { it.getAll() } }.orEmpty()
        val activeAssistant = settings.assistants.firstOrNull { it.id == settings.assistantId }
        return okBundle(
            mapOf(
                "package_name" to JsonPrimitive(ctx.packageName),
                "is_test_build" to JsonPrimitive(QaBuildPolicy.isTestBuild(ctx)),
                "ai_automation_mode" to JsonPrimitive(settings.aiAutomationModeEnabled),
                "yolo_enabled" to JsonPrimitive(yolo),
                "test_warning_dismissed" to JsonPrimitive(QaReminder.testWarningDismissed.value),
                "provider_count" to JsonPrimitive(settings.providers.size),
                "assistant_count" to JsonPrimitive(settings.assistants.size),
                "active_assistant_id" to JsonPrimitive(settings.assistantId.toString()),
                "active_assistant_local_tools_count" to JsonPrimitive(activeAssistant?.localTools?.size ?: 0),
                "workspace_count" to JsonPrimitive(workspaces.size),
                "shell_backend" to JsonPrimitive(wsRepo?.shellBackendNow()?.name ?: "UNKNOWN"),
                "effective_shell_backend" to JsonPrimitive(wsRepo?.effectiveShellBackend()?.name ?: "UNKNOWN"),
            ),
        )
    }

    private fun handleSetYolo(
        arg: String?,
        koin: org.koin.core.Koin,
    ): Bundle {
        val approvalPrefs = koin.getOrNull<ToolApprovalPreferences>() ?: return errorBundle("approval_prefs_unavailable")
        val enabled =
            when {
                arg.equals("true", ignoreCase = true) -> true
                arg.equals("false", ignoreCase = true) -> false
                else -> parseJsonObj(arg)?.get("enabled")?.jsonPrimitive?.booleanOrNull
            } ?: return errorBundle("invalid_arg", "Pass 'true'/'false' or JSON {\"enabled\":true|false}")
        runBlocking { approvalPrefs.setYolo(enabled) }
        return okBundle(mapOf("yolo_enabled" to JsonPrimitive(enabled)))
    }

    private fun handleConfigureProvider(
        arg: String?,
        settingsStore: SettingsStore,
    ): Bundle {
        val payload = parseJsonObj(arg) ?: return errorBundle("invalid_arg", "Expected JSON payload")
        val name = payload["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "QA OpenAI"
        val baseUrl = payload["base_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return errorBundle("missing_base_url", "JSON must include non-empty 'base_url'")
        val apiKey = payload["api_key"]?.jsonPrimitive?.contentOrNull ?: ""
        val modelIdStr = payload["model_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val modelDisplayName = payload["model_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: modelIdStr
        val setDefault = payload["set_default"]?.jsonPrimitive?.booleanOrNull ?: true

        var resolvedProviderId: Uuid? = null
        var resolvedModelUuid: Uuid? = null

        runBlocking {
            settingsStore.update { current ->
                val existingIndex =
                    current.providers.indexOfFirst { p ->
                        p is ProviderSetting.OpenAI && p.name.equals(name, ignoreCase = true)
                    }
                val baseProvider =
                    if (existingIndex >= 0) {
                        current.providers[existingIndex] as ProviderSetting.OpenAI
                    } else {
                        ProviderSetting.OpenAI(name = name)
                    }
                val updatedModels =
                    if (modelIdStr != null) {
                        val existingModel = baseProvider.models.firstOrNull { it.modelId == modelIdStr }
                        if (existingModel != null) {
                            resolvedModelUuid = existingModel.id
                            baseProvider.models
                        } else {
                            val effectiveAbilities =
                                listOf(
                                    me.rerere.ai.provider.ModelAbility.TOOL,
                                    me.rerere.ai.provider.ModelAbility.REASONING,
                                )
                            val newModel =
                                Model(
                                    modelId = modelIdStr,
                                    displayName = modelDisplayName ?: modelIdStr,
                                    abilities = effectiveAbilities,
                                )
                            resolvedModelUuid = newModel.id
                            baseProvider.models + newModel
                        }
                    } else {
                        baseProvider.models
                    }
                val updatedProvider =
                    baseProvider.copy(
                        enabled = true,
                        name = name,
                        baseUrl = baseUrl,
                        apiKey = apiKey,
                        models = updatedModels,
                    )
                resolvedProviderId = updatedProvider.id
                val updatedProviders =
                    if (existingIndex >= 0) {
                        current.providers.toMutableList().apply { set(existingIndex, updatedProvider) }
                    } else {
                        current.providers + updatedProvider
                    }
                current.copy(
                    providers = updatedProviders,
                    chatModelId = if (setDefault && resolvedModelUuid != null) resolvedModelUuid else current.chatModelId,
                )
            }
        }

        return okBundle(
            mapOf(
                "provider_id" to JsonPrimitive(resolvedProviderId.toString()),
                "provider_name" to JsonPrimitive(name),
                "model_uuid" to JsonPrimitive(resolvedModelUuid?.toString().orEmpty()),
            ),
        )
    }

    private fun handleEnableLocalTools(
        arg: String?,
        settingsStore: SettingsStore,
    ): Bundle {
        val payload = parseJsonObj(arg) ?: return errorBundle("invalid_arg", "Expected JSON payload")
        val presetId = payload["preset"]?.jsonPrimitive?.contentOrNull
        val toolsArray = payload["tools"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
        val targetOptions =
            when {
                presetId != null -> {
                    val preset = LocalToolPresets.presetFromId(presetId)
                        ?: return errorBundle("invalid_preset", "Supported presets: all_test, dev_suite, default")
                    LocalToolPresets.forPreset(preset)
                }
                toolsArray != null -> LocalToolPresets.resolveByIds(toolsArray)
                else -> return errorBundle("missing_tools_or_preset", "Pass 'preset' or 'tools' array")
            }

        val requestedAssistantId = payload["assistant_id"]?.jsonPrimitive?.contentOrNull
        var resolvedAssistantId = ""
        runBlocking {
            settingsStore.update { current ->
                val targetId =
                    requestedAssistantId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                        ?: current.assistantId
                resolvedAssistantId = targetId.toString()
                val updatedAssistants =
                    current.assistants.map { assistant ->
                        if (assistant.id == targetId) {
                            assistant.copy(localTools = targetOptions)
                        } else {
                            assistant
                        }
                    }
                current.copy(assistants = updatedAssistants)
            }
        }
        return okBundle(
            mapOf(
                "assistant_id" to JsonPrimitive(resolvedAssistantId),
                "enabled_count" to JsonPrimitive(targetOptions.size),
            ),
        )
    }

    private fun handleSetupWorkspace(
        arg: String?,
        koin: org.koin.core.Koin,
    ): Bundle {
        val wsRepo = koin.getOrNull<WorkspaceRepository>() ?: return errorBundle("workspace_repo_unavailable")
        val payload = parseJsonObj(arg) ?: JsonObject(emptyMap())
        val name = payload["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "qa-workspace"
        val backendStr = payload["backend"]?.jsonPrimitive?.contentOrNull

        val entity =
            setupWorkspaceAfterBackendValidation(
                backend = backendStr,
                createWorkspace = {
                    runBlocking {
                        val existing = wsRepo.getAll().firstOrNull { it.name.equals(name, ignoreCase = true) }
                        existing ?: wsRepo.create(name)
                    }
                },
                setBackend = { targetBackend -> runBlocking { wsRepo.setShellBackend(targetBackend) } },
            ) ?: return errorBundle("invalid_backend", "Supported backends: PROOT, ROOT_CHROOT, DISABLED")
        return okBundle(
            mapOf(
                "workspace_id" to JsonPrimitive(entity.id),
                "workspace_name" to JsonPrimitive(entity.name),
                "shell_backend" to JsonPrimitive(wsRepo.shellBackendNow().name),
                "effective_shell_backend" to JsonPrimitive(wsRepo.effectiveShellBackend().name),
            ),
        )
    }

    private fun handleRestoreBackup(arg: String?): Bundle {
        val payload = parseJsonObj(arg) ?: return errorBundle("invalid_arg", "Expected JSON {\"path\":\"...\"}")
        val path = payload["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return errorBundle("missing_path", "JSON must include 'path'")
        val file = File(path)
        if (!file.isFile || !file.canRead()) {
            return errorBundle("backup_file_not_readable", "File does not exist or is unreadable: $path")
        }
        return okBundle(
            mapOf(
                "path" to JsonPrimitive(file.absolutePath),
                "size_bytes" to JsonPrimitive(file.length()),
                "ready" to JsonPrimitive(true),
                "implemented" to JsonPrimitive(false),
                "hint" to
                    JsonPrimitive(
                        "restore_backup only validates that the archive is readable; " +
                            "it does not restore anything in this build",
                    ),
            ),
        )
    }

    private fun parseJsonObj(raw: String?): JsonObject? {
        if (raw.isNullOrBlank()) return null
        return runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
    }

    private fun okBundle(fields: Map<String, JsonPrimitive>): Bundle {
        val obj =
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                fields.forEach { (k, v) -> put(k, v) }
            }
        return Bundle().apply { putString(KEY_JSON, obj.toString()) }
    }

    private fun errorBundle(
        error: String,
        hint: String? = null,
    ): Bundle {
        val obj =
            buildJsonObject {
                put("ok", JsonPrimitive(false))
                put("error", JsonPrimitive(error))
                if (hint != null) put("hint", JsonPrimitive(hint))
            }
        return Bundle().apply { putString(KEY_JSON, obj.toString()) }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
