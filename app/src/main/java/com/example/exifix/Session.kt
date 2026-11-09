package com.example.exifix

import android.net.Uri
import com.example.exifix.core.Audit
import com.example.exifix.core.Auditor
import com.example.exifix.core.DateOrder
import com.example.exifix.core.DatePattern
import com.example.exifix.core.Decision
import com.example.exifix.core.FilenameDateParser
import com.example.exifix.core.MediaKind
import com.example.exifix.core.ParsedDate
import com.example.exifix.core.ParserOptions
import com.example.exifix.core.PatternGroup
import com.example.exifix.core.PatternGrouper
import com.example.exifix.core.Precision
import com.example.exifix.core.Status
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.LocalDateTime
import java.time.LocalTime

data class Options(
    val precision: Precision = Precision.DAY,
    val defaultTime: LocalTime = LocalTime.NOON,
    val ambiguousOrder: DateOrder = DateOrder.DAY_FIRST,
    val includeSubfolders: Boolean = true,
    val includeMotionPhotos: Boolean = false,
    /** Android's MediaStore ignores EXIF dates without an offset; write the phone's offset. */
    val writeOffset: Boolean = true,
) {
    val parserOptions get() = ParserOptions(ambiguousOrder, defaultTime)
}

enum class WriteResult(val label: String) {
    WRITTEN("Written ✓"),
    VERIFY_FAILED("Verify failed"),
    FAILED("Write failed"),
    RESTORED("Restored (undo)"),
    NOT_RESTORED("Not restored"),
}

class FileEntry(
    val uri: Uri,
    val name: String,
    val path: String,
    val mime: String,
    val kind: MediaKind,
) {
    /** Why the file can't be handled (unsupported format), set during the scan. */
    var unsupported: String? = null
    var error: String? = null
    var motionPhoto = false
    var parsed: ParsedDate? = null
    var embedded: LocalDateTime? = null
    var status: Status = Status.NO_FILENAME_DATE
    var deltaSeconds: Long? = null
    var manualDate: LocalDateTime? = null
    var excluded = false
    var selected = false
    var result: WriteResult? = null
    var resultMessage: String? = null
}

data class Progress(
    val running: Boolean = false,
    val title: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val message: String = "",
)

/** Structured result of a job, shown as a table in the app and as text in the notification. */
data class JobSummary(
    val kind: Kind,
    val title: String,
    val items: List<Item> = emptyList(),
    val note: String = "",
    /** Outcome of settling an interrupted write before this job ran. */
    val recoveryNote: String = "",
    val recoveryOk: Boolean = true,
) {
    enum class Kind { SCAN, WRITE, UNDO, RECOVER, FAILED }
    enum class Tone { GOOD, BAD, NEUTRAL }
    data class Item(val label: String, val count: Int, val tone: Tone)

    fun asText(): String = listOfNotNull(
        title,
        items.takeIf { it.isNotEmpty() }?.joinToString(", ") { "${it.label}: ${it.count}" },
        note.takeIf { it.isNotEmpty() },
        recoveryNote.takeIf { it.isNotEmpty() },
    ).joinToString(" · ")
}

sealed class JobRequest {
    data class Scan(val treeUri: Uri?, val files: List<Uri>, val options: Options) : JobRequest()
    data class Apply(val items: List<Pair<FileEntry, LocalDateTime>>, val options: Options) : JobRequest()
    data class Undo(val options: Options) : JobRequest()

    /** Settle an interrupted photo write; [force] restores even if the file changed, [saveTo] saves the kept original instead. */
    data class Recover(val force: Boolean = false, val saveTo: Uri? = null) : JobRequest()
}

/**
 * Process-wide state shared between [MainActivity] and [JobService]. Entries are only mutated
 * on the main thread; jobs post their results there.
 */
object Session {
    var entries: List<FileEntry> = emptyList()
        private set
    var groups: List<PatternGroup> = emptyList()
        private set
    val decisions = mutableMapOf<DatePattern, Decision>()
    val swapped = mutableSetOf<DatePattern>()
    var options = Options()
    var lastSource: JobRequest.Scan? = null
    var lastResult: JobSummary? = null

    val progress = MutableStateFlow(Progress())
    /** Bumped whenever entries/decisions change, so the UI redraws. */
    val version = MutableStateFlow(0)

