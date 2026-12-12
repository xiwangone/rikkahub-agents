package me.rerere.rikkahub.utils

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

fun Instant.toLocalDate(): String {
    val zoneId = ZoneId.systemDefault()
    val localDateTime = this.atZone(zoneId).toLocalDateTime()

    return DateTimeFormatter
        .ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(localDateTime)
}

fun Instant.toLocalDateTime(): String {
    val zoneId = ZoneId.systemDefault()
    val localDateTime = this.atZone(zoneId).toLocalDateTime()

    return DateTimeFormatter
        .ofLocalizedDateTime(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(localDateTime)
}

fun Instant.toLocalTime(): String {
    val zoneId = ZoneId.systemDefault()
    val localDateTime = this.atZone(zoneId).toLocalDateTime()

    return DateTimeFormatter
        .ofLocalizedTime(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(localDateTime)
}

fun LocalDateTime.toLocalString(): String {
    val locale = Locale.getDefault()
    val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(locale)
    return formatter.format(this)
}

/**
 * 消息时间显示：当天只显示时间（如 14:30），非当天显示「月日 + 时间」（如 5月20日 14:30）。
 */
fun LocalDateTime.toMessageTimeString(): String {
    val locale = Locale.getDefault()
    return if (this.toLocalDate() == LocalDate.now()) {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(this)
    } else {
        this.toLocalString()
    }
}

fun LocalDate.toLocalString(includeYear: Boolean): String {
    val locale = Locale.getDefault()
    return if (includeYear) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(this)
    } else {
        formatMonthDay(this, locale)
    }
}

/**
 * Month-day label in the locale's own field order and literals (for example
 * a Chinese locale yields the month before the day with its unit characters,
 * a German locale yields day before month). The order is derived from the
 * locale's medium date pattern instead of a hand-maintained country list,
 * which misordered locales whose country was missing from the list.
 */
internal fun formatMonthDay(date: LocalDate, locale: Locale): String {
    val pattern = monthDayPattern(locale)
    return DateTimeFormatter.ofPattern(pattern, locale).format(date)
}

private val CJK_RANGES = listOf(0x4E00..0x9FFF, 0x3040..0x30FF, 0xAC00..0xD7AF)

private operator fun List<IntRange>.contains(code: Int): Boolean = any { code in it }

private data class PatternToken(val text: String, val field: Char?)

private fun Char.isPatternLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

/** Splits a date pattern into field runs and literal runs (quoted or not). */
private fun tokenizeDatePattern(pattern: String): List<PatternToken> {
    val tokens = mutableListOf<PatternToken>()
    var i = 0
    while (i < pattern.length) {
        val c = pattern[i]
        when {
            c == '\'' -> {
                val end = pattern.indexOf('\'', i + 1)
                val stop = if (end < 0) pattern.length else end + 1
                tokens.add(PatternToken(pattern.substring(i, stop), null))
                i = stop
            }
            c.isPatternLetter() -> {
                var j = i
                while (j < pattern.length && pattern[j] == c) j++
                tokens.add(PatternToken(pattern.substring(i, j), c))
                i = j
            }
            else -> {
                var j = i
                while (j < pattern.length && !pattern[j].isPatternLetter() && pattern[j] != '\'') j++
                tokens.add(PatternToken(pattern.substring(i, j), null))
                i = j
            }
        }
    }
    return tokens
}

private fun PatternToken.render(): String = when (field) {
    'M' -> "M".repeat(text.length.coerceIn(1, 4))
    'd' -> "d"
    null ->
        if (text.startsWith("'") || text.none { it.isLetter() }) {
            text
        } else {
            "'" + text.replace("'", "''") + "'"
        }
    else -> ""
}

internal fun monthDayPattern(locale: Locale): String {
    val medium = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, locale)
    val fullPattern = (medium as? java.text.SimpleDateFormat)?.toPattern() ?: return "MMM d"
    val tokens = tokenizeDatePattern(fullPattern)
    val first = tokens.indexOfFirst { it.field == 'M' || it.field == 'd' }
    val last = tokens.indexOfLast { it.field == 'M' || it.field == 'd' }
    if (first < 0 || last < first) return "MMM d"
    val segment = tokens.subList(first, last + 1).toMutableList()
    // Keep a trailing unit literal (for example the day unit in CJK locales)
    // but drop separators that belonged to the removed year field.
    val trailing = tokens.getOrNull(last + 1)
    if (trailing != null && trailing.field == null && trailing.text.any { it.code in CJK_RANGES }) {
        segment.add(trailing)
    }
    return segment.joinToString("") { it.render() }.ifBlank { "MMM d" }
}

/**
 * Phase 12 — relative-time formatter, used by the Workflows list / detail "Ran 2h ago"
 * subtitle. Uses string-resource ids so the caller can pass the localised forms in.
 *
 * Bands: <60s "just now", <60m "Xm ago", <24h "Xh ago", else "Xd ago".
 *
 * The caller passes the string-resource id args from the calling Composable (rather than
 * pulling them in here) so this stays free of Compose deps.
 */
data class RelativeTimeStrings(
    val justNow: String,
    val secondsAgo: String,
    val minutesAgo: String,
    val hoursAgo: String,
    val daysAgo: String,
)

fun formatRelativeAgo(
    thenMs: Long,
    nowMs: Long,
    strings: RelativeTimeStrings,
): String {
    val deltaSec = ((nowMs - thenMs) / 1000L).coerceAtLeast(0)
    return when {
        deltaSec < 60 -> if (deltaSec < 5) strings.justNow else String.format(strings.secondsAgo, deltaSec)
        deltaSec < 60 * 60 -> String.format(strings.minutesAgo, deltaSec / 60)
        deltaSec < 24 * 60 * 60 -> String.format(strings.hoursAgo, deltaSec / 3600)
        else -> String.format(strings.daysAgo, deltaSec / 86400)
    }
}
