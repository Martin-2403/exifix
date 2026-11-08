package com.example.exifix.core

import java.time.Duration
import java.time.LocalDateTime
import kotlin.math.abs

enum class Status(val label: String) {
    MATCH("Match"),
    MISMATCH("Mismatch"),
    EMBEDDED_MISSING("Date missing"),
    NO_FILENAME_DATE("No date in name"),
    MOTION_PHOTO("Motion Photo (skipped)"),
    UNSUPPORTED("Unsupported"),
    ERROR("Error"),
}

enum class Precision { DAY, MINUTE }

data class Audit(val status: Status, val deltaSeconds: Long?)

/** Compares the filename date with the date embedded in the file. Pure Kotlin. */
object Auditor {
    private const val MINUTE_TOLERANCE_SECONDS = 60L

    fun classify(
        fileDate: LocalDateTime?,
        fileHasTime: Boolean,
        embedded: LocalDateTime?,
        precision: Precision,
    ): Audit {
        if (fileDate == null) return Audit(Status.NO_FILENAME_DATE, null)
        if (embedded == null) return Audit(Status.EMBEDDED_MISSING, null)
        val delta = Duration.between(fileDate, embedded).seconds
        val same = if (precision == Precision.DAY || !fileHasTime) {
            fileDate.toLocalDate() == embedded.toLocalDate()
        } else {
            abs(delta) <= MINUTE_TOLERANCE_SECONDS
        }
        return Audit(if (same) Status.MATCH else Status.MISMATCH, delta)
    }

    /** Human readable delta, e.g. "embedded is 3 days later". */
    fun describeDelta(deltaSeconds: Long?): String {
        if (deltaSeconds == null) return ""
        if (deltaSeconds == 0L) return "same time"
        val direction = if (deltaSeconds > 0) "later" else "earlier"
        val s = abs(deltaSeconds)
        val text = when {
            s >= 365L * 86400 -> plural(s / (365L * 86400), "year")
            s >= 86400 -> plural(s / 86400, "day")
            s >= 3600 -> "${s / 3600} h ${(s % 3600) / 60} min"
            s >= 60 -> plural(s / 60, "min", plural = "min")
            else -> plural(s, "s", plural = "s")
        }
        return "embedded is $text $direction"
    }

    private fun plural(n: Long, singular: String, plural: String = singular + "s") =
        "$n ${if (n == 1L) singular else plural}"
}
