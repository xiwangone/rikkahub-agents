package me.rerere.document

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

// Deck caps, matching the EPUB/document totals: downstream use is a prompt-sized
// extract, not a full dump. Text past the cap is cut and marked instead of silently
// dropped or held in memory without bound.
private const val MAX_SLIDES = 500
private const val MAX_TOTAL_CHARS = 5_000_000
private const val MAX_SLIDE_CHARS = 1_000_000
private const val MAX_NOTES_CHARS = 1_000_000
private const val MAX_TABLE_CELLS = 50_000

// Bullet levels come straight from the slide XML and drive a repeat() that
// allocates the indent string before the slide cap is checked, so an
// out-of-range level must be clamped at parse time. Real decks stay well
// under this; the bound only stops a crafted level from allocating an
// indent proportional to its claimed value.
private const val MAX_BULLET_INDENT_LEVEL = 20

private val SLIDE_NAME_RE = Regex("ppt/slides/slide\\d+\\.xml")

object PptxParser {
    @Suppress("TooGenericExceptionCaught") // 有意宽 catch：损坏的 PPTX（zip/解析）抛出的异常类型不可枚举；失败只返回错误串，不能崩。
    fun parse(file: File): String {
        return try {
            ZipFile(file).use { zipFile ->
                // Stream the entry table instead of materialising it: a zip with a
                // huge entry count must not be fully listed before filtering.
                val slideEntries = zipFile
                    .entries()
                    .asSequence()
                    .filter { SLIDE_NAME_RE.matches(it.name) }
                    .mapNotNull { entry ->
                        entry.name
                            .removePrefix("ppt/slides/slide")
                            .removeSuffix(".xml")
                            .toIntOrNull()
                            ?.let { number -> number to entry }
                    }
                    .sortedBy { (number, _) -> number }
                    .toList()

                if (slideEntries.isEmpty()) {
                    return "No slides found in PPTX file"
                }

                // Format incrementally into a single buffer instead of caching every
                // slide and copying the whole deck a second time in formatOutput.
                val result = StringBuilder()
                var parsedSlides = 0
                for ((slideNumber, entry) in slideEntries) {
                    if (parsedSlides >= MAX_SLIDES) {
                        result.append("\n[Truncated: showing first $MAX_SLIDES slides]")
                        break
                    }
                    parsedSlides++
                    val slideContent =
                        zipFile.getInputStream(entry).use { stream ->
                            parseSlideXml(stream)
                        }

                    // Look notes up by the slide's real file number, not by its
                    // position in the sorted list: numbering need not be contiguous,
                    // and an index-based lookup attaches the wrong notes (or none).
                    val notesEntry = zipFile.getEntry("ppt/notesSlides/notesSlide$slideNumber.xml")
                    val notes =
                        if (notesEntry != null) {
                            zipFile.getInputStream(notesEntry).use { stream ->
                                parseNotesXml(stream)
                            }
                        } else {
                            ""
                        }

                    result.append("## Slide $slideNumber\n\n")
                    appendBounded(result, slideContent)
                    if (notes.isNotBlank()) {
                        result.append("\n### Speaker Notes\n\n")
                        appendBounded(result, notes)
                    }
                    appendBounded(result, "\n")
                    if (result.length >= MAX_TOTAL_CHARS) {
                        result.setLength(MAX_TOTAL_CHARS)
                        result.append("\n[Truncated: showing first $MAX_TOTAL_CHARS characters]")
                        break
                    }
                }

                result.toString().trim()
            }
        } catch (e: Exception) {
            "Error parsing PPTX file: ${e.message}"
        }
    }

    /** Append at most up to the deck cap. */
    private fun appendBounded(
        result: StringBuilder,
        text: String,
        limit: Int = MAX_TOTAL_CHARS,
    ) {
        appendPptxBounded(result, text, limit)
    }

