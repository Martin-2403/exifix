package com.example.exifix.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

class AuditorTest {
    private val base = LocalDateTime.of(2023, 4, 15, 18, 32, 45)

    @Test fun missingValues() {
        assertEquals(Status.NO_FILENAME_DATE, Auditor.classify(null, false, base, Precision.DAY).status)
        assertEquals(Status.EMBEDDED_MISSING, Auditor.classify(base, true, null, Precision.DAY).status)
    }

    @Test fun dayPrecision() {
        assertEquals(Status.MATCH, Auditor.classify(base, true, base.withHour(3), Precision.DAY).status)
        val mismatch = Auditor.classify(base, true, base.plusDays(3), Precision.DAY)
        assertEquals(Status.MISMATCH, mismatch.status)
        assertEquals(3L * 86400, mismatch.deltaSeconds)
    }

    @Test fun minutePrecision() {
        assertEquals(Status.MATCH, Auditor.classify(base, true, base.plusSeconds(59), Precision.MINUTE).status)
        assertEquals(Status.MATCH, Auditor.classify(base, true, base.minusSeconds(60), Precision.MINUTE).status)
        assertEquals(Status.MISMATCH, Auditor.classify(base, true, base.plusSeconds(61), Precision.MINUTE).status)
        assertEquals(Status.MISMATCH, Auditor.classify(base, true, base.plusHours(2), Precision.MINUTE).status)
    }

    @Test fun minutePrecisionFallsBackToDayForDateOnlyNames() {
        val dateOnly = base.withHour(12).withMinute(0).withSecond(0)
        assertEquals(Status.MATCH, Auditor.classify(dateOnly, false, base, Precision.MINUTE).status)
    }

    @Test fun deltaText() {
        assertEquals("", Auditor.describeDelta(null))
        assertEquals("same time", Auditor.describeDelta(0))
        assertEquals("embedded is 3 days later", Auditor.describeDelta(3L * 86400))
        assertEquals("embedded is 1 day earlier", Auditor.describeDelta(-86400))
        assertEquals("embedded is 2 h 5 min later", Auditor.describeDelta(2L * 3600 + 5 * 60))
        assertEquals("embedded is 5 min earlier", Auditor.describeDelta(-300))
        assertEquals("embedded is 2 years later", Auditor.describeDelta(2L * 365 * 86400))
    }
}