    /** An interrupted write that Exifix could not settle on its own; the UI asks the user. */
    var recoveryNeeded: SafeWriter.Recovery? = null
    /** The startup check for interrupted writes ran in this process. */
    var recoveryChecked = false

    @Volatile var cancelRequested = false
    @Volatile var pendingJob: JobRequest? = null

    fun changed() {
        version.value = version.value + 1
    }

    fun publishScan(newEntries: List<FileEntry>, remembered: Set<DatePattern>) {
        entries = newEntries
        decisions.clear()
        swapped.clear()
        regroup()
        for (g in groups) {
            decisions[g.pattern] = if (!g.pattern.risky && g.pattern in remembered) Decision.CONFIRMED else Decision.PENDING
        }
        recomputeAll()
        entries.forEach { it.selected = it.status == Status.EMBEDDED_MISSING }
        changed()
    }

    private fun regroup() {
        groups = PatternGrouper.group(entries.map { it.name }, entries.map { it.parsed })
    }

    /** Re-reads the filenames with new parser options (no file access needed). */
    fun reparse() {
        val parser = FilenameDateParser(options.parserOptions)
        entries.forEach { if (it.unsupported == null) it.parsed = parser.parse(it.name) }
        val old = decisions.toMap()
        swapped.clear()
        regroup()
        decisions.clear()
        for (g in groups) decisions[g.pattern] = old[g.pattern] ?: Decision.PENDING
        recomputeAll()
        changed()
    }

    fun decision(e: FileEntry): Decision? = e.parsed?.let { decisions[it.pattern] }

    /** The filename date that may be used: null if none or the group was rejected. */
    private fun effectiveParsed(e: FileEntry): ParsedDate? =
        e.parsed?.takeIf { decisions[it.pattern] != Decision.REJECTED }

    fun recompute(e: FileEntry) {
        val audit = when {
            e.unsupported != null -> Audit(Status.UNSUPPORTED, null)
            e.error != null -> Audit(Status.ERROR, null)
            e.motionPhoto && !options.includeMotionPhotos -> Audit(Status.MOTION_PHOTO, null)
            e.manualDate != null -> Auditor.classify(e.manualDate, true, e.embedded, options.precision)
            else -> effectiveParsed(e).let { p ->
                Auditor.classify(p?.dateTime, p?.hasTime ?: false, e.embedded, options.precision)
            }
        }
        e.status = audit.status
        e.deltaSeconds = audit.deltaSeconds
    }

    fun recomputeAll() = entries.forEach(::recompute)

    fun target(e: FileEntry): LocalDateTime? = e.manualDate ?: effectiveParsed(e)?.dateTime

    /** Why a row can't be written, or null if it can. */
    fun blockReason(e: FileEntry): String? = when {
        e.unsupported != null -> e.unsupported
        e.error != null -> "error: ${e.error}"
        e.excluded -> "excluded"
        e.motionPhoto && !options.includeMotionPhotos -> "Motion Photo (enable in options)"
        e.manualDate != null -> null
        e.parsed == null -> "no date in filename"
        decision(e) == Decision.REJECTED -> "format rejected"
        decision(e) != Decision.CONFIRMED -> "confirm format first"
        e.status == Status.MATCH -> "already matches"
        else -> null
    }

    fun isWritable(e: FileEntry) = blockReason(e) == null && target(e) != null

    fun toWrite(): List<FileEntry> = entries.filter { it.selected && isWritable(it) }

    fun setDecision(pattern: DatePattern, decision: Decision) {
        decisions[pattern] = decision
        recomputeAll()
        if (decision == Decision.CONFIRMED) {
            // newly confirmed groups: pre-select their "date missing" rows
            entries.filter { it.parsed?.pattern == pattern && it.status == Status.EMBEDDED_MISSING }.forEach { it.selected = true }
        }
        changed()
    }

    fun swap(group: PatternGroup) {
        group.members.forEach { i -> entries[i].parsed = entries[i].parsed?.swapped() }
        if (!swapped.add(group.pattern)) swapped.remove(group.pattern)
        recomputeAll()
        changed()
    }

    fun pendingGroups() = groups.count { decisions[it.pattern] == Decision.PENDING }

    fun counts(): Map<Status, Int> = entries.groupingBy { it.status }.eachCount()
}
