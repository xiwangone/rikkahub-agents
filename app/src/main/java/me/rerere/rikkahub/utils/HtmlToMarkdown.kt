package me.rerere.rikkahub.utils

/**
 * 富文本 HTML 转 Markdown：粘贴、分享、剪贴板进来的样式文本转成 Markdown
 * 塞输入框，发送后由消息气泡的 Markdown 渲染呈现。不做富文本编辑器。
 * 只处理常见标签，未知标签剥掉保留文本；脚本/样式内容整段丢弃。
 */
fun htmlToMarkdown(html: String): String {
    var text = html
        .replace(Regex("(?is)<(script|style|head)[^>]*>.*?</\\1>"), "")
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)<hr\\s*/?>"), "\n\n---\n\n")
    // 链接与图片先处理，属性里可能带其它标签字符。
    text = text.replace(Regex("(?is)<a\\s[^>]*href\\s*=\\s*\"([^\"]*)\"[^>]*>(.*?)</a>")) { m ->
        val href = decodeHtmlEntities(m.groupValues[1]).trim()
        val label = stripTags(m.groupValues[2]).trim().ifEmpty { href }
        if (href.isEmpty() || href == label) label else "[$label]($href)"
    }
    text = text.replace(Regex("(?is)<img\\s[^>]*>")) { m ->
        val tag = m.value
        val src = Regex("(?i)src\\s*=\\s*\"([^\"]*)\"").find(tag)?.groupValues?.get(1).orEmpty()
        val alt = Regex("(?i)alt\\s*=\\s*\"([^\"]*)\"").find(tag)?.groupValues?.get(1).orEmpty()
        if (src.isEmpty()) "" else "![${decodeHtmlEntities(alt)}](${decodeHtmlEntities(src)})"
    }
    for (level in 1..6) {
        text = text.replace(Regex("(?is)<h$level[^>]*>(.*?)</h$level>")) { m ->
            "\n\n" + "#".repeat(level) + " " + stripTags(m.groupValues[1]).trim() + "\n\n"
        }
    }
    text = text
        .replace(Regex("(?is)<pre[^>]*>(.*?)</pre>")) { m ->
            "\n\n```\n" + decodeHtmlEntities(stripTags(m.groupValues[1])).trim('\n') + "\n```\n\n"
        }
        .replace(Regex("(?is)<code[^>]*>(.*?)</code>")) { m ->
            "`" + stripTags(m.groupValues[1]).trim() + "`"
        }
        .replace(Regex("(?is)<(strong|b)[^>]*>(.*?)</\\1>")) { m ->
            "**" + stripTags(m.groupValues[2]).trim() + "**"
        }
        .replace(Regex("(?is)<(em|i)[^>]*>(.*?)</\\1>")) { m ->
            "*" + stripTags(m.groupValues[2]).trim() + "*"
        }
        .replace(Regex("(?is)<(del|s|strike)[^>]*>(.*?)</\\1>")) { m ->
            "~~" + stripTags(m.groupValues[2]).trim() + "~~"
        }
        .replace(Regex("(?is)<blockquote[^>]*>(.*?)</blockquote>")) { m ->
            "\n\n" + stripTags(m.groupValues[1]).trim().lines()
                .joinToString("\n") { "> $it" } + "\n\n"
        }
    // 列表：li 逐项，ol 编号按出现顺序粗排（嵌套列表不区分层级）。
    var orderedIndex = 0
    text = text.replace(Regex("(?is)<ol[^>]*>")) { orderedIndex = 0; "\n" }
    text = text.replace(Regex("(?is)<li[^>]*>(.*?)</li>")) { m ->
        "\n- " + stripTags(m.groupValues[1]).trim()
    }
    text = text
        .replace(Regex("(?i)</(p|div|ul|ol|table|tr)>"), "\n\n")
        .replace(Regex("(?i)<(p|div|ul|table)[^>]*>"), "\n\n")
        .replace(Regex("(?i)</t[dh]>"), " | ")
        .replace(Regex("(?i)<t[dh][^>]*>"), "| ")
    text = stripTags(text)
    text = decodeHtmlEntities(text)
    return text
        .lines().joinToString("\n") { it.trimEnd() }
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}

private fun stripTags(html: String): String =
    html.replace(Regex("<[^>]+>"), "")

private fun decodeHtmlEntities(text: String): String {
    var result = text
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
    result = result.replace(Regex("&#(\\d+);")) { m ->
        m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
    }
    result = result.replace(Regex("&#x([0-9a-fA-F]+);")) { m ->
        m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
    }
    return result.replace("&amp;", "&")
}
