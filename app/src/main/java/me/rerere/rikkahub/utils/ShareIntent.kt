package me.rerere.rikkahub.utils

import android.content.Intent
import android.net.Uri
import android.os.Build

private const val MAX_SHARED_IMAGES = 9

internal fun normalizeSharedUris(uris: List<String>): List<String> =
    normalizeSharedStreams(uris).uris

/** Shared streams after de-duplication and the cap, plus how many were dropped by the cap. */
internal data class SharedStreams(val uris: List<String>, val droppedCount: Int)

internal fun normalizeSharedStreams(uris: List<String>): SharedStreams {
    val distinct = uris.filter { it.isNotBlank() }.distinct()
    return SharedStreams(
        uris = distinct.take(MAX_SHARED_IMAGES),
        droppedCount = (distinct.size - MAX_SHARED_IMAGES).coerceAtLeast(0),
    )
}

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

internal fun Intent.resolveSharedStreamUris(): SharedStreams {
    val uris =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        }
    return normalizeSharedStreams(uris.orEmpty().map { it.toString() })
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
