package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange
import me.rerere.ai.provider.ModelType
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.registry.ToolIndex
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.getCredentialNameProjections
import me.rerere.rikkahub.data.vault.isVaultEntryTrashed

/**
 * Non-file @ suggestions share the existing debounced ChatCompletionProvider pipeline.
 * Credential values are deliberately never read: only the public `name` column is copied
 * into a `$$NAME` reference. The provider also retains only those names for a short TTL.
 */

private val indexedLocalToolOptions: List<LocalToolOption> = listOf(
    LocalToolOption.AcpSubagent,
    LocalToolOption.AppBackup,
    LocalToolOption.AppIcon,
    LocalToolOption.AppLauncher,
    LocalToolOption.Archive,
    LocalToolOption.AskUser,
    LocalToolOption.Brightness,
    LocalToolOption.Browser,
    LocalToolOption.CallLog,
    LocalToolOption.CameraPhoto,
    LocalToolOption.ChartDisplay,
    LocalToolOption.Clipboard,
    LocalToolOption.ComposeSteps,
    LocalToolOption.Contacts,
    LocalToolOption.CostGuards,
    LocalToolOption.CronJobs,
    LocalToolOption.DeviceInfo,
    LocalToolOption.Diagnostics,
    LocalToolOption.Download,
    LocalToolOption.ExternalAutomation,
    LocalToolOption.ExternalStorage,
    LocalToolOption.Files,
    LocalToolOption.Fingerprint,
    LocalToolOption.JavascriptEngine,
    LocalToolOption.JsSkills,
    LocalToolOption.KeyboardControl,
    LocalToolOption.Keystore,
    LocalToolOption.Location,
    LocalToolOption.McpControl,
    LocalToolOption.MediaPlayer,
    LocalToolOption.MediaScanner,
    LocalToolOption.MicRecorder,
    LocalToolOption.ModelTesting,
    LocalToolOption.Nfc,
    LocalToolOption.Notification,
    LocalToolOption.NotificationListener,
    LocalToolOption.PhoneUse,
    LocalToolOption.ProviderIcon,
    LocalToolOption.Reliability,
    LocalToolOption.ScreenAutomation,
    LocalToolOption.ScreenTime,
    LocalToolOption.Share,
    LocalToolOption.Shizuku,
    LocalToolOption.SkillImport,
    LocalToolOption.SmsInbox,
    LocalToolOption.SmsSend,
    LocalToolOption.SpeechToText,
    LocalToolOption.Ssh,
    LocalToolOption.SubAgents,
    LocalToolOption.SystemIntents,
    LocalToolOption.TelegramBot,
    LocalToolOption.Termux,
    LocalToolOption.TimeInfo,
    LocalToolOption.Toast,
    LocalToolOption.Torch,
    LocalToolOption.Tts,
    LocalToolOption.VaultExportEnv,
    LocalToolOption.VaultTools,
    LocalToolOption.Vibrate,
    LocalToolOption.Volume,
    LocalToolOption.Wallpaper,
    LocalToolOption.WebFetch,
    LocalToolOption.Workflows,
    LocalToolOption.WriteTextFile,
)
internal fun localToolOptionForRegisteredVia(registeredVia: String): LocalToolOption? =
    indexedLocalToolOptions.firstOrNull { "LocalToolOption.${it::class.simpleName}" == registeredVia }

data class AtReferenceDetails(
    val toolEnabled: String,
    val toolDisabled: String,
    val credential: String = "",
    val credentialNoVault: String = "",
)

