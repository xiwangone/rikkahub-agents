package me.rerere.rikkahub.utils

import org.apache.commons.text.StringEscapeUtils
import java.net.URLConnection
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * 按文件名推断 MIME 类型。
 *
 * 不直接把原始文件名交给 [URLConnection.guessContentTypeFromName]：
 * Android 9/10 的实现在 '#' 位于最后一个 '.' 之前时会以负长度调用 substring，
 * 抛出 StringIndexOutOfBoundsException（#2346）。这里只把扩展名传进去。
 */
fun guessMimeTypeFromFileName(fileName: String): String {
    val ext = fileName.substringAfterLast('/').substringAfterLast('.', "").filter { it.isLetterOrDigit() }
    return ext.takeIf { it.isNotEmpty() }
        ?.let { URLConnection.guessContentTypeFromName("file.${it.lowercase()}") }
        ?: "application/octet-stream"
}

fun String.urlEncode(): String = URLEncoder.encode(this, "UTF-8")

fun String.urlDecode(): String = URLDecoder.decode(this, "UTF-8")

@OptIn(ExperimentalEncodingApi::class)
fun String.base64Encode(): String = Base64.encode(this.toByteArray())

@OptIn(ExperimentalEncodingApi::class)
fun String.base64Decode(): String = String(Base64.decode(this))

fun String.escapeHtml(): String = StringEscapeUtils.escapeHtml4(this)

fun String.unescapeHtml(): String = StringEscapeUtils.unescapeHtml4(this)

fun Number.toFixed(digits: Int = 0) = "%.${digits}f".format(this)

/**
 * 解析用户输入的小数，同时接受句点和逗号作小数点。
 *
 * 部分语言的数字键盘只给出逗号，而 [String.toFloatOrNull] 只认句点，
 * 这类输入会被误判为非法。仅用于用户手输的数值，不用于协议/文件格式解析。
 */
fun String.parseDecimalFloatOrNull(): Float? = replace(',', '.').toFloatOrNull()

/** [parseDecimalFloatOrNull] 的 Double 版本。 */
fun String.parseDecimalDoubleOrNull(): Double? = replace(',', '.').toDoubleOrNull()

fun String.applyPlaceholders(vararg placeholders: Pair<String, String>): String {
    var result = this
    for ((placeholder, replacement) in placeholders) {
        result = result.replace("{$placeholder}", replacement)
    }
    return result
}

fun Long.fileSizeToString(): String {
    if (this < 1024) return "$this B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = toDouble() / 1024.0
    var unitIndex = 0
    while (value >= 1024 && unitIndex < units.lastIndex) {
        value /= 1024.0
        unitIndex++
    }
    val precision =
        when {
            value >= 100 -> 0
            value >= 10 -> 1
            else -> 2
        }
    return "%.${precision}f %s".format(value, units[unitIndex])
}

/**
 * 以 K / M 展示 token 数（1K = 1,000，1M = 1,000,000）。
 *
 * 达到 100 万后进位到 M，避免出现 `1810K` 这类还要心算的数值；未达到时仍按 K 展示，
 * 与既有口径保持一致。整数不补小数位，非整数保留一位（如 `1.8M`、`174K`）。
 */
fun Long.formatK(): String {
    val (divisor, suffix) = if (this >= 1_000_000L) 1_000_000.0 to "M" else 1_000.0 to "K"
    val value = this / divisor
    return if (value == value.toLong().toDouble()) {
        "${value.toLong()}$suffix"
    } else {
        String.format(java.util.Locale.US, "%.1f%s", value, suffix)
    }
}

fun Int.formatNumber(): String {
    val absValue = kotlin.math.abs(this)
    val sign = if (this < 0) "-" else ""

    return when {
        absValue < 1000 -> {
            this.toString()
        }

        absValue < 1000000 -> {
            val value = absValue / 1000.0
            if (value == value.toInt().toDouble()) {
                "$sign${value.toInt()}K"
            } else {
                "$sign${value.toFixed(1)}K"
            }
        }

        absValue < 1000000000 -> {
            val value = absValue / 1000000.0
            if (value == value.toInt().toDouble()) {
                "$sign${value.toInt()}M"
            } else {
                "$sign${value.toFixed(1)}M"
            }
        }

        else -> {
            val value = absValue / 1000000000.0
            if (value == value.toInt().toDouble()) {
                "$sign${value.toInt()}B"
            } else {
                "$sign${value.toFixed(1)}B"
            }
        }
    }
}

fun Float.toFixed(digits: Int = 0) = "%.${digits}f".format(this)

fun Double.toFixed(digits: Int = 0) = "%.${digits}f".format(this)

/**
 * 提取字符串中所有引号内的内容
 * 支持多种引号类型：英文双引号 "..."、英文单引号 '...'、中文双引号 "..."、中文单引号 '...'、直角引号「…」、白直角引号『…』
 * @return 所有引号内内容的列表
 */
fun String.extractQuotedContent(): List<String> {
    val result = mutableListOf<String>()
    // 匹配多种引号类型
    val patterns =
        listOf(
            "\u201C([^\u201D]*?)\u201D", // 中文双引号
            "\u2018([^\u2019]*?)\u2019", // 中文单引号
            """"([^"]*?)"""", // 英文双引号
            """'([^']*?)'""", // 英文单引号
            """「([^」]*?)」""", // 直角引号
            """『([^』]*?)』""", // 白直角引号
        )
    for (pattern in patterns) {
        val regex = Regex(pattern)
        regex.findAll(this).forEach { matchResult ->
            val content = matchResult.groupValues[1]
            if (content.isNotBlank()) {
                result.add(content)
            }
        }
    }
    return result
}

/**
 * 提取字符串中所有引号内的内容并合并为一个字符串
 * @param separator 分隔符，默认为换行
 * @return 合并后的字符串，如果没有引号内容则返回 null
 */
fun String.extractQuotedContentAsText(separator: String = "\n"): String? {
    val contents = extractQuotedContent()
    return if (contents.isNotEmpty()) {
        contents.joinToString(separator)
    } else {
        null
    }
}

/**
 * 移除字符串中所有括号内的内容
 * 支持英文括号 (...) 和中文括号（...）
 * @return 移除括号内容后的字符串，如果全被移除则返回 null
 */
fun String.removeBracketedContent(): String? {
    val pattern = """\([^)]*?\)|（[^）]*?）""".toRegex()
    val result = pattern.replace(this, "").trim()
    return result.ifBlank { null }
}