    @Suppress("TooGenericExceptionCaught") // 有意宽 catch：畸形幻灯片 XML 解析失败只丢该幻灯片并打标记，不能丢整份演示文稿；解析器异常类型不可枚举。
    private fun parseSlideXml(inputStream: InputStream): String =
        try {
            val factory = XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = true
            val parser = factory.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(inputStream, "UTF-8")

            val result = StringBuilder()

            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "sp" -> processShape(parser, result)

                            // Text box/shape
                            "graphicFrame" -> processGraphicFrame(parser, result) // Table
                        }
                    }
                }
                parser.next()
                if (result.length >= MAX_SLIDE_CHARS) {
                    result.setLength(MAX_SLIDE_CHARS)
                    result.append("\n[Truncated slide]")
                    break
                }
            }

            result.toString()
        } catch (e: Exception) {
            "Error parsing slide XML: ${e.message}\n"
        }

    private fun processShape(
        parser: XmlPullParser,
        result: StringBuilder,
    ) {
        val shapeStartDepth = parser.depth
        val textContent = StringBuilder()
        val shapeLimit = (MAX_SLIDE_CHARS - result.length).coerceAtLeast(0)
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "p") {
                        processParagraph(parser, textContent, shapeLimit)
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "sp" && parser.depth == shapeStartDepth) {
                        break
                    }
                }
            }
        }
        val text = textContent.toString().trim()
        if (text.isNotBlank()) {
            appendBounded(result, text, MAX_SLIDE_CHARS)
            appendBounded(result, "\n\n", MAX_SLIDE_CHARS)
        }
    }
    private fun processGraphicFrame(
        parser: XmlPullParser,
        result: StringBuilder,
    ) {
        val frameStartDepth = parser.depth

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "tbl") {
                        processTable(parser, result)
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "graphicFrame" && parser.depth == frameStartDepth) {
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
        val contentLimit = (MAX_SLIDE_CHARS - result.length).coerceAtLeast(0)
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
                            (contentLimit - tableChars).coerceAtLeast(0),
                            cellsRemaining,
                        )
                        if (cells.isNotEmpty()) {
                            rows.add(cells)
                            tableCells += cells.size
                            tableChars += cells.sumOf { it.length }
                        }
                        if (tableCells >= MAX_TABLE_CELLS || tableChars >= contentLimit) {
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
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.END_TAG &&
                    parser.name == "tbl" && parser.depth == tableStartDepth
                ) {
                    break
                }
            }
        }
        val renderLimit = (MAX_SLIDE_CHARS - result.length).coerceAtLeast(0)
        val rendered = StringBuilder()
        if (rows.isNotEmpty()) {
            val maxCols = rows.maxOfOrNull { it.size } ?: 0
            for ((index, row) in rows.withIndex()) {
                appendPptxBounded(rendered, "| ", renderLimit)
                for (colIndex in 0 until maxCols) {
                    val cellContent = if (colIndex < row.size) row[colIndex] else ""
                    appendPptxBounded(rendered, cellContent, renderLimit)
                    appendPptxBounded(rendered, " | ", renderLimit)
                    if (rendered.length >= renderLimit) break
                }
                appendPptxBounded(rendered, "\n", renderLimit)
                if (index == 0) {
                    appendPptxBounded(rendered, "| ", renderLimit)
                    repeat(maxCols) { appendPptxBounded(rendered, "--- | ", renderLimit) }
                    appendPptxBounded(rendered, "\n", renderLimit)
                }
                if (rendered.length >= renderLimit) break
            }
        }
        appendPptxBounded(rendered, "\n", renderLimit)
        if (hitTableCap) appendPptxBounded(rendered, "[Truncated table]\n", renderLimit)
        appendBounded(result, rendered.toString(), MAX_SLIDE_CHARS)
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
                        val cell = extractTableCell(
                            parser,
                            (maxChars - chars).coerceAtLeast(0),
                        )
                        cells.add(cell)
                        chars += cell.length
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "tr" && parser.depth == rowStartDepth) break
                }
            }
        }
        return cells
    }
    private fun extractTableCell(parser: XmlPullParser, maxChars: Int): String {
        val cellStartDepth = parser.depth
        val result = StringBuilder()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "t") {
                        parser.next()
                        if (parser.eventType == XmlPullParser.TEXT) {
                            if (result.isNotEmpty()) appendPptxBounded(result, " ", maxChars)
                            appendPptxBounded(result, parser.text ?: "", maxChars)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "tc" && parser.depth == cellStartDepth) break
                }
            }
        }
        return result.toString().trim()
    }
    @Suppress("TooGenericExceptionCaught") // 有意宽 catch：畸形备注 XML 解析失败只返回错误串，不能丢整份演示文稿；解析器异常类型不可枚举。
    private fun parseNotesXml(inputStream: InputStream): String =
        try {
            val factory = XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = true
            val parser = factory.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(inputStream, "UTF-8")

            val result = StringBuilder()
            var inNotesShape = false

            while (parser.eventType != XmlPullParser.END_DOCUMENT &&
                result.length < MAX_NOTES_CHARS
            ) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "sp" -> {
                                // isNotesTextShape scans forward looking for <p:ph>, so the
                                // parser is no longer positioned at "sp" by the time it
                                // returns. Capture this shape's own depth first so
                                // extractShapeText's end-of-shape check has the right
                                // boundary instead of the deeper depth of wherever the scan
                                // stopped.
                                val shapeDepth = parser.depth
                                inNotesShape = isNotesTextShape(parser)
                                if (inNotesShape) {
                                    extractShapeText(parser, result, shapeDepth, MAX_NOTES_CHARS)
                                }
                            }
                        }
                    }
                }
                parser.next()
            }

            if (result.length >= MAX_NOTES_CHARS) {
                result.setLength(MAX_NOTES_CHARS)
                result.append("\n[Truncated speaker notes]")
            }
            result.toString().trim()
        } catch (e: Exception) {
            // A failed notes parse used to vanish silently; surface it like a failed
            // slide parse so the missing notes are visible instead of unexplained.
            "Error parsing notes XML: ${e.message}"
        }

    private fun isNotesTextShape(parser: XmlPullParser): Boolean {
        // Notes text typically has ph type="body"
        val currentDepth = parser.depth
        val originalPosition = parser

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "ph") {
                        val type = parser.getAttributeValue(null, "type")
                        return type == "body"
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.depth <= currentDepth) {
                        return false
                    }
                }
            }
        }
        return false
    }

}

