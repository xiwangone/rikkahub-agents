package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Stop
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramApiBaseUrlError
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.data.telegram.normalizeTelegramApiBaseUrl
import me.rerere.rikkahub.data.telegram.telegramApiBaseUrlError
import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import me.rerere.rikkahub.service.TelegramBotService
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.vault.SecretRefField
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.theme.UiSpacing
import androidx.compose.material3.TopAppBar
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/**
 * Global settings for the Telegram bot — bot token, default chat, whitelist, start/stop.
 *
 * "Enabled" here means BOTH "I want the bot running right now" AND "auto-start on device boot"
 * (CronBootReceiver checks this flag and re-launches the service after reboot). The single
 * toggle covers both, matching how the WebServer page works.
 */
private const val TAG = "SettingTelegramPage"

@Composable
fun SettingTelegramPage() {
    val prefs: TelegramBotPreferences = koinInject()
    val cfg by prefs.flow.collectAsStateWithLifecycle(initialValue = TelegramBotConfig())
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val noTokenToast = stringResource(R.string.setting_page_telegram_no_token_toast)

    var tokenText by remember(cfg.token) { mutableStateOf(cfg.token) }
    var defaultChatText by remember(cfg.defaultChatId) {
        mutableStateOf(cfg.defaultChatId?.toString() ?: "")
    }
    var whitelistText by remember(cfg.whitelist) {
        mutableStateOf(cfg.whitelist.sorted().joinToString(","))
    }
    var apiBaseUrlError by remember { mutableStateOf<TelegramApiBaseUrlError?>(null) }
    var proxyHostText by remember(cfg.proxyHost) { mutableStateOf(cfg.proxyHost) }
    var proxyPortText by remember(cfg.proxyPort) {
        mutableStateOf(if (cfg.proxyPort == 0) "" else cfg.proxyPort.toString())
    }
    var proxyUsernameText by remember(cfg.proxyUsername) { mutableStateOf(cfg.proxyUsername) }
    var proxyPasswordText by remember(cfg.proxyPassword) { mutableStateOf(cfg.proxyPassword) }
    val keystoreUnavailableText = stringResource(R.string.common_keystore_unavailable)
    val serviceRunning = TelegramBotService.isRunning

    /**
     * 保存 Telegram 配置：update 每次都会重加密 token，任何字段的保存都可能因
     * 密钥不可用而抛异常。失败时提示、不崩、不丢已有配置；返回是否保存成功。
     */
    suspend fun saveTelegram(transform: (TelegramBotConfig) -> TelegramBotConfig): Boolean {
        return try {
            prefs.update(transform)
            true
        } catch (e: GeneralSecurityException) {
            AppLog.e(TAG, "failed to save Telegram settings: keystore unavailable", e)
            toaster.show(keystoreUnavailableText)
            false
        } catch (e: ProviderException) {
            AppLog.e(TAG, "failed to save Telegram settings: keystore provider failure", e)
            toaster.show(keystoreUnavailableText)
            false
        } catch (e: IOException) {
            AppLog.e(TAG, "failed to save Telegram settings: keystore io failure", e)
            toaster.show(keystoreUnavailableText)
            false
        }
    }

    fun startService() {
        scope.launch {
            if (saveTelegram { it.copy(enabled = true) }) TelegramBotService.start(context)
        }
    }

    fun stopService() {
        scope.launch {
            if (saveTelegram { it.copy(enabled = false) }) TelegramBotService.stop(context)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_telegram)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    if (cfg.token.isBlank()) {
                        toaster.show(noTokenToast)
                        return@ExtendedFloatingActionButton
                    }
                    if (cfg.enabled) stopService() else startService()
                },
                icon = {
                    Icon(
                        imageVector = if (cfg.enabled) HugeIcons.Stop else HugeIcons.Play,
                        contentDescription = null,
                    )
                },
                text = {
                    Text(
                        if (cfg.enabled) {
                            stringResource(R.string.setting_page_telegram_stop)
                        } else {
                            stringResource(R.string.setting_page_telegram_start)
                        },
                    )
                },
                containerColor =
                    if (cfg.enabled) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = innerPadding + PaddingValues(start = 8.dp, top = 8.dp, end = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            item {
                CardGroup(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_token)) },
                        supportingContent = {
                            SecretRefField(
                                value = tokenText,
                                onValueChange = { value ->
                                    tokenText = value.trim()
                                    scope.launch { saveTelegram { it.copy(token = tokenText) } }
                                },
                                description = stringResource(R.string.setting_page_telegram_token_desc),
                                nameHint = "TELEGRAM_BOT_TOKEN",
                                typeHint = CredentialType.API_KEY,
                                singleLine = true,
                                enabled = !cfg.enabled,
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_api_base_url)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                                Text(stringResource(R.string.setting_page_telegram_api_base_url_desc))
                                DeferredTextField(
                                    value = cfg.apiBaseUrl,
                                    onCommit = { value ->
                                        val error = telegramApiBaseUrlError(value)
                                        apiBaseUrlError = error
                                        if (error != null) {
                                            false
                                        } else {
                                            val normalized =
                                                normalizeTelegramApiBaseUrl(value).orEmpty()
                                            scope.launch {
                                                saveTelegram { it.copy(apiBaseUrl = normalized) }
                                            }
                                            true
                                        }
                                    },
                                    placeholder = { Text("https://api.telegram.org") },
                                    isError = apiBaseUrlError != null,
                                    singleLine = true,
                                    enabled = !cfg.enabled,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = CircleShape,
                                    colors = TextFieldDefaults.colors(
                                        focusedIndicatorColor = Color.Transparent,
                                        unfocusedIndicatorColor = Color.Transparent,
                                        disabledIndicatorColor = Color.Transparent,
                                    ),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Uri,
                                    ),
                                )
                                apiBaseUrlError?.let { error ->
                                    Text(
                                        text = stringResource(
                                            if (error == TelegramApiBaseUrlError.CLEARTEXT_PUBLIC) {
                                                R.string.setting_page_telegram_api_base_url_error_cleartext
                                            } else {
                                                R.string.setting_page_telegram_api_base_url_error_invalid
                                            },
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_default_chat)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                                Text(stringResource(R.string.setting_page_telegram_default_chat_desc))
                                TextField(
                                    value = defaultChatText,
                                    onValueChange = { value ->
                                        val cleaned = value.filter { it.isDigit() || it == '-' }
                                        defaultChatText = cleaned
                                        val parsed = cleaned.toLongOrNull()
                                        scope.launch {
                                            saveTelegram { it.copy(defaultChatId = parsed) }
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = CircleShape,
                                    colors =
                                        TextFieldDefaults.colors(
                                            focusedIndicatorColor = Color.Transparent,
                                            unfocusedIndicatorColor = Color.Transparent,
                                            disabledIndicatorColor = Color.Transparent,
                                        ),
                                )
                            }
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_whitelist)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                                Text(stringResource(R.string.setting_page_telegram_whitelist_desc))
                                TextField(
                                    value = whitelistText,
                                    onValueChange = { value ->
                                        whitelistText = value
                                        val ids =
                                            value
                                                .split(",")
                                                .mapNotNull { it.trim().toLongOrNull() }
                                                .toSet()
                                        scope.launch {
                                            saveTelegram { it.copy(whitelist = ids) }
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = CircleShape,
                                    colors =
                                        TextFieldDefaults.colors(
                                            focusedIndicatorColor = Color.Transparent,
                                            unfocusedIndicatorColor = Color.Transparent,
                                            disabledIndicatorColor = Color.Transparent,
                                        ),
                                )
                            }
                        },
                    )
                    item(
                        headlineContent = {
                            Text(
                                text =
                                    if (cfg.enabled && serviceRunning) {
                                        stringResource(R.string.setting_page_telegram_status_running)
                                    } else if (cfg.enabled) {
                                        stringResource(R.string.setting_page_telegram_status_starting)
                                    } else {
                                        stringResource(R.string.setting_page_telegram_status_stopped)
                                    },
                                style = MaterialTheme.typography.titleSmall,
                                color =
                                    if (cfg.enabled && serviceRunning) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                            )
                        },
                        supportingContent = {
                            Text(
                                text = stringResource(R.string.setting_page_telegram_boot_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                }
            }

            // Proxy for the bot's own network calls only (never the shared app-wide client).
            // Locked while the bot is running: the OkHttp clients are built once per
            // TelegramBotClient instance, so a proxy change only takes effect on restart.
            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    item(
                        onClick =
                            if (!cfg.enabled) {
                                { scope.launch { saveTelegram { it.copy(proxyEnabled = !cfg.proxyEnabled) } } }
                            } else {
                                null
                            },
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_proxy_enabled)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_telegram_proxy_enabled_desc)) },
                        trailingContent = {
                            Switch(
                                checked = cfg.proxyEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch { saveTelegram { it.copy(proxyEnabled = checked) } }
                                },
                                enabled = !cfg.enabled,
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_proxy_type)) },
                        supportingContent = {
                            Column {
                                Text(stringResource(R.string.setting_page_telegram_proxy_type_desc))
                                SingleChoiceSegmentedButtonRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                ) {
                                    listOf("SOCKS5", "HTTP").forEachIndexed { index, type ->
                                        SegmentedButton(
                                            shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                                            selected = cfg.proxyType == type,
                                            onClick = {
                                                scope.launch { saveTelegram { it.copy(proxyType = type) } }
                                            },
                                            enabled = !cfg.enabled,
                                        ) {
                                            Text(type)
                                        }
                                    }
                                }
                            }
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_proxy_host)) },
                        trailingContent = {
                            TextField(
                                value = proxyHostText,
                                onValueChange = { value ->
                                    proxyHostText = value
                                    scope.launch { saveTelegram { it.copy(proxyHost = value.trim()) } }
                                },
                                singleLine = true,
                                modifier = Modifier.width(200.dp),
                                enabled = !cfg.enabled,
                                shape = CircleShape,
                                colors = TextFieldDefaults.colors(
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    disabledIndicatorColor = Color.Transparent,
                                ),
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_proxy_port)) },
                        trailingContent = {
                            TextField(
                                value = proxyPortText,
                                onValueChange = { value ->
                                    val cleaned = value.filter { it.isDigit() }.take(5)
                                    proxyPortText = cleaned
                                    scope.launch {
                                        // 清空输入框即视为关闭代理（端口 0），非配置缺失兜底
                                        saveTelegram { it.copy(proxyPort = cleaned.toIntOrNull() ?: 0) } // ALLOW-DEFAULT-FILL: 空串=关闭代理
                                    }
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.width(120.dp),
                                enabled = !cfg.enabled,
                                shape = CircleShape,
                                colors = TextFieldDefaults.colors(
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    disabledIndicatorColor = Color.Transparent,
                                ),
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_proxy_username)) },
                        trailingContent = {
                            TextField(
                                value = proxyUsernameText,
                                onValueChange = { value ->
                                    proxyUsernameText = value
                                    scope.launch { saveTelegram { it.copy(proxyUsername = proxyUsernameText) } }
                                },
                                singleLine = true,
                                modifier = Modifier.width(200.dp),
                                enabled = !cfg.enabled,
                                shape = CircleShape,
                                colors = TextFieldDefaults.colors(
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    disabledIndicatorColor = Color.Transparent,
                                ),
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram_proxy_password)) },
                        supportingContent = {
                            SecretRefField(
                                value = proxyPasswordText,
                                onValueChange = { value ->
                                    proxyPasswordText = value
                                    scope.launch { saveTelegram { it.copy(proxyPassword = proxyPasswordText) } }
                                },
                                nameHint = "TELEGRAM_PROXY_PASSWORD",
                                typeHint = CredentialType.BASIC_AUTH,
                                singleLine = true,
                                enabled = !cfg.enabled,
                            )
                        },
                    )
                }
            }

            // Battery-optimization whitelist row. On OEM-aggressive ROMs the bot only stays
            // responsive when the screen is off if the app is exempted from Doze.
            item {
                BatteryOptimizationCard()
            }
        }
    }
}

