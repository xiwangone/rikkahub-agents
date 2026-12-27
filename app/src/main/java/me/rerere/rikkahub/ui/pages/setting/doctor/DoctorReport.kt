package me.rerere.rikkahub.ui.pages.setting.doctor

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import me.rerere.rikkahub.R

/**
 * Plain-text formatter shared by the in-app Doctor screen ("Copy report" button) and the
 * Telegram /doctor command. Categorised, grouped, with a consistent severity prefix so the
 * output is greppable for support flows.
 */
object DoctorReport {
    fun format(
        context: Context,
        checks: List<DoctorCheck>,
        header: String = context.getString(R.string.doctor_report_header),
    ): String =
        buildString {
            appendLine(header)
            appendLine(context.getString(R.string.doctor_report_generated_at, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US).withZone(ZoneId.systemDefault()).format(Instant.now())))
            val counts = mutableMapOf<Severity, Int>()
            checks.forEach { counts[it.severity] = (counts[it.severity] ?: 0) + 1 }
            val summary =
                listOf(Severity.FAIL, Severity.WARN, Severity.OK, Severity.INFO)
                    .joinToString("  ") { "${it.name.lowercase()}=${counts[it] ?: 0}" }
            appendLine(context.getString(R.string.doctor_report_summary, summary))
            appendLine()
            DoctorCategory.entries.forEach { cat ->
                val rows = checks.filter { it.category == cat }
                if (rows.isEmpty()) return@forEach
                appendLine("## ${context.getString(cat.displayNameRes)}")
                rows.forEach { r ->
                    val mark =
                        when (r.severity) {
                            Severity.OK -> "[ok]   "
                            Severity.INFO -> "[info] "
                            Severity.WARN -> "[warn] "
                            Severity.FAIL -> "[fail] "
                        }
                    appendLine("  $mark ${context.getString(r.labelRes)} — ${r.detail}")
                }
                appendLine()
            }
        }.trimEnd()
}