private fun appendPptxBounded(result: StringBuilder, text: String, limit: Int): Boolean {
    if (result.length >= limit) return true
    result.append(text, 0, minOf(text.length, limit - result.length))
    return result.length >= limit
}
private fun processParagraph(
    parser: XmlPullParser,
    result: StringBuilder,
    maxChars: Int,
): Triple<Boolean, Int, Boolean> {
    val paragraphStartDepth = parser.depth
    val paragraphText = StringBuilder()
    var hasBullet = false
    var bulletLevel = 0
    var isNumbered = false
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        when (parser.eventType) {
            XmlPullParser.START_TAG -> {
                when (parser.name) {
                    "pPr" -> {
                        val bulletInfo = extractBulletInfo(parser)
                        hasBullet = bulletInfo.first
                        bulletLevel = bulletInfo.second
                        isNumbered = bulletInfo.third
                    }
                    "r" -> extractTextRun(parser, paragraphText, maxChars)
                }
            }
            XmlPullParser.END_TAG -> {
                if (parser.name == "p" && parser.depth == paragraphStartDepth) break
            }
        }
    }
    val text = paragraphText.toString().trim()
    if (text.isNotBlank()) {
        val formatted = if (hasBullet) {
            val indent = "  ".repeat(bulletLevel)
            val marker = if (isNumbered) "1. " else "- "
            "$indent$marker$text\n"
        } else {
            "$text\n"
        }
        appendPptxBounded(result, formatted, maxChars)
    }
    return Triple(hasBullet, bulletLevel, isNumbered)
}
private fun extractBulletInfo(parser: XmlPullParser): Triple<Boolean, Int, Boolean> {
    val pPrStartDepth = parser.depth
    // OOXML's <a:pPr> carries the paragraph's indentation level as its own "lvl"
    // attribute, not as a child element, so it must be read here while the parser is
    // still positioned at the pPr start tag itself (before the loop below advances past
    // it). A previous version looked for a child element named "lvl", which pptx never
    // emits, so the level was always 0.
    var hasBullet = false
    var level = (parser.getAttributeValue(null, "lvl")?.toIntOrNull() ?: 0)
        .coerceIn(0, MAX_BULLET_INDENT_LEVEL)
    var isNumbered = false

    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        when (parser.eventType) {
            XmlPullParser.START_TAG -> {
                when (parser.name) {
                    "buChar" -> {
                        hasBullet = true
                        isNumbered = false
                    }

                    "buAutoNum" -> {
                        hasBullet = true
                        isNumbered = true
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

    return Triple(hasBullet, level, isNumbered)
}

private fun extractTextRun(
    parser: XmlPullParser,
    result: StringBuilder,
    maxChars: Int,
) {
    val runStartDepth = parser.depth

    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        when (parser.eventType) {
            XmlPullParser.START_TAG -> {
                if (parser.name == "t") {
                    parser.next()
                    if (parser.eventType == XmlPullParser.TEXT) {
                        appendPptxBounded(result, parser.text ?: "", maxChars)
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

private fun extractShapeText(
    parser: XmlPullParser,
    result: StringBuilder,
    shapeStartDepth: Int,
    maxChars: Int,
) {
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        when (parser.eventType) {
            XmlPullParser.START_TAG -> {
                if (parser.name == "t") {
                    parser.next()
                    if (parser.eventType == XmlPullParser.TEXT) {
                        appendPptxBounded(result, parser.text ?: "", maxChars)
                    }
                }
            }

            XmlPullParser.END_TAG -> {
                if (parser.name == "sp" && parser.depth == shapeStartDepth) {
                    break
                }
                if (parser.name == "p") {
                    appendPptxBounded(result, "\n", maxChars)
                }
            }
        }
    }
}
