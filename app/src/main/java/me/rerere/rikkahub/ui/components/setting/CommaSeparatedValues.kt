package me.rerere.rikkahub.ui.components.setting

/**
 * 逗号分隔列表解析：按分隔符切分、去每项首尾空白、去掉空项。
 *
 * 调用点是“输入框的值由解析后的列表反推出来”的字段（如工具白名单、ASR 热词）：
 * 逐键解析会让分隔符本身被吃掉（刚打出逗号就消失，多个词根本输不进去），
 * 所以输入框用 [DeferredTextField] 显示原文、失焦提交时再调它解析。
 */
fun parseCommaSeparatedValues(
    raw: String,
    delimiters: CharArray = charArrayOf(',', '\n'),
): List<String> {
    var parts = listOf(raw)
    for (delimiter in delimiters) {
        parts = parts.flatMap { it.split(delimiter) }
    }
    return parts.map { it.trim() }.filter { it.isNotEmpty() }
}
