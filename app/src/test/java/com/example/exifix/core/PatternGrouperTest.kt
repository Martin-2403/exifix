package com.example.exifix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class PatternGrouperTest {
    private val parser = FilenameDateParser(ParserOptions(), LocalDate.of(2026, 11, 9), ZoneOffset.UTC)

    private val names = listOf(
        "IMG_20230415_183245.jpg",
        "notes.jpg",
        "03-04-2023.jpg",
        "IMG_20230416_101010.jpg",
        "05-06-2023.jpg",
        "1681583565000.jpg",
    )

    @Test fun groupsByPatternClearCutFirst() {
        val parsed = names.map(parser::parse)
        val groups = PatternGrouper.group(names, parsed)
        assertEquals(
            listOf(DatePattern.COMPACT_DATETIME, DatePattern.UNIX_TIMESTAMP, DatePattern.AMBIGUOUS_DAY_MONTH),
            groups.map { it.pattern },
        )
        assertEquals(listOf(0, 3), groups[0].members)
        assertFalse(groups[0].needsExplicitConfirmation)
        assertTrue(groups[0].canRemember)
        assertTrue(groups[2].canSwap)
        assertTrue(groups[2].needsExplicitConfirmation)
        assertFalse(groups[2].canRemember)
        // "notes.jpg" has no date and is in no group
        assertTrue(groups.none { 1 in it.members })
    }

    @Test fun samplesAreSpreadAndDistinct() {
        val many = (1..20).map { "IMG_202304${"%02d".format(it)}_101010.jpg" }
        val idx = many.indices.toList()
        val samples = PatternGrouper.pickSamples(idx, many)
        assertEquals(listOf(0, 9, 19), samples)
        assertEquals(listOf(1, 0), PatternGrouper.pickSamples(listOf(1, 0), listOf("a", "b")).reversed())
    }

    @Test fun swapAppliesToWholeGroup() {
        val parsed = names.map(parser::parse).toMutableList()
        val ambiguous = PatternGrouper.group(names, parsed).first { it.canSwap }
        PatternGrouper.swapAll(parsed, ambiguous)
        assertEquals(LocalDateTime.of(2023, 3, 4, 12, 0), parsed[2]!!.dateTime)
        assertEquals(LocalDateTime.of(2023, 5, 6, 12, 0), parsed[4]!!.dateTime)
        // others untouched
        assertEquals(LocalDateTime.of(2023, 4, 15, 18, 32, 45), parsed[0]!!.dateTime)
        // swapping twice restores the original reading
        PatternGrouper.swapAll(parsed, ambiguous)
        assertEquals(LocalDateTime.of(2023, 4, 3, 12, 0), parsed[2]!!.dateTime)
    }

    @Test fun longFormatIsUnambiguous() {
        assertEquals("Mon 3 April 2023", PatternGrouper.formatLong(LocalDateTime.of(2023, 4, 3, 12, 0), false))
        assertEquals(
            "Sat 4 March 2023, 18:32:45",
            PatternGrouper.formatLong(LocalDateTime.of(2023, 3, 4, 18, 32, 45), true),
        )
    }
}
