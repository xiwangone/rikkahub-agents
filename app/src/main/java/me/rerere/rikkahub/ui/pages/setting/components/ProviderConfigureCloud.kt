package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.dokar.sonner.ToastType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.ProviderDescriptors
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.components.vault.SecretRefField
import me.rerere.rikkahub.ui.components.vault.baseUrlRefSupportingText
import me.rerere.rikkahub.ui.context.LocalToaster
import java.io.IOException
import me.rerere.rikkahub.utils.readUtf8Bounded

@Composable
internal fun ProviderConfigureClaude(
    provider: ProviderSetting.Claude,
    onEdit: (provider: ProviderSetting.Claude) -> Unit,
) {
    ProviderDescriptors.get(provider.id).description()

    CardGroup {
        switchItem(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) },
            headlineContent = { Text(stringResource(R.string.setting_provider_page_enable)) },
        )
    }

    CardGroup {
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_name)) },
        ) {
            SettingTextField(
                value = provider.name,
                onValueChange = { onEdit(provider.copy(name = it)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }
        formItem {
            SecretRefField(
                value = provider.apiKey,
                onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
                label = stringResource(R.string.setting_provider_page_api_key),
                nameHint = provider.name,
                groupHint = "AI",
                importType = CredentialType.API_KEY,
                endpointHint = provider.baseUrl.takeIf {
                    it.isNotBlank() && it != provider.defaultBaseUrlForReset()
                },
                onEndpointStored = { apiKeyRef, endpointRef ->
                    onEdit(provider.copy(apiKey = apiKeyRef, baseUrl = endpointRef))
                },
            )
        }
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
        ) {
            DeferredTextField(
                value = provider.baseUrl,
                onCommit = { onEdit(provider.copy(baseUrl = it)); true },
                transform = { it.trim() },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                isError = provider.baseUrl.isNotBlank() && !provider.baseUrl.isValidBaseUrl(),
                supportingText = baseUrlRefSupportingText(provider.baseUrl),
                trailingIcon =
                    resetBaseUrlButton(provider) {
                        onEdit(provider.copy(baseUrl = provider.defaultBaseUrlForReset()))
                    },
            )
        }
    }

    CardGroup {
        switchItem(
            checked = provider.promptCaching,
            onCheckedChange = { onEdit(provider.copy(promptCaching = it)) },
            headlineContent = { Text(stringResource(R.string.setting_provider_page_claude_prompt_caching)) },
        )
        if (provider.promptCaching) {
            formItem(
                headlineContent = { Text(stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl)) },
            ) {
                ConnectedChoiceButtons(
                    options = ClaudePromptCacheTtl.entries,
                    selected = provider.promptCacheTtl,
                    onSelect = { onEdit(provider.copy(promptCacheTtl = it)) },
                ) { ttl, selected ->
                    ConnectedChoiceLabel(
                        text =
                            when (ttl) {
                                ClaudePromptCacheTtl.FIVE_MINUTES -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_5m)
                                ClaudePromptCacheTtl.ONE_HOUR -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_1h)
                            },
                        selected = selected,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ProviderConfigureGoogle(
    provider: ProviderSetting.Google,
    onEdit: (provider: ProviderSetting.Google) -> Unit,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val toastServiceImported = stringResource(R.string.provider_import_service_account_success)
    val toastImportFailed = stringResource(R.string.provider_import_gcloud_failed)
    val serviceAccountJsonLauncher =
        rememberSafeLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            uri ?: return@rememberSafeLauncherForActivityResult
            try {
                val content =
                    context.contentResolver
                        .openInputStream(uri)
                        ?.use { it.readUtf8Bounded(MAX_SERVICE_ACCOUNT_JSON_BYTES, "service account JSON") }
                        ?: return@rememberSafeLauncherForActivityResult
                // A JSON array/scalar parses fine but is not a service account file:
                // reject it as a failed import instead of crashing on .jsonObject.
                val json = Json.parseToJsonElement(content) as? kotlinx.serialization.json.JsonObject
                    ?: throw IllegalArgumentException("not a service account JSON object")
                onEdit(
                    provider.copy(
                        projectId =
                            json["project_id"]?.jsonPrimitive?.contentOrNull?.ifEmpty {
                                null
                            } ?: provider.projectId,
                        serviceAccountEmail =
                            json["client_email"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null }
                                ?: provider.serviceAccountEmail,
                        privateKey =
                            json["private_key"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null } ?: provider.privateKey,
                    ),
                )
                toaster.show(toastServiceImported, type = ToastType.Success)
            } catch (e: IOException) {
                toaster.show(toastImportFailed + e.message, type = ToastType.Error)
            } catch (e: IllegalArgumentException) {
                toaster.show(toastImportFailed + e.message, type = ToastType.Error)
            }
        }

    val useServiceAccount = provider.vertexAI && provider.useServiceAccount

    ProviderDescriptors.get(provider.id).description()

    CardGroup {
        switchItem(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) },
            headlineContent = { Text(stringResource(R.string.setting_provider_page_enable)) },
        )
    }

    CardGroup {
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_name)) },
        ) {
            SettingTextField(
                value = provider.name,
                onValueChange = { onEdit(provider.copy(name = it)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }
        if (!useServiceAccount) {
            formItem {
                SecretRefField(
                    value = provider.apiKey,
                    onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
                    label = stringResource(R.string.setting_provider_page_api_key),
                    nameHint = provider.name,
                    groupHint = "AI",
                    importType = CredentialType.API_KEY,
                    endpointHint = provider.baseUrl.takeIf {
                        it.isNotBlank() && it != provider.defaultBaseUrlForReset()
                    },
                    onEndpointStored = { apiKeyRef, endpointRef ->
                        onEdit(provider.copy(apiKey = apiKeyRef, baseUrl = endpointRef))
                    },
                )
            }
        }
        if (!provider.vertexAI) {
            formItem(
                headlineContent = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
            ) {
                DeferredTextField(
                    value = provider.baseUrl,
                    onCommit = { onEdit(provider.copy(baseUrl = it)); true },
                    transform = { it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    isError =
                        provider.baseUrl.isNotBlank() && !provider.baseUrl.startsWith("\$\$") && (
                            !provider.baseUrl.isValidBaseUrl() || !provider.baseUrl.endsWith("/v1beta")
                        ),
                    supportingText =
                        baseUrlRefSupportingText(provider.baseUrl)
                            ?: if (!provider.baseUrl.startsWith("\$\$") && !provider.baseUrl.endsWith("/v1beta")) {
                            { Text(stringResource(R.string.setting_provider_page_base_url_v1beta_hint)) }
                        } else {
                            null
                        },
                    trailingIcon =
                        resetBaseUrlButton(provider) {
                            onEdit(provider.copy(baseUrl = provider.defaultBaseUrlForReset()))
                        },
                )
            }
        }
    }

    CardGroup {
        switchItem(
            checked = provider.vertexAI,
            onCheckedChange = { onEdit(provider.copy(vertexAI = it)) },
            headlineContent = { Text(stringResource(R.string.setting_provider_page_vertex_ai)) },
        )
        if (provider.vertexAI) {
            switchItem(
                checked = provider.useServiceAccount,
                onCheckedChange = { onEdit(provider.copy(useServiceAccount = it)) },
                headlineContent = { Text(stringResource(R.string.setting_provider_page_use_service_account)) },
            )
        }
        if (!provider.vertexAI || useServiceAccount) {
            switchItem(
                checked = provider.useInteractionsApi,
                onCheckedChange = { onEdit(provider.copy(useInteractionsApi = it)) },
                headlineContent = { Text(stringResource(R.string.setting_provider_page_google_interactions_api)) },
                supportingContent = if (useServiceAccount) {
                    { Text(stringResource(R.string.setting_provider_page_interactions_vertex_location_hint)) }
                } else {
                    null
                },
            )
        }
    }

    if (useServiceAccount) {
        CardGroup {
            item(
                onClick = { serviceAccountJsonLauncher.launch(arrayOf("application/json", "*/*")) },
                headlineContent = { Text(stringResource(R.string.setting_provider_page_import_service_account_json)) },
                trailingContent = { Icon(HugeIcons.FileImport, contentDescription = null) },
            )
            formItem(
                headlineContent = { Text(stringResource(R.string.setting_provider_page_service_account_email)) },
            ) {
                DeferredTextField(
                    value = provider.serviceAccountEmail,
                    onCommit = { onEdit(provider.copy(serviceAccountEmail = it)); true },
                    transform = { it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            formItem {
                SecretRefField(
                    value = provider.privateKey,
                    onValueChange = { onEdit(provider.copy(privateKey = it.trim())) },
                    label = stringResource(R.string.setting_provider_page_private_key),
                    nameHint = "VERTEX_SERVICE_ACCOUNT_KEY",
                    singleLine = false,
                    maxLines = 6,
                )
            }
            formItem(
                headlineContent = { Text(stringResource(R.string.setting_provider_page_location)) },
            ) {
                DeferredTextField(
                    value = provider.location,
                    onCommit = { onEdit(provider.copy(location = it)); true },
                    transform = { it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            formItem(
                headlineContent = { Text(stringResource(R.string.setting_provider_page_project_id)) },
            ) {
                DeferredTextField(
                    value = provider.projectId,
                    onCommit = { onEdit(provider.copy(projectId = it)); true },
                    transform = { it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private const val MAX_SERVICE_ACCOUNT_JSON_BYTES = 1024L * 1024