/**
 * Surfaces whether the app is whitelisted from Doze battery optimizations and offers a
 * one-tap deep-link to the system prompt. Re-checks state on every onResume so returning
 * from system settings updates the row instantly.
 *
 * @param descriptionRes supporting text explaining why the exemption matters in this context.
 */
@Composable
internal fun BatteryOptimizationCard(
    descriptionRes: Int = R.string.setting_page_telegram_battery_desc,
) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs =
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumeTick++
            }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val whitelisted =
        remember(resumeTick) {
            me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
                .ignoresBatteryOptimizations(ctx)
        }

    val launcher =
        rememberSafeLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult(),
        ) { /* result ignored - re-checked via ON_RESUME */ }

    CardGroup(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
    ) {
        item(
            onClick = {
                if (whitelisted) {
                    toaster.show(resources.getString(R.string.setting_page_telegram_battery_already_ok))
                    return@item
                }
                val intent =
                    me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
                        .requestIgnoreBatteryOptimizationsIntent(ctx)
                try {
                    launcher.launch(intent)
                } catch (_: Throwable) {
                    // Some OEMs reject ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS; fall back
                    // to the system-wide list page where the user can find the app manually.
                    launcher.launch(
                        me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
                            .batteryOptimizationsListIntent(),
                    )
                }
            },
            headlineContent = {
                Text(
                    text =
                        if (whitelisted) {
                            stringResource(R.string.setting_page_telegram_battery_ok)
                        } else {
                            stringResource(R.string.setting_page_telegram_battery_needed)
                        },
                    style = MaterialTheme.typography.titleSmall,
                    color =
                        if (whitelisted) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                )
            },
            supportingContent = {
                Text(
                    text = stringResource(descriptionRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
    }
}