class AtReferenceCompletionProvider(
    private val settings: Settings,
    private val currentAssistant: Assistant,
    private val vaultRepository: CredentialVaultRepository,
    private val details: AtReferenceDetails,
) : ChatCompletionProvider {
    override val id: String = "at_reference"

    private var credentialNamesAt = 0L
    private var credentialNames: List<String> = emptyList()

    override suspend fun complete(context: ChatCompletionContext): ChatCompletionList? {
        if (context.hasSelection) return null
        val mention = findAtCompletionMention(context.text, context.cursor) ?: return null
        val query = mention.query.lowercase()
        val candidates = when (context.category) {
            ChatCompletionCategory.FILES -> emptyList()
            ChatCompletionCategory.ASSISTANTS -> settings.assistants.map { assistant ->
                ChatCompletionItem(
                    label = assistant.name.ifBlank { assistant.id.toString() },
                    insertText = "",
                    actionKey = "assistant:${assistant.id}",
                )
            }
            ChatCompletionCategory.MODELS -> settings.providers.asSequence()
                .filter { it.enabled }
                .flatMap { it.models.asSequence() }
                .filter { it.type == ModelType.CHAT }
                .distinctBy { it.id }
                .map { model ->
                    ChatCompletionItem(
                        label = model.displayName,
                        insertText = "",
                        detail = model.modelId,
                        actionKey = "model:${model.id}",
                    )
                }.toList()
            ChatCompletionCategory.TOOLS -> selectableToolEntries().map { entry ->
                val enabled = isToolEnabled(entry)
                ChatCompletionItem(
                    label = entry.toolName,
                    insertText = "",
                    detail = if (enabled) details.toolEnabled else details.toolDisabled,
                    actionKey = "tool:${entry.toolName}",
                )
            }
            ChatCompletionCategory.CREDENTIALS -> credentialNames().map { name ->
                ChatCompletionItem(
                    label = name,
                    insertText = credentialReferenceText(name),
                    // $$NAME is a by-name reference resolved inside the app; the
                    // value never enters chat. Without vault tools enabled for
                    // this assistant the reference cannot be used, say so here.
                    detail = if (LocalToolOption.VaultTools in currentAssistant.localTools) {
                        details.credential
                    } else {
                        details.credentialNoVault
                    },
                    actionKey = "credential:$name",
                )
            }
        }
        val items = candidates.asSequence()
            .filter { query.isBlank() || it.label.contains(query, ignoreCase = true) }
            .sortedWith(compareBy<ChatCompletionItem> { it.label.length }.thenBy { it.label.lowercase() })
            .take(MAX_ITEMS)
            .toList()
        return ChatCompletionList(
            providerId = id,
            replacementRange = mention.range,
            items = items,
            category = context.category,
            showCategories = true,
        )
    }

    /**
     * This category lists the tools represented by existing per-conversation assistant switches:
     * all LocalToolOption-backed ToolIndex entries, plus memory and web-search tools. It is not a
     * full runtime tool directory. Workspace/skill entries share workspace bindings, and MCP
     * entries are dynamic server tools; neither has a safe per-tool conversation switch here.
     */
    private fun selectableToolEntries(): List<ToolIndex.Entry> = ToolIndex.entries.asSequence()
        .filter { entry ->
            localToolOptionForRegisteredVia(entry.registeredVia) != null ||
                entry.registeredVia.startsWith("ChatToolFactory.memoryToolsIfEnabled") ||
                entry.registeredVia.startsWith("ChatToolFactory.createSearchTools")
        }
        .distinctBy { it.toolName }
        .sortedBy { it.toolName }
        .toList()

    private fun isToolEnabled(entry: ToolIndex.Entry): Boolean = when {
        localToolOptionForRegisteredVia(entry.registeredVia) != null ->
            localToolOptionForRegisteredVia(entry.registeredVia)?.let { it in currentAssistant.localTools } == true
        entry.registeredVia.startsWith("ChatToolFactory.memoryToolsIfEnabled") -> currentAssistant.enableMemory
        entry.registeredVia.startsWith("ChatToolFactory.createSearchTools") -> currentAssistant.enableWebSearch
        else -> false
    }
    private suspend fun credentialNames(): List<String> {
        val now = System.currentTimeMillis()
        if (credentialNamesAt > 0 && now - credentialNamesAt < CREDENTIAL_NAME_TTL_MILLIS) return credentialNames
        // The DAO projection itself excludes valueEncrypted/valueLength; no secret column is read.
        val safeNames = vaultRepository.getCredentialNameProjections()
            .asSequence()
            .filterNot { isVaultEntryTrashed(it.metaJson) }
            .map { it.name }
            .filter(String::isNotBlank)
            .distinct()
            .sorted()
            .toList()
        credentialNames = safeNames
        credentialNamesAt = now
        return safeNames
    }

    private companion object {
        const val MAX_ITEMS = 8
        const val CREDENTIAL_NAME_TTL_MILLIS = 30_000L
    }
}

internal data class AtCompletionMention(val query: String, val range: TextRange)

internal fun findAtCompletionMention(text: String, cursor: Int): AtCompletionMention? {
    if (cursor !in 0..text.length) return null
    val start = text.substring(0, cursor).lastIndexOf('@')
    if (start < 0 || (start > 0 && !text[start - 1].isAtMentionBoundary())) return null
    val query = text.substring(start + 1, cursor)
    if (query.any(Char::isWhitespace)) return null
    return AtCompletionMention(query, TextRange(start, cursor))
}

internal fun credentialReferenceText(name: String): String = "\$\$$name "

private fun Char.isAtMentionBoundary(): Boolean = isWhitespace() || this in "([{<\"'"
