package me.rerere.rikkahub.ui.pages.webview

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Bug01
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.network.NetworkRoute
import me.rerere.rikkahub.data.network.NetworkScope
import me.rerere.rikkahub.data.network.WebViewProxy
import me.rerere.rikkahub.data.network.resolveProxyPasswordForAuth
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.WebViewContentLoad
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebViewPage(
    url: String,
    contentId: String,
) {
    val context = LocalContext.current
    // Browser route: apply the current browser scope's proxy to the app-wide
    // WebView proxy override when the page opens. A route change while the page
    // is open only takes effect on the next open (the override is app-wide).
    val settingsStore = koinInject<SettingsStore>()
    // The page loads only after the proxy override is confirmed in effect,
    // so the first request cannot leave through the previous route. When a
    // proxy route is selected but the platform cannot apply it, the page
    // shows that instead of silently going direct.
    var proxyState by remember { mutableStateOf<ProxyGateState>(ProxyGateState.Applying) }
    LaunchedEffect(Unit) {
        val net = settingsStore.settingsFlow.value.networkSetting
        val route = net.routing.resolveRoute(scope = NetworkScope.BROWSER)
        val applied = WebViewProxy.applyAndAwait(
            route = route,
            proxyUrl = net.proxyUrl,
            proxyUsername = net.proxyUsername,
            proxyPassword = resolveProxyPasswordForAuth(net.proxyPassword),
        )
        proxyState = if (!applied && route == NetworkRoute.PROXY) {
            ProxyGateState.Unsupported
        } else {
            ProxyGateState.Ready
        }
    }
    // Cached HTML is read on the IO dispatcher; missing, oversized and
    // unreadable entries stay distinct so the page can explain itself.
    val contentLoad by produceState<WebViewContentLoad?>(initialValue = null, contentId) {
        value = withContext(Dispatchers.IO) {
            WebViewContentCache.loadResult(context.cacheDir, contentId)
        }
    }
    val content = (contentLoad as? WebViewContentLoad.Found)?.content.orEmpty()
    val state =
        if (url.isNotEmpty()) {
            rememberWebViewState(
                url = url,
                settings = {
                    builtInZoomControls = true
                    displayZoomControls = false
                    useWideViewPort = true
                    loadWithOverviewMode = true
                },
            )
        } else {
            rememberWebViewState(
                data = content,
                baseUrl = WEB_VIEW_BASE_URL,
                mimeType = "text/html",
                settings = {
                    builtInZoomControls = true
                    displayZoomControls = false
                    useWideViewPort = true
                    loadWithOverviewMode = true
                },
            )
        }

    var showDropdown by remember { mutableStateOf(false) }
    var showConsoleSheet by remember { mutableStateOf(false) }
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)

    BackHandler(state.canGoBack) {
        state.goBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text =
                            state.pageTitle?.takeIf { it.isNotEmpty() } ?: state.currentUrl
                                ?: "",
                        maxLines = 1,
                        style = MaterialTheme.typography.titleSmall,
                    )
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    IconButton(onClick = { state.reload() }) {
                        Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.accessibility_refresh_page))
                    }

                    IconButton(
                        onClick = { state.goForward() },
                        enabled = state.canGoForward,
                    ) {
                        Icon(HugeIcons.ArrowRight01, contentDescription = stringResource(R.string.accessibility_forward))
                    }

                    val urlHandler = LocalUriHandler.current
                    IconButton(
                        onClick = { showDropdown = true },
                    ) {
                        Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.accessibility_more_options))

                        DropdownMenu(
                            expanded = showDropdown,
                            onDismissRequest = { showDropdown = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.webview_open_in_browser)) },
                                leadingIcon = { Icon(HugeIcons.Earth, contentDescription = null) },
                                onClick = {
                                    showDropdown = false
                                    state.currentUrl?.let { url ->
                                        if (url.isNotBlank()) {
                                            urlHandler.openUri(url)
                                        }
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.webview_console_logs)) },
                                leadingIcon = { Icon(HugeIcons.Bug01, contentDescription = null) },
                                onClick = {
                                    showDropdown = false
                                    showConsoleSheet = true
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        val contentErrorRes = when {
            url.isNotEmpty() -> null
            contentLoad == WebViewContentLoad.Missing -> R.string.webview_preview_missing
            contentLoad == WebViewContentLoad.TooLarge ||
                contentLoad == WebViewContentLoad.Failed -> R.string.webview_preview_failed
            else -> null
        }
        when {
            proxyState == ProxyGateState.Applying ||
                (url.isEmpty() && contentLoad == null) -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentAlignment = androidx.compose.ui.Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            proxyState == ProxyGateState.Unsupported -> {
                Text(
                    text = stringResource(
                        R.string.setting_page_network_routing_webview_unsupported,
                    ),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(16.dp),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            contentErrorRes != null -> {
                Text(
                    text = stringResource(contentErrorRes),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(16.dp),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            else -> {
                WebView(
                    state = state,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(padding),
                )
            }
        }
    }

    if (showConsoleSheet) {
        ModalBottomSheet(
            onDismissRequest = { showConsoleSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
            ) {
                Text(
                    text = stringResource(R.string.webview_console_logs),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(bottom = 16.dp),
                )

                SelectionContainer {
                    LazyColumn {
                        items(state.consoleMessages) { message ->
                            Text(
                                text =
                                    "${message.messageLevel().name}: ${message.message()}\n" +
                                        "Source: ${message.sourceId()}:${message.lineNumber()}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetbrainsMono,
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                color =
                                    when (message.messageLevel().name) {
                                        "ERROR" -> MaterialTheme.colorScheme.error
                                        "WARNING" -> MaterialTheme.colorScheme.secondary
                                        else -> MaterialTheme.colorScheme.onSurface
                                    },
                            )
                        }
                    }
                }

                if (state.consoleMessages.isEmpty()) {
                    Text(
                        text = stringResource(R.string.webview_console_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
}

/** Whether the browser proxy override is confirmed before the page loads. */
private enum class ProxyGateState { Applying, Ready, Unsupported }
