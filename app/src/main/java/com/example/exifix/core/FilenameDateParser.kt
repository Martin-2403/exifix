package com.example.exifix.core

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * The filename patterns Exifix understands. [risky] patterns always need an explicit
 * confirmation from the user before anything is written.
 */
enum class DatePattern(val label: String, val example: String, val risky: Boolean) {
    COMPACT_DATETIME("yyyyMMdd_HHmmss", "IMG_20230415_183245.jpg", false),
    ISO_DATETIME("yyyy-MM-dd HH.mm.ss", "Screenshot 2023-04-15 at 18.32.45.png", false),
    WHATSAPP_DATETIME("WhatsApp yyyy-MM-dd at HH.mm.ss", "WhatsApp Image 2023-04-15 at 18.32.45.jpeg", false),
    WHATSAPP_DATE("WhatsApp yyyyMMdd (date only)", "IMG-20230415-WA0012.jpg", true),
    DATE_ONLY("yyyyMMdd / yyyy-MM-dd (date only)", "20230415.jpg", true),
    UNIX_TIMESTAMP("Unix timestamp", "1681575165000.jpg", true),
    DAY_FIRST("dd.MM.yyyy (day first)", "15.04.2023 party.jpg", true),
    MONTH_FIRST("MM-dd-yyyy (month first)", "04-15-2023.jpg", true),
    AMBIGUOUS_DAY_MONTH("dd-MM-yyyy or MM-dd-yyyy (ambiguous)", "03-04-2023.jpg", true),
    TWO_DIGIT_YEAR("yyMMdd_HHmm (two-digit year)", "230415_1832.jpg", true),
}

enum class DateOrder { DAY_FIRST, MONTH_FIRST }

/**
 * A date read from a filename.
 * [alternative] is the other reading of an ambiguous day/month date (only for
 * [DatePattern.AMBIGUOUS_DAY_MONTH]); swapping exchanges the two.
 */
data class ParsedDate(
    val dateTime: LocalDateTime,
    val hasTime: Boolean,
    val pattern: DatePattern,
    val alternative: LocalDateTime? = null,
) {
    fun swapped(): ParsedDate =
        if (alternative == null) this else copy(dateTime = alternative, alternative = dateTime)
}

data class ParserOptions(
    val ambiguousOrder: DateOrder = DateOrder.DAY_FIRST,
    val defaultTime: LocalTime = LocalTime.NOON,
)

