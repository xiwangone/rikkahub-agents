package me.rerere.rikkahub.ui.components.richtext

import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.View
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.components.webview.WEB_VIEW_ASSET_URL
import me.rerere.rikkahub.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.utils.escapeHtml
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.getActivity
import me.rerere.rikkahub.utils.toCssHex

private const val TAG = "Mermaid"

@Composable
fun Mermaid(
    code: String,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val darkMode = LocalDarkMode.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val activity = LocalActivity.current ?: context.getActivity()
    val toaster = LocalToaster.current
    val navController = LocalNavController.current
    var expanded by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    // The export bridge is visible to every frame in this WebView, so an
    // export is only honoured for the one request the native button just
    // issued. Unsolicited calls are dropped without touching the gallery.
    val exportPending = remember { AtomicBoolean(false) }
    val jsInterface =
        remember {
            MermaidInterface(
                onExportImage = { base64Image ->
                    if (!exportPending.compareAndSet(true, false)) {
                        AppLog.w(TAG, "Mermaid: unsolicited exportImage call dropped")
                        return@MermaidInterface
                    }
                    runCatching {
                        require(base64Image.isNotEmpty()) { "Empty mermaid image" }
                        require(base64Image.length <= MAX_MERMAID_BASE64_CHARS) {
                            "Mermaid image exceeds the export size budget"
                        }
                        val imageBytes = Base64.decode(base64Image, Base64.DEFAULT)
                        // Read only the dimensions first and enforce the
                        // pixel budget before allocating the full bitmap.
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, bounds)
                        require(
                            mermaidExportWithinBudget(
                                base64Length = base64Image.length,
                                width = bounds.outWidth,
                                height = bounds.outHeight,
                            ),
                        ) { "Mermaid image exceeds the export pixel budget" }
                        val bitmap =
                            requireNotNull(BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)) {
                                "Failed to decode mermaid image"
                            }
                        try {
                            context.exportImage(
                                activity,
                                bitmap,
                                "mermaid_${System.currentTimeMillis()}.png",
                            )
                        } finally {
                            bitmap.recycle()
                        }
                        toaster.show(
                            context.getString(R.string.mermaid_export_success),
                            type = ToastType.Success,
                        )
                    }.onFailure {
                        AppLog.d(TAG, "Mermaid: export image failed", it)
                        toaster.show(
                            context.getString(R.string.mermaid_export_failed),
                            type = ToastType.Error,
                        )
                    }
                },
            )
        }

    val html =
        remember(code, colorScheme, darkMode) {
            buildMermaidHtml(
                code = code,
                colorScheme = colorScheme,
            )
        }

    val webViewState =
        rememberWebViewState(
            data = html,
            baseUrl = WEB_VIEW_BASE_URL,
            mimeType = "text/html",
            encoding = "UTF-8",
            interfaces =
                mapOf(
                    "AndroidInterface" to jsInterface,
                ),
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            },
        )

    Column(
        modifier = modifier,
    ) {
        WebView(
            state = webViewState,
            modifier =
                Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .height(if (expanded) 560.dp else 200.dp),
        )

        if (activity != null) {
            Row(
                modifier =
                    Modifier
                        .align(Alignment.End)
                        .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(
                    onClick = { expanded = !expanded },
                ) {
                    Icon(
                        if (expanded) HugeIcons.ArrowUpDouble else HugeIcons.ArrowDownDouble,
                        contentDescription = stringResource(
                            if (expanded) R.string.mermaid_collapse else R.string.mermaid_expand,
                        ),
                    )
                }
                IconButton(
                    onClick = {
                        scope.launch {
                            val contentId = WebViewContentCache.storeAsync(context.cacheDir, html)
                            if (contentId == null) {
                                toaster.show(
                                    resources.getString(R.string.webview_preview_failed),
                                    type = ToastType.Error,
                                )
                            } else {
                                navController.navigate(Screen.WebView(contentId = contentId))
                            }
                        }
                    },
                ) {
                    Icon(
                        HugeIcons.View,
                        contentDescription = stringResource(R.string.code_block_preview),
                    )
                }
                IconButton(
                    onClick = {
                        exportPending.set(true)
                        webViewState.webView?.evaluateJavascript(
                            "exportSvgToPng();",
                            null,
                        )
                    },
                ) {
                    Icon(
                        HugeIcons.Download01,
                        contentDescription = stringResource(R.string.mermaid_export),
                    )
                }
            }
        }
    }
}

private class MermaidInterface(
    private val onExportImage: (String) -> Unit,
) {
    @JavascriptInterface
    fun exportImage(base64Image: String) {
        onExportImage(base64Image)
    }
}

