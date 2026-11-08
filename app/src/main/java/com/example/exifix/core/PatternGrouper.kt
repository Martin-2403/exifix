package com.example.exifix.core

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class Decision { PENDING, CONFIRMED, REJECTED }

data class PatternGroup(
    val pattern: DatePattern,
    /** Indices into the scan's entry list. */
    val members: List<Int>,
    /** Up to three representative member indices. */
    val samples: List<Int>,
) {
    val needsExplicitConfirmation get() = pattern.risky
    val canSwap get() = pattern == DatePattern.AMBIGUOUS_DAY_MONTH
    val canRemember get() = !pattern.risky
}

/** Groups parsed filenames by pattern for the confirmation step. Pure Kotlin. */
object PatternGrouper {
    private val longFormat = DateTimeFormatter.ofPattern("EEE d MMMM yyyy", Locale.ENGLISH)
    private val longFormatTime = DateTimeFormatter.ofPattern("EEE d MMMM yyyy, HH:mm:ss", Locale.ENGLISH)

    /**
     * @param names file names, same order as [parsed]
     * @param parsed parsed filename dates (null = no date in filename; ignored)
     */
    fun group(names: List<String>, parsed: List<ParsedDate?>, sampleCount: Int = 3): List<PatternGroup> {
        require(names.size == parsed.size)
        return parsed.indices
            .filter { parsed[it] != null }
            .groupBy { parsed[it]!!.pattern }
            .map { (pattern, members) -> PatternGroup(pattern, members, pickSamples(members, names, sampleCount)) }
            .sortedWith(compareBy<PatternGroup> { it.pattern.risky }.thenBy { it.pattern.ordinal })
    }

    /** First, middle and last member in name order: spread out, and distinct. */
    fun pickSamples(members: List<Int>, names: List<String>, count: Int = 3): List<Int> {
        if (members.size <= count) return members.sortedBy { names[it] }
        val sorted = members.sortedBy { names[it] }
        val positions = (0 until count).map { i -> (i.toLong() * (sorted.size - 1) / (count - 1)).toInt() }
        return positions.distinct().map { sorted[it] }
    }

    /** Applies "swap day/month" to every member of an ambiguous group. */
    fun swapAll(parsed: MutableList<ParsedDate?>, group: PatternGroup) {
        for (i in group.members) parsed[i] = parsed[i]?.swapped()
    }

    fun formatLong(dateTime: LocalDateTime, hasTime: Boolean): String =
        (if (hasTime) longFormatTime else longFormat).format(dateTime)
}