/** Pure Kotlin, no Android dependencies, so it is fully unit-testable. */
class FilenameDateParser(
    private val options: ParserOptions = ParserOptions(),
    private val today: LocalDate = LocalDate.now(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val minYear = 1990
    private val maxYear get() = today.year + 1

    fun parse(fileName: String): ParsedDate? {
        val name = fileName.substringBeforeLast('.', fileName)
        return parseCompact(name)
            ?: parseIso(name)
            ?: parseWhatsAppDate(name)
            ?: parseCompactDateOnly(name)
            ?: parseUnix(name)
            ?: parseDayMonth(name)
            ?: parseTwoDigitYear(name)
    }

    // 1. yyyyMMdd[_-]HHmm[ss][SSS]  (IMG_, PXL_, VID_, Screenshot_, …)
    private val compact = Regex("""(?<!\d)(\d{4})(\d{2})(\d{2})[_-]?(\d{2})(\d{2})(\d{2})?(\d{0,3})(?!\d)""")

    private fun parseCompact(name: String): ParsedDate? = compact.findAll(name).firstNotNullOfOrNull { m ->
        val g = m.groupValues
        dateTime(g[1], g[2], g[3], g[4], g[5], g[6].ifEmpty { "0" })
            ?.let { ParsedDate(it, true, DatePattern.COMPACT_DATETIME) }
    }

    // 2./3. yyyy-MM-dd[ _T-]HH.mm.ss (ISO, Screenshot … at …, signal-…, WhatsApp … at …) or date only
    private val iso = Regex(
        """(?<!\d)(\d{4})([-_.])(\d{2})\2(\d{2})(?:(?:[ _T-]+|[ _]at[ _])(\d{2})[.:\-h](\d{2})[.:\-m](\d{2}))?(?!\d)""",
        RegexOption.IGNORE_CASE,
    )

    private fun parseIso(name: String): ParsedDate? = iso.findAll(name).firstNotNullOfOrNull { m ->
        val g = m.groupValues
        if (g[5].isNotEmpty()) {
            val pattern = if (name.startsWith("whatsapp", ignoreCase = true)) {
                DatePattern.WHATSAPP_DATETIME
            } else {
                DatePattern.ISO_DATETIME
            }
            dateTime(g[1], g[3], g[4], g[5], g[6], g[7])?.let { ParsedDate(it, true, pattern) }
        } else {
            dateOnly(g[1], g[3], g[4])?.let { ParsedDate(it, false, DatePattern.DATE_ONLY) }
        }
    }

    // 4. IMG-yyyyMMdd-WAnnnn / VID-yyyyMMdd-WAnnnn
    private val whatsAppDate = Regex("""(?<!\d)(\d{4})(\d{2})(\d{2})-WA\d+""", RegexOption.IGNORE_CASE)

    private fun parseWhatsAppDate(name: String): ParsedDate? = whatsAppDate.findAll(name).firstNotNullOfOrNull { m ->
        val g = m.groupValues
        dateOnly(g[1], g[2], g[3])?.let { ParsedDate(it, false, DatePattern.WHATSAPP_DATE) }
    }

    // 5. yyyyMMdd (date only)
    private val compactDate = Regex("""(?<!\d)(\d{4})(\d{2})(\d{2})(?!\d)""")

    private fun parseCompactDateOnly(name: String): ParsedDate? = compactDate.findAll(name).firstNotNullOfOrNull { m ->
        val g = m.groupValues
        dateOnly(g[1], g[2], g[3])?.let { ParsedDate(it, false, DatePattern.DATE_ONLY) }
    }

    // 6. Unix timestamp, 13 digits (ms) or 10 digits (s)
    private val unix = Regex("""(?<!\d)(\d{13}|\d{10})(?!\d)""")

    private fun parseUnix(name: String): ParsedDate? = unix.findAll(name).firstNotNullOfOrNull { m ->
        val digits = m.groupValues[1]
        val value = digits.toLongOrNull() ?: return@firstNotNullOfOrNull null
        val instant = if (digits.length == 13) Instant.ofEpochMilli(value) else Instant.ofEpochSecond(value)
        val ldt = LocalDateTime.ofInstant(instant, zone).withNano(0)
        if (plausible(ldt.toLocalDate())) ParsedDate(ldt, true, DatePattern.UNIX_TIMESTAMP) else null
    }

    // 7./8. dd.MM.yyyy / dd-MM-yyyy / MM-dd-yyyy, optional time
    private val dayMonth = Regex(
        """(?<!\d)(\d{1,2})([.\-_])(\d{1,2})\2(\d{4})(?:[ _-]+(\d{1,2})[.:h\-](\d{2})(?:[.:\-](\d{2}))?)?(?!\d)""",
    )

    private fun parseDayMonth(name: String): ParsedDate? = dayMonth.findAll(name).firstNotNullOfOrNull { m ->
        val g = m.groupValues
        val a = g[1].toInt()
        val b = g[3].toInt()
        val sep = g[2]
        val year = g[4]
        val hasTime = g[5].isNotEmpty()
        val time = if (hasTime) time(g[5], g[6], g[7].ifEmpty { "0" }) ?: return@firstNotNullOfOrNull null else options.defaultTime

        val dayFirst = build(year.toInt(), b, a, time)
        val monthFirst = build(year.toInt(), a, b, time)
        when {
            sep == "." -> dayFirst?.let { ParsedDate(it, hasTime, DatePattern.DAY_FIRST) }
            dayFirst != null && monthFirst == null -> ParsedDate(dayFirst, hasTime, DatePattern.DAY_FIRST)
            monthFirst != null && dayFirst == null -> ParsedDate(monthFirst, hasTime, DatePattern.MONTH_FIRST)
            dayFirst != null && monthFirst != null ->
                if (dayFirst == monthFirst) {
                    ParsedDate(dayFirst, hasTime, DatePattern.DAY_FIRST) // e.g. 05-05-2023
                } else if (options.ambiguousOrder == DateOrder.DAY_FIRST) {
                    ParsedDate(dayFirst, hasTime, DatePattern.AMBIGUOUS_DAY_MONTH, alternative = monthFirst)
                } else {
                    ParsedDate(monthFirst, hasTime, DatePattern.AMBIGUOUS_DAY_MONTH, alternative = dayFirst)
                }
            else -> null
        }
    }

    // 9. yyMMdd[_-]HHmm[ss]
    private val twoDigitYear = Regex("""(?<!\d)(\d{2})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})?(?!\d)""")

    private fun parseTwoDigitYear(name: String): ParsedDate? = twoDigitYear.findAll(name).firstNotNullOfOrNull { m ->
        val g = m.groupValues
        val yy = g[1].toInt()
        val candidates = listOf(2000 + yy, 1900 + yy)
        val t = time(g[4], g[5], g[6].ifEmpty { "0" }) ?: return@firstNotNullOfOrNull null
        candidates.firstNotNullOfOrNull { year ->
            build(year, g[2].toInt(), g[3].toInt(), t)?.takeIf { !it.toLocalDate().isAfter(today) }
        }?.let { ParsedDate(it, true, DatePattern.TWO_DIGIT_YEAR) }
    }

    // --- helpers ---

    private fun dateTime(y: String, mo: String, d: String, h: String, mi: String, s: String): LocalDateTime? {
        val t = time(h, mi, s) ?: return null
        return build(y.toInt(), mo.toInt(), d.toInt(), t)
    }

    private fun dateOnly(y: String, mo: String, d: String): LocalDateTime? =
        build(y.toInt(), mo.toInt(), d.toInt(), options.defaultTime)

    private fun time(h: String, mi: String, s: String): LocalTime? = try {
        LocalTime.of(h.toInt(), mi.toInt(), s.toInt())
    } catch (_: DateTimeException) {
        null
    }

    private fun build(year: Int, month: Int, day: Int, time: LocalTime): LocalDateTime? = try {
        val date = LocalDate.of(year, month, day)
        if (plausible(date)) LocalDateTime.of(date, time) else null
    } catch (_: DateTimeException) {
        null
    }

    private fun plausible(date: LocalDate): Boolean = date.year in minYear..maxYear
}