private fun buildMermaidHtml(
    code: String,
    colorScheme: ColorScheme,
): String {
    val primaryColor = colorScheme.primaryContainer.toCssHex()
    val secondaryColor = colorScheme.secondaryContainer.toCssHex()
    val tertiaryColor = colorScheme.tertiaryContainer.toCssHex()
    val background = colorScheme.background.toCssHex()
    val surface = colorScheme.surface.toCssHex()
    val onPrimary = colorScheme.onPrimaryContainer.toCssHex()
    val onSecondary = colorScheme.onSecondaryContainer.toCssHex()
    val onTertiary = colorScheme.onTertiaryContainer.toCssHex()
    val onBackground = colorScheme.onBackground.toCssHex()
    val errorColor = colorScheme.error.toCssHex()
    val onErrorColor = colorScheme.onError.toCssHex()

    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=1024">
            <script src="${WEB_VIEW_ASSET_URL}/html/mermaid.min.js"></script>
            <style>
                body {
                    margin: 0;
                    padding: 0;
                    display: flex;
                    justify-content: center;
                    background-color: $background;
                }
                .mermaid {
                    padding: 8px;
                    width: fit-content;
                    min-width: 100%;
                }
                .mermaid svg {
                    background: transparent !important;
                }
            </style>
        </head>
        <body>
            <pre class="mermaid">
                ${code.escapeHtml()}
            </pre>
            <script>
              mermaid.initialize({
                    startOnLoad: true,
                    theme: 'base',
                    themeVariables: {
                        primaryColor: '$primaryColor',
                        primaryTextColor: '$onPrimary',
                        primaryBorderColor: '$primaryColor',

                        secondaryColor: '$secondaryColor',
                        secondaryTextColor: '$onSecondary',
                        secondaryBorderColor: '$secondaryColor',

                        tertiaryColor: '$tertiaryColor',
                        tertiaryTextColor: '$onTertiary',
                        tertiaryBorderColor: '$tertiaryColor',

                        background: '$background',
                        mainBkg: '$primaryColor',
                        secondBkg: '$secondaryColor',

                        lineColor: '$onBackground',
                        textColor: '$onBackground',

                        nodeBkg: '$surface',
                        nodeBorder: '$primaryColor',
                        clusterBkg: '$surface',
                        clusterBorder: '$primaryColor',

                        actorBorder: '$primaryColor',
                        actorBkg: '$surface',
                        actorTextColor: '$onBackground',
                        actorLineColor: '$primaryColor',

                        taskBorderColor: '$primaryColor',
                        taskBkgColor: '$primaryColor',
                        taskTextLightColor: '$onPrimary',
                        taskTextDarkColor: '$onBackground',

                        labelColor: '$onBackground',
                        errorBkgColor: '$errorColor',
                        errorTextColor: '$onErrorColor'
                    }
              });

              window.exportSvgToPng = function() {
                try {
                    const svgElement = document.querySelector('.mermaid svg');
                    if (!svgElement) {
                        AndroidInterface.exportImage('');
                        return;
                    }

                    const canvas = document.createElement('canvas');
                    const ctx = canvas.getContext('2d');

                    const svgRect = svgElement.getBoundingClientRect();
                    const width = svgRect.width;
                    const height = svgRect.height;
                    if (!(width > 0) || !(height > 0)) {
                        AndroidInterface.exportImage('');
                        return;
                    }

                    var scaleFactor = window.devicePixelRatio * 2;
                    // Keep the canvas inside the native pixel budget:
                    // shrink the scale instead of allocating an unbounded
                    // bitmap for a very large diagram.
                    var maxPixels = $MAX_MERMAID_PIXELS;
                    var maxSide = $MAX_MERMAID_SIDE_PX;
                    if (width * scaleFactor > maxSide) scaleFactor = maxSide / width;
                    if (height * scaleFactor > maxSide) scaleFactor = Math.min(scaleFactor, maxSide / height);
                    if (width * height * scaleFactor * scaleFactor > maxPixels) {
                        scaleFactor = Math.sqrt(maxPixels / (width * height));
                    }
                    canvas.width = Math.max(1, Math.floor(width * scaleFactor));
                    canvas.height = Math.max(1, Math.floor(height * scaleFactor));

                    const svgXml = new XMLSerializer().serializeToString(svgElement);
                    const svgBase64 = btoa(unescape(encodeURIComponent(svgXml)));

                    const img = new Image();
                    img.onload = function() {
                        ctx.fillStyle = '$background';
                        ctx.fillRect(0, 0, canvas.width, canvas.height);
                        ctx.drawImage(img, 0, 0, canvas.width, canvas.height);

                        ctx.font = '14px Arial';
                        ctx.fillStyle = '$onBackground';

                        const pngBase64 = canvas.toDataURL('image/png').split(',')[1];
                        AndroidInterface.exportImage(pngBase64);
                    };
                    img.onerror = function(e) {
                        AndroidInterface.exportImage('');
                    }
                    img.src = 'data:image/svg+xml;base64,' + svgBase64;
                } catch (e) {
                    AndroidInterface.exportImage('');
                }
              };
            </script>
        </body>
        </html>
        """.trimIndent()
}

/** Export budgets: encoded length, per-side pixels, and total pixels. */
internal const val MAX_MERMAID_BASE64_CHARS = 24 * 1024 * 1024
internal const val MAX_MERMAID_SIDE_PX = 8192
internal const val MAX_MERMAID_PIXELS = 16 * 1024 * 1024

/** True when an exported image fits the length and pixel budgets. */
internal fun mermaidExportWithinBudget(base64Length: Int, width: Int, height: Int): Boolean {
    if (base64Length <= 0 || base64Length > MAX_MERMAID_BASE64_CHARS) return false
    if (width <= 0 || height <= 0) return false
    if (width > MAX_MERMAID_SIDE_PX || height > MAX_MERMAID_SIDE_PX) return false
    return width.toLong() * height.toLong() <= MAX_MERMAID_PIXELS.toLong()
}
