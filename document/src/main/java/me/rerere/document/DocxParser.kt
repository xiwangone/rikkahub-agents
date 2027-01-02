package me.rerere.document

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

// Whole-document cap, matching the EPUB total cap: downstream use is a prompt-sized
// extract, not a full dump. Text past the cap is cut and marked instead of silently
// dropped or held in memory without bound.
private const val MAX_TOTAL_CHARS = 5_000_000

// List levels come straight from the document XML and drive a repeat() that
// allocates the indent string before the total cap is checked, so an
// out-of-range level must be clamped at parse time. Real documents stay
// well under this; the bound only stops a crafted level from allocating
// an indent proportional to its claimed value.
private const val MAX_LIST_INDENT_LEVEL = 20
private const val MAX_TABLE_CELLS = 50_000

private data class ListInfo(
    val level: Int,
    val isNumbered: Boolean,
    val number: Int,
)

private data class ParagraphProperties(
    val listInfo: ListInfo?,
    val headingLevel: Int,
)

object DocxParser {
    fun parse(file: File): String {
        return try {
            // Look the entry up by name: a sequential scan would have to inflate every
            // entry ahead of document.xml first, so a junk entry planted before it could
            // burn unbounded CPU before parsing even starts.
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("word/document.xml")
                    ?: return "Unable to find document content in DOCX file"
                zip.getInputStream(entry).use { parseDocumentXml(it) }
            }
        } catch (e: IOException) {
            "Error parsing DOCX file: ${e.message}"
        }
    }

    /** Append at most up to the document cap. Returns true when the cap was reached. */
    private fun appendBounded(
        result: StringBuilder,
        text: String,
        limit: Int = MAX_TOTAL_CHARS,
    ): Boolean {
        if (result.length >= limit) return true
        result.append(text, 0, minOf(text.length, limit - result.length))
        return result.length >= limit
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // 有意宽 catch：畸形 DOCX 里单个段落/表格解析失败只丢该块、不能丢整篇；解析器实现抛出的 RuntimeException 类型不可枚举，收窄会漏接。
    private fun parseDocumentXml(inputStream: InputStream): String =
        try {
            val factory = XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = true
            val parser = factory.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(inputStream, "UTF-8")

            val result = StringBuilder()
            var inBody = false
            var truncated = false

            while (parser.eventType != XmlPullParser.END_DOCUMENT && !truncated) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "body" -> inBody = true
                            // One malformed paragraph/table must not lose the whole
                            // document: drop just that block and mark it, like EPUB
                            // drops only the failing chapter.
                            "p" -> if (inBody) {
                                val before = result.length
                                try {
                                    processParagraph(parser, result)
                                } catch (e: Exception) {
                                    result.setLength(before)
                                    result.append("[Error: skipped a paragraph that could not be parsed]\n\n")
                                }
                            }
                            "tbl" -> if (inBody) {
                                val before = result.length
                                try {
                                    processTable(parser, result)
                                } catch (e: Exception) {
                                    result.setLength(before)
                                    result.append("[Error: skipped a table that could not be parsed]\n\n")
                                }
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        if (parser.name == "body") inBody = false
                    }
                }
                parser.next()
                if (result.length >= MAX_TOTAL_CHARS) {
                    result.append("\n[Truncated: showing first $MAX_TOTAL_CHARS characters]")
                    truncated = true
                }
            }

            result.toString().trim()
        } catch (e: Exception) {
            "Error parsing document XML: ${e.message}"
        }

    private fun processParagraph(
        parser: XmlPullParser,
        result: StringBuilder,
    ) {
        val paragraphStartDepth = parser.depth
        val paragraphContent = StringBuilder()
        var listInfo: ListInfo? = null
        var headingLevel = 0

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "r" -> {
                            extractRunText(parser, paragraphContent)
                        }

                        "pPr" -> {
                            val props = extractParagraphProperties(parser)
                            listInfo = props.listInfo
                            headingLevel = props.headingLevel
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "p" && parser.depth == paragraphStartDepth) {
                        break
                    }
                }
            }
        }

        val paragraphText = paragraphContent.toString().trim()
        if (paragraphText.isNotBlank()) {
            when {
                listInfo != null -> {
                    val indent = "  ".repeat(listInfo.level)
                    val marker = if (listInfo.isNumbered) "${listInfo.number}. " else "- "
                    appendBounded(result, "$indent$marker$paragraphText\n")
                }

                headingLevel > 0 -> {
                    val headingPrefix = "#".repeat(headingLevel)
                    appendBounded(result, "$headingPrefix $paragraphText\n\n")
                }

                else -> {
                    appendBounded(result, "$paragraphText\n\n")
                }
            }
        }
    }

    private fun extractRunText(
        parser: XmlPullParser,
        result: StringBuilder,
        maxChars: Int = MAX_TOTAL_CHARS,
    ) {
        val runStartDepth = parser.depth
        var isBold = false
        var isItalic = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "rPr" -> {
                            val formatting = extractFormatting(parser)
                            isBold = formatting.first
                            isItalic = formatting.second
                        }

                        "t" -> {
                            parser.next()
                            if (parser.eventType == XmlPullParser.TEXT) {
                                var text = parser.text ?: ""

                                // Apply markdown formatting
                                text =
                                    when {
                                        isBold && isItalic -> "***$text***"
                                        isBold -> "**$text**"
                                        isItalic -> "*$text*"
                                        else -> text
                                    }

                                // A single run must not grow the paragraph buffer past the
                                // document cap; later runs are still consumed so the parser
                                // stays positioned at the end of the run.
                                if (result.length < maxChars) {
                                    result.append(text.take(maxChars - result.length))
                                }
                            }
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "r" && parser.depth == runStartDepth) {
                        break
                    }
                }
            }
        }
    }

    private fun processTable(
        parser: XmlPullParser,
        result: StringBuilder,
    ) {
        val tableStartDepth = parser.depth
        val rows = mutableListOf<List<String>>()
        var tableChars = 0
        var tableCells = 0
        var hitTableCap = false
        val tableContentLimit = (MAX_TOTAL_CHARS - result.length).coerceAtLeast(0)
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "tr") {
                        val cellsRemaining = MAX_TABLE_CELLS - tableCells
                        if (cellsRemaining <= 0) {
                            hitTableCap = true
                            break
                        }
                        val cells = extractTableRow(
                            parser,
                            (tableContentLimit - tableChars).coerceAtLeast(0),
                            cellsRemaining,
                        )
                        if (cells.isNotEmpty()) {
                            rows.add(cells)
                            tableCells += cells.size
                            tableChars += cells.sumOf { it.length }
                        }
                        if (tableCells >= MAX_TABLE_CELLS || tableChars >= tableContentLimit) {
                            hitTableCap = true
                            break
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "tbl" && parser.depth == tableStartDepth) {
                        break
                    }
                }
            }
        }
        if (hitTableCap) {
            // Skip the rest of this table so its remaining cells are not re-read as
            // top-level paragraphs by the caller.
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.END_TAG &&
                    parser.name == "tbl" && parser.depth == tableStartDepth
                ) {
                    break
                }
            }
        }
        // Keep both the source-cell buffer and rendered Markdown bounded. Formatting
        // adds bytes beyond the source text, so the render has its own remaining cap.
        val renderLimit = (MAX_TOTAL_CHARS - result.length).coerceAtLeast(0)
        val tableText = StringBuilder()
        if (rows.isNotEmpty()) {
            val maxCols = rows.maxOfOrNull { it.size } ?: 0
            for ((index, row) in rows.withIndex()) {
                appendBounded(tableText, "| ", renderLimit)
                for (colIndex in 0 until maxCols) {
                    val cellContent = if (colIndex < row.size) row[colIndex] else ""
                    appendBounded(tableText, cellContent, renderLimit)
                    appendBounded(tableText, " | ", renderLimit)
                    if (tableText.length >= renderLimit) break
                }
                appendBounded(tableText, "\n", renderLimit)
                if (index == 0) {
                    appendBounded(tableText, "| ", renderLimit)
                    repeat(maxCols) {
                        appendBounded(tableText, "--- | ", renderLimit)
                    }
                    appendBounded(tableText, "\n", renderLimit)
                }
                if (tableText.length >= renderLimit) break
            }
        }
        appendBounded(tableText, "\n", renderLimit)
        if (hitTableCap) appendBounded(tableText, "[Truncated table]\n", renderLimit)
        appendBounded(result, tableText.toString())
    }
    private fun extractTableRow(
        parser: XmlPullParser,
        maxChars: Int,
        maxCells: Int,
    ): List<String> {
        val rowStartDepth = parser.depth
        val cells = mutableListOf<String>()
        var chars = 0
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "tc" && parser.depth == rowStartDepth + 1 &&
                        cells.size < maxCells
                    ) {
                        val cellText = extractCellText(
                            parser,
                            (maxChars - chars).coerceAtLeast(0),
                        )
                        cells.add(cellText)
                        chars += cellText.length
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "tr" && parser.depth == rowStartDepth) {
                        break
                    }
                }
            }
        }
        return cells
    }
    private fun extractCellText(parser: XmlPullParser, maxChars: Int): String {
        val cellStartDepth = parser.depth
        val result = StringBuilder()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "p") {
                        val remaining = (maxChars - result.length).coerceAtLeast(0)
                        val paragraphText = extractCellParagraphText(parser, remaining)
                        appendBounded(result, paragraphText, maxChars)
                        if (result.isNotEmpty() && result.length < maxChars) {
                            appendBounded(result, " ", maxChars)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "tc" && parser.depth == cellStartDepth) {
                        break
                    }
                }
            }
        }
        return result.toString().trim()
    }
    private fun extractCellParagraphText(parser: XmlPullParser, maxChars: Int): String {
        val paragraphStartDepth = parser.depth
        val result = StringBuilder()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "r") {
                        extractRunText(parser, result, maxChars)
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "p" && parser.depth == paragraphStartDepth) {
                        break
                    }
                }
            }
        }
        return result.toString().trim()
    }
    private fun extractParagraphProperties(parser: XmlPullParser): ParagraphProperties {
        val pPrStartDepth = parser.depth
        var listLevel = 0
        var isNumbered = false
        var headingLevel = 0

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "pStyle" -> {
                            val styleVal = parser.getAttributeValue(null, "val")
                            if (styleVal?.startsWith("Heading") == true || styleVal?.startsWith("heading") == true) {
                                headingLevel = styleVal.lastOrNull()?.digitToIntOrNull() ?: 1
                            }
                        }

                        "numPr" -> {
                            val numPrStartDepth = parser.depth
                            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                                when (parser.eventType) {
                                    XmlPullParser.START_TAG -> {
                                        when (parser.name) {
                                            "ilvl" -> {
                                                listLevel =
                                                    (parser.getAttributeValue(null, "val")?.toIntOrNull() ?: 0)
                                                        .coerceIn(0, MAX_LIST_INDENT_LEVEL)
                                            }

                                            "numId" -> {
                                                isNumbered = parser.getAttributeValue(null, "val") != null
                                            }
                                        }
                                    }

                                    XmlPullParser.END_TAG -> {
                                        if (parser.name == "numPr" && parser.depth == numPrStartDepth) break
                                    }
                                }
                            }
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "pPr" && parser.depth == pPrStartDepth) {
                        break
                    }
                }
            }
        }

        val listInfo =
            if (listLevel > 0 || isNumbered) {
                ListInfo(level = listLevel, isNumbered = isNumbered, number = 1)
            } else {
                null
            }

        return ParagraphProperties(listInfo = listInfo, headingLevel = headingLevel)
    }
}

private fun extractFormatting(parser: XmlPullParser): Pair<Boolean, Boolean> {
    val rPrStartDepth = parser.depth
    var isBold = false
    var isItalic = false

    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        when (parser.eventType) {
            XmlPullParser.START_TAG -> {
                when (parser.name) {
                    "b" -> isBold = true
                    "i" -> isItalic = true
                }
            }

            XmlPullParser.END_TAG -> {
                if (parser.name == "rPr" && parser.depth == rPrStartDepth) {
                    break
                }
            }
        }
    }

    return Pair(isBold, isItalic)
}
