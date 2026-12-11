package me.rerere.rikkahub.utils

import com.github.difflib.DiffUtils
import com.github.difflib.UnifiedDiffUtils

private const val DEFAULT_CONTEXT_LINES = 3

/**
 * 生成 [oldText] 到 [newText] 的 unified diff 文本, 内容相同时返回 null
 *
 * [path] / [newPath] 是 diff 头部的两侧标签：同文件对比时留空 [newPath] 即可；
 * 两个不同文件对比时分别传入，否则头部会显示同一个路径（易被误读成"方向反了"）。
 */
fun generateUnifiedDiff(
    oldText: String,
    newText: String,
    path: String,
    contextLines: Int = DEFAULT_CONTEXT_LINES,
    newPath: String = path,
): String? {
    if (oldText == newText) return null
    // 空文本按「无行」处理：Kotlin 的 "".lines() 返回 [""]（含一个空串元素），
    // 直接使用会让 diff 里凭空多出一行增/删（新增文件出现一条红色空行、
    // 删除文件出现一条绿色空行），既错误又影响红绿判读。
    val oldLines = if (oldText.isEmpty()) emptyList() else oldText.lines()
    val newLines = if (newText.isEmpty()) emptyList() else newText.lines()
    val patch = DiffUtils.diff(oldLines, newLines)
    if (patch.deltas.isEmpty()) return null
    return UnifiedDiffUtils
        .generateUnifiedDiff("a/$path", "b/$newPath", oldLines, patch, contextLines)
        .joinToString("\n")
}

/** unified diff 单行的类别（按 hunk 状态判定，不只看前缀）。 */
internal enum class DiffLineKind { HEADER, HUNK, ADDED, REMOVED, CONTEXT, OTHER }

private val HUNK_HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")

/**
 * 逐行判定 unified diff 的行类别。
 *
 * 文件头 `---`/`+++` 只在 hunk 之外成立：hunk 体内以 `+++`/`---` 开头的行是
 * 内容本身以 `++`/`--` 开头的新增/删除行，只看前缀会把它们误判成文件头
 * （计数少计、提取正文丢行）。按 `@@` 头声明的旧/新行数跟踪 hunk 剩余量，
 * 剩余量耗尽后才重新认文件头，多文件 diff 同样成立。无 hunk 头的片段按
 * 前缀判定（与旧口径一致）。
 */
internal fun classifyDiffLines(diff: String): List<Pair<String, DiffLineKind>> {
    var remainingOld = 0
    var remainingNew = 0
    return diff.lines().map { line ->
        val inHunk = remainingOld > 0 || remainingNew > 0
        when {
            // 新 hunk 头优先于 inHunk 判定：前一个 hunk 声明的行数比实际内容多时
            // （手写或拼接的 diff 常见），不重开就会把后续文件头当成 hunk 内容。
            line.startsWith("@@") -> {
                val match = HUNK_HEADER.find(line)
                remainingOld = match?.groupValues?.get(2)?.toIntOrNull() ?: 1
                remainingNew = match?.groupValues?.get(4)?.toIntOrNull() ?: 1
                line to DiffLineKind.HUNK
            }

            inHunk && line.startsWith("+") -> {
                remainingNew = (remainingNew - 1).coerceAtLeast(0)
                line to DiffLineKind.ADDED
            }

            inHunk && line.startsWith("-") -> {
                remainingOld = (remainingOld - 1).coerceAtLeast(0)
                line to DiffLineKind.REMOVED
            }

            inHunk && line.startsWith("\\") -> line to DiffLineKind.OTHER

            inHunk -> {
                remainingOld = (remainingOld - 1).coerceAtLeast(0)
                remainingNew = (remainingNew - 1).coerceAtLeast(0)
                line to DiffLineKind.CONTEXT
            }

            line.startsWith("+++") || line.startsWith("---") -> line to DiffLineKind.HEADER

            line.startsWith("+") -> line to DiffLineKind.ADDED

            line.startsWith("-") -> line to DiffLineKind.REMOVED

            else -> line to DiffLineKind.OTHER
        }
    }
}

/** unified diff 的增删行数（added to removed），文件头不计、hunk 体内 `+++foo` 计新增。 */
internal fun diffLineCounts(diff: String): Pair<Int, Int> {
    var added = 0
    var removed = 0
    classifyDiffLines(diff).forEach { (_, kind) ->
        when (kind) {
            DiffLineKind.ADDED -> added++
            DiffLineKind.REMOVED -> removed++
            else -> {}
        }
    }
    return added to removed
}

/** unified diff 的新增行正文（去掉行首 `+`），hunk 体内 `+++foo` 保留为 `++foo`。 */
internal fun diffAddedLines(diff: String): List<String> =
    classifyDiffLines(diff)
        .filter { it.second == DiffLineKind.ADDED }
        .map { it.first.removePrefix("+") }
