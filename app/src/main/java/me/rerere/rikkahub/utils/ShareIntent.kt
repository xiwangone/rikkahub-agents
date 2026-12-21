package me.rerere.rikkahub.utils

import android.content.Intent
import android.net.Uri
import android.os.Build

private const val MAX_SHARED_IMAGES = 9

internal fun normalizeSharedUris(uris: List<String>): List<String> =
    uris.filter { it.isNotBlank() }.distinct().take(MAX_SHARED_IMAGES)

// 标准分享传的是 Uri Parcelable 而非 String；内部快捷方式链路传 String，两种都接受。
internal fun Intent.resolveSharedStreamUri(): String? {
    val uri =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }
    return uri?.toString() ?: getStringExtra(Intent.EXTRA_STREAM)
}

internal fun Intent.resolveSharedStreamUris(): List<String> {
    val uris =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        }
    return normalizeSharedUris(uris.orEmpty().map { it.toString() })
}

// 分享带 HTML 时转 Markdown 保留样式，否则用纯文本。
internal fun Intent.sharedTextAsMarkdown(): String {
    val html = getStringExtra(Intent.EXTRA_HTML_TEXT)
    if (!html.isNullOrBlank()) {
        val markdown = htmlToMarkdown(html)
        if (markdown.isNotBlank()) return markdown
    }
    return getStringExtra(Intent.EXTRA_TEXT).orEmpty()
}
