package com.example.exifix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset

class FilenameDateParserTest {
    private val today = LocalDate.of(2026, 11, 9)
    private val parser = FilenameDateParser(ParserOptions(), today, ZoneOffset.UTC)

    private fun dt(y: Int, mo: Int, d: Int, h: Int = 12, mi: Int = 0, s: Int = 0) =
        LocalDateTime.of(y, mo, d, h, mi, s)

    private fun check(name: String, expected: LocalDateTime, pattern: DatePattern, hasTime: Boolean = true) {
        val p = parser.parse(name)
        requireNotNull(p) { "no date parsed from $name" }
        assertEquals(name, expected, p.dateTime)
        assertEquals(name, pattern, p.pattern)
        assertEquals(name, hasTime, p.hasTime)
    }

    @Test fun compactDateTimeVariants() {
        check("IMG_20230415_183245.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.COMPACT_DATETIME)
        check("PXL_20230415_183245123.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.COMPACT_DATETIME)
        check("PXL_20230415_183245123.MP.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.COMPACT_DATETIME)
        check("VID_20230415_183245.mp4", dt(2023, 4, 15, 18, 32, 45), DatePattern.COMPACT_DATETIME)
        check("MVIMG_20230415_183245.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.COMPACT_DATETIME)
        check("Screenshot_20230415-183245.png", dt(2023, 4, 15, 18, 32, 45), DatePattern.COMPACT_DATETIME)
        check("20230415_183245.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.COMPACT_DATETIME)
        check("20230415183245.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.COMPACT_DATETIME)
        check("IMG_20230415_1832.jpg", dt(2023, 4, 15, 18, 32, 0), DatePattern.COMPACT_DATETIME)
    }

    @Test fun isoAndAppSpecific() {
        check("2023-04-15 18.32.45.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.ISO_DATETIME)
        check("2023-04-15_18-32-45.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.ISO_DATETIME)
        check("2023-04-15T18:32:45.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.ISO_DATETIME)
        check("Screenshot 2023-04-15 at 18.32.45.png", dt(2023, 4, 15, 18, 32, 45), DatePattern.ISO_DATETIME)
        check("signal-2023-04-15-18-32-45-123.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.ISO_DATETIME)
        check("WhatsApp Image 2023-04-15 at 18.32.45.jpeg", dt(2023, 4, 15, 18, 32, 45), DatePattern.WHATSAPP_DATETIME)
        check("WhatsApp Video 2023-04-15 at 18.32.45.mp4", dt(2023, 4, 15, 18, 32, 45), DatePattern.WHATSAPP_DATETIME)
        check("WhatsApp Image 2023-04-15 at 18.32.45 (1).jpeg", dt(2023, 4, 15, 18, 32, 45), DatePattern.WHATSAPP_DATETIME)
    }

    @Test fun dateOnly() {
        check("IMG-20230415-WA0012.jpg", dt(2023, 4, 15), DatePattern.WHATSAPP_DATE, hasTime = false)
        check("VID-20230415-WA0003.mp4", dt(2023, 4, 15), DatePattern.WHATSAPP_DATE, hasTime = false)
        check("20230415.jpg", dt(2023, 4, 15), DatePattern.DATE_ONLY, hasTime = false)
        check("holiday 2023-04-15.jpg", dt(2023, 4, 15), DatePattern.DATE_ONLY, hasTime = false)
        check("2023_04_15 beach.jpg", dt(2023, 4, 15), DatePattern.DATE_ONLY, hasTime = false)
    }

    @Test fun defaultTimeIsConfigurable() {
        val p = FilenameDateParser(ParserOptions(defaultTime = LocalTime.of(8, 30)), today, ZoneOffset.UTC)
        assertEquals(dt(2023, 4, 15, 8, 30), p.parse("20230415.jpg")!!.dateTime)
    }

    @Test fun unixTimestamps() {
        check("1681583565000.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.UNIX_TIMESTAMP)
        check("FB_IMG_1681583565000.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.UNIX_TIMESTAMP)
        check("1681583565.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.UNIX_TIMESTAMP)
    }

    @Test fun dayFirst() {
        check("15.04.2023 party.jpg", dt(2023, 4, 15), DatePattern.DAY_FIRST, hasTime = false)
        check("15-04-2023.jpg", dt(2023, 4, 15), DatePattern.DAY_FIRST, hasTime = false)
        check("15_04_2023.jpg", dt(2023, 4, 15), DatePattern.DAY_FIRST, hasTime = false)
        check("15.04.2023 18.32.jpg", dt(2023, 4, 15, 18, 32), DatePattern.DAY_FIRST)
        check("15.04.2023 18:32:45.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.DAY_FIRST)
        // dot separator is always read day-first, even if both readings are valid
        check("03.04.2023.jpg", dt(2023, 4, 3), DatePattern.DAY_FIRST, hasTime = false)
    }

    @Test fun monthFirst() {
        check("04-15-2023.jpg", dt(2023, 4, 15), DatePattern.MONTH_FIRST, hasTime = false)
        check("04_15_2023 18-32.jpg", dt(2023, 4, 15, 18, 32), DatePattern.MONTH_FIRST)
    }

    @Test fun ambiguousDayMonthUsesSettingAndKeepsAlternative() {
        val dayFirst = parser.parse("03-04-2023.jpg")!!
        assertEquals(DatePattern.AMBIGUOUS_DAY_MONTH, dayFirst.pattern)
        assertEquals(dt(2023, 4, 3), dayFirst.dateTime)
        assertEquals(dt(2023, 3, 4), dayFirst.alternative)
        assertEquals(dt(2023, 3, 4), dayFirst.swapped().dateTime)

        val us = FilenameDateParser(ParserOptions(ambiguousOrder = DateOrder.MONTH_FIRST), today, ZoneOffset.UTC)
        val monthFirst = us.parse("03-04-2023.jpg")!!
        assertEquals(dt(2023, 3, 4), monthFirst.dateTime)
        assertEquals(dt(2023, 4, 3), monthFirst.alternative)

        // same day and month: not ambiguous
        assertEquals(DatePattern.DAY_FIRST, parser.parse("05-05-2023.jpg")!!.pattern)
    }

    @Test fun twoDigitYear() {
        check("230415_1832.jpg", dt(2023, 4, 15, 18, 32), DatePattern.TWO_DIGIT_YEAR)
        check("230415-183245.jpg", dt(2023, 4, 15, 18, 32, 45), DatePattern.TWO_DIGIT_YEAR)
        check("990415_1832.jpg", dt(1999, 4, 15, 18, 32), DatePattern.TWO_DIGIT_YEAR)
        // 2027 would be in the future -> 1927 -> before 1990 -> rejected
        assertNull(parser.parse("270415_1832.jpg"))
    }

    @Test fun negatives() {
        assertNull(parser.parse("IMG_1234.jpg"))
        assertNull(parser.parse("DSC00042.JPG"))
        assertNull(parser.parse("IMG_20231345_101010.jpg")) // month 13
        assertNull(parser.parse("20231345.jpg"))
        assertNull(parser.parse("IMG_20230230_101010.jpg")) // 30 Feb
        assertNull(parser.parse("IMG_18990101_101010.jpg")) // before 1990
        assertNull(parser.parse("IMG_20990101_101010.jpg")) // far future
        assertNull(parser.parse("+49 151 2345678.jpg"))
        assertNull(parser.parse("v1.2.3.jpg"))
        assertNull(parser.parse("photo.jpg"))
        assertNull(parser.parse(""))
    }
}
