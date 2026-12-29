package me.rerere.rikkahub.ui.context

import androidx.compose.runtime.compositionLocalOf

/**
 * 当前内容所属的主工作区 ID。
 *
 * Markdown 里的图片与文件链接可能写作 Rootfs 绝对路径（如 `/workspace/out.png`），
 * 需要它才能解析到主工作区里的真实文件；未绑定工作区时为 null，路径原样交给 Coil。
 * 其他绑定工作区的文件不在界面里查找，提示词要求模型只写路径、不写链接。
 */
val LocalWorkspaceId = compositionLocalOf<String?> { null }

/**
 * Markdown 里的链接或图片地址指向主工作区文件时返回解码后的绝对路径，否则返回 null。
 *
 * `sandbox:/path` 是部分模型引用沙箱文件的习惯写法，总是当成工作区文件（没绑定工作区时
 * 由调用方提示原因）；`/path` 只在绑定了工作区时才算，`//host/path` 是协议相对地址不算。
 * Markdown 解析器会对地址做百分号编码（空格、中文等），所以这里解码并丢掉 query/fragment。
 *
 * 纯字符串处理、不依赖 android.net.Uri，方便 JVM 单测直接覆盖。
 */
internal fun workspaceFilePath(url: String, hasWorkspace: Boolean): String? {
    // 尖括号写法 `[x](</a b.html>)` 在部分解析器里 destination 文本带括号，一并剥掉
    val url = url.trim().removeSurrounding("<", ">")
    val rawPath = when {
        url.startsWith("sandbox:", ignoreCase = true) -> {
            val rest = url.substring("sandbox:".length)
            // sandbox://host/path 形式丢掉 authority，只留路径部分
            if (rest.startsWith("//")) {
                val authorityAndPath = rest.substring(2)
                if ('/' in authorityAndPath) "/" + authorityAndPath.substringAfter('/') else ""
            } else {
                rest
            }
        }

        hasWorkspace && url.startsWith("/") && !url.startsWith("//") -> url
        else -> return null
    }
    val path = rawPath.substringBefore('?').substringBefore('#')
    if (!path.startsWith("/")) return null
    return percentDecode(path)
}

/** 百分号解码（UTF-8）；`+` 是路径里的字面加号，不当空格；非法编码序列原样保留。 */
private fun percentDecode(value: String): String {
    if ('%' !in value) return value
    val bytes = java.io.ByteArrayOutputStream(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%' && i + 2 < value.length) {
            val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
            if (hex != null) {
                bytes.write(hex)
                i += 3
                continue
            }
        }
        bytes.write(c.toString().toByteArray(Charsets.UTF_8))
        i++
    }
    return bytes.toString(Charsets.UTF_8.name())
}
