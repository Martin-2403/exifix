package com.example.exifix

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.exifix.core.FilenameDateParser
import com.example.exifix.core.MediaKind
import com.example.exifix.core.Mp4Metadata
import com.example.exifix.core.UndoEntry
import com.example.exifix.core.UndoLog
import com.example.exifix.core.WriteJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

/** Runs scan / apply / undo jobs. Called from [JobService] on a background dispatcher. */
class JobRunner(private val context: Context, private val progress: (title: String, done: Int, total: Int, msg: String) -> Unit) {
    private val media = MediaAccess(context)
    private val writer = SafeWriter(context)
    private val zone: ZoneId = ZoneId.systemDefault()
    private val undoLog = UndoLog(File(context.filesDir, "undo"))

    private fun cancelled() = Session.cancelRequested

    // ------------------------------------------------------------------ scan

    suspend fun scan(req: JobRequest.Scan): JobSummary {
        val refs = if (req.treeUri != null) {
            media.listTree(req.treeUri, req.options.includeSubfolders, ::cancelled) { n ->
                if (n % 50 == 0) progress("Listing files", n, 0, "$n files found")
            }
        } else {
            req.files.map(media::describe)
        }
        val parser = FilenameDateParser(req.options.parserOptions)
        val entries = ArrayList<FileEntry>(refs.size)
        for ((i, ref) in refs.withIndex()) {
            if (cancelled()) break
            progress("Scanning", i, refs.size, ref.name)
            val kind = media.kindOf(ref.name, ref.mime)
            val e = FileEntry(ref.uri, ref.name, ref.path, ref.mime, kind)
            if (kind == MediaKind.OTHER) {
                e.unsupported = media.unsupportedReason(ref.name, ref.mime)
            } else {
                e.parsed = parser.parse(ref.name)
                try {
                    readEmbedded(e)
                } catch (ex: Exception) {
                    e.error = ex.message ?: ex.javaClass.simpleName
                }
            }
            entries += e
        }
        val remembered = Prefs(context).rememberedPatterns()
        val wasCancelled = cancelled()
        withContext(Dispatchers.Main) {
            Session.publishScan(entries, remembered)
        }
        // the per-status counts are shown live from Session; only the outcome goes here
        return JobSummary(
            JobSummary.Kind.SCAN,
            title = if (wasCancelled) "Scan cancelled" else "Scan finished",
            note = if (wasCancelled) "Stopped after ${entries.size} of ${refs.size} files." else "${entries.size} files scanned.",
        )
    }

    private fun readEmbedded(e: FileEntry) {
        when (e.kind) {
            MediaKind.IMAGE -> {
                if (!media.looksLikeJpeg(e.uri)) throw java.io.IOException("not a valid JPEG")
                e.embedded = media.readImageDate(e.uri)
                e.motionPhoto = media.isMotionPhoto(e.uri)
            }
            MediaKind.VIDEO -> e.embedded = media.withVideo(e.uri, write = false) { io ->
                Mp4Metadata.readCreationTime(io)?.let { LocalDateTime.ofInstant(it, zone) }
            }
            MediaKind.OTHER -> Unit
        }
    }

    // ------------------------------------------------------------------ apply

    suspend fun apply(req: JobRequest.Apply): JobSummary {
        val batch = undoLog.startBatch()
        var written = 0
        var verifyFailed = 0
        var failed = 0
        val touched = mutableListOf<Uri>()
        var stoppedBy: PendingRecoveryException? = null
        try {
            for ((i, pair) in req.items.withIndex()) {
                if (cancelled()) break
                val (e, target) = pair
                progress("Writing dates", i, req.items.size, e.name)
                var result: WriteResult
                var message: String? = null
                var newEmbedded: LocalDateTime? = e.embedded
                try {
                    val ok = when (e.kind) {
                        MediaKind.IMAGE -> writeImage(e, target, batch, req.options.writeOffset)
                        MediaKind.VIDEO -> writeVideo(e, target, batch)
                        MediaKind.OTHER -> throw IllegalStateException("unsupported")
                    }
                    touched += e.uri
                    newEmbedded = try { reReadEmbedded(e) } catch (_: Exception) { null }
                    result = if (ok) WriteResult.WRITTEN else WriteResult.VERIFY_FAILED
                    if (!ok) message = "read-back value differs"
                } catch (ex: Exception) {
                    Log.w(TAG, "write failed for ${e.name}", ex)
                    result = WriteResult.FAILED
                    message = ex.message ?: ex.javaClass.simpleName
                    if (ex is PendingRecoveryException) stoppedBy = ex
                }
                when (result) {
                    WriteResult.WRITTEN -> written++
                    WriteResult.VERIFY_FAILED -> verifyFailed++
                    else -> failed++
                }
                withContext(Dispatchers.Main) {
                    e.result = result
                    e.resultMessage = message
                    e.embedded = newEmbedded
                    if (result == WriteResult.WRITTEN) e.selected = false
                    Session.recompute(e)
                    if (i % 20 == 0) Session.changed()
                }
                if (stoppedBy != null) break
            }
        } finally {
            batch.finish()
            media.requestMediaRescan(touched)
            withContext(Dispatchers.Main) { Session.changed() }
        }
        val wasCancelled = cancelled()
        // the failed file's original couldn't be put back right away: retry once now
        val recoveryNote = if (stoppedBy != null) recover()?.note else null
        return JobSummary(
            JobSummary.Kind.WRITE,
            title = when {
                stoppedBy != null -> "Last write (stopped)"
                wasCancelled -> "Last write (cancelled)"
                else -> "Last write"
            },
            items = listOf(
                JobSummary.Item("Written", written, JobSummary.Tone.GOOD),
                JobSummary.Item("Verify failed", verifyFailed, JobSummary.Tone.BAD),
                JobSummary.Item("Failed", failed, JobSummary.Tone.BAD),
                JobSummary.Item("Not processed", req.items.size - written - verifyFailed - failed, JobSummary.Tone.NEUTRAL),
            ),
            note = listOfNotNull(
                stoppedBy?.message?.let { "Stopped: $it." },
                recoveryNote,
                "Undo is available.".takeIf { written + verifyFailed > 0 },
            ).joinToString(" "),
        )
    }

    private fun writeImage(e: FileEntry, target: LocalDateTime, batch: UndoLog.Batch, writeOffset: Boolean): Boolean {
        val value = MediaAccess.EXIF_FORMAT.format(target)
        val values = MediaAccess.DATE_TAGS.associateWith { value } +
            if (writeOffset) MediaAccess.OFFSET_TAGS.associateWith { MediaAccess.exifOffset(target, zone) } else emptyMap()
        writer.writeImageTags(e.uri, e.name, values) { before ->
            batch.append(UndoEntry(e.uri.toString(), e.name, MediaKind.IMAGE, value, previousTags = before))
        }
        val after = media.readImageTags(e.uri)
        return values.all { (k, v) -> after[k] == v }
    }

    private fun writeVideo(e: FileEntry, target: LocalDateTime, batch: UndoLog.Batch): Boolean {
        val instant = target.atZone(zone).toInstant()
        var sizeBefore = 0L
        media.withVideo(e.uri, write = true) { io ->
            sizeBefore = io.size
            val fields = Mp4Metadata.findTimeFields(io)
            batch.append(
                UndoEntry(
                    e.uri.toString(), e.name, MediaKind.VIDEO,
                    Mp4Metadata.toMp4Seconds(instant).toString(), previousFields = fields,
                ),
            )
            Mp4Metadata.writeTime(io, instant)
        }
        return media.withVideo(e.uri, write = false) { io ->
            io.size == sizeBefore && Mp4Metadata.findTimeFields(io).all { it.value == Mp4Metadata.toMp4Seconds(instant) }
        }
    }

    private fun reReadEmbedded(e: FileEntry): LocalDateTime? = when (e.kind) {
        MediaKind.IMAGE -> media.readImageDate(e.uri)
        MediaKind.VIDEO -> media.withVideo(e.uri, false) { io ->
            Mp4Metadata.readCreationTime(io)?.let { LocalDateTime.ofInstant(it, zone) }
        }
        MediaKind.OTHER -> null
    }

    // ------------------------------------------------------------------ undo

    suspend fun undo(): JobSummary {
        val batchFile = undoLog.latest() ?: return JobSummary(JobSummary.Kind.UNDO, "Undo", note = "Nothing to undo.")
        val items = undoLog.read(batchFile)
        var restored = 0
        var changedSince = 0
        var failed = 0
        val touched = mutableListOf<Uri>()
        var undoStoppedBy: PendingRecoveryException? = null
        for ((i, item) in items.withIndex()) {
            if (cancelled() || undoStoppedBy != null) break
            progress("Undoing last batch", i, items.size, item.name)
            val uri = Uri.parse(item.uri)
            val outcome = try {
                when (item.kind) {
                    MediaKind.IMAGE -> {
                        val currentTags = media.readImageTags(uri)
                        val current = currentTags[MediaAccess.DATE_TAGS.first()]
                        if (item.previousTags.all { (k, v) -> currentTags[k] == v }) {
                            WriteResult.RESTORED // write never happened (e.g. refused): already original
                        } else if (!UndoLog.canRestore(current, item)) {
                            WriteResult.NOT_RESTORED
                        } else {
                            writer.writeImageTags(uri, item.name, item.previousTags) { }
                            val after = media.readImageTags(uri)
                            if (item.previousTags.all { (k, v) -> after[k] == v }) WriteResult.RESTORED else WriteResult.VERIFY_FAILED
                        }
                    }
                    MediaKind.VIDEO -> media.withVideo(uri, write = true) { io ->
                        val fieldsNow = Mp4Metadata.findTimeFields(io)
                        if (fieldsNow.map { it.value } == item.previousFields.map { it.value }) {
                            WriteResult.RESTORED // already original
                        } else if (!UndoLog.canRestoreVideo(fieldsNow, item)) {
                            WriteResult.NOT_RESTORED
                        } else {
                            Mp4Metadata.restore(io, item.previousFields)
                            val now = Mp4Metadata.findTimeFields(io)
                            if (now.map { it.value } == item.previousFields.map { it.value }) WriteResult.RESTORED else WriteResult.VERIFY_FAILED
                        }
                    }
                    MediaKind.OTHER -> WriteResult.NOT_RESTORED
                }
            } catch (ex: Exception) {
                Log.w(TAG, "undo failed for ${item.name}", ex)
                if (ex is PendingRecoveryException) undoStoppedBy = ex
                WriteResult.FAILED
            }
            when (outcome) {
                WriteResult.RESTORED -> { restored++; touched += uri }
                WriteResult.NOT_RESTORED -> changedSince++
                else -> failed++
            }
            withContext(Dispatchers.Main) {
                Session.entries.firstOrNull { it.uri == uri }?.let { e ->
                    e.result = outcome
                    e.resultMessage = if (outcome == WriteResult.NOT_RESTORED) "changed since, left as is" else null
                }
            }
        }
        if (!cancelled() && failed == 0) undoLog.discard(batchFile)
        media.requestMediaRescan(touched)
        // refresh embedded dates of restored rows
        val toRefresh = withContext(Dispatchers.Main) { Session.entries.filter { it.uri in touched } }
        val refreshed = toRefresh.map { it to (try { reReadEmbedded(it) } catch (_: Exception) { null }) }
        withContext(Dispatchers.Main) {
            refreshed.forEach { (e, d) -> e.embedded = d; Session.recompute(e) }
            Session.changed()
        }
        val wasCancelled = cancelled()
        val recoveryNote = if (undoStoppedBy != null) recover()?.note else null
        return JobSummary(
            JobSummary.Kind.UNDO,
            title = if (wasCancelled) "Last undo (cancelled)" else "Last undo",
            items = listOf(
                JobSummary.Item("Restored", restored, JobSummary.Tone.GOOD),
                JobSummary.Item("Changed since, left as is", changedSince, JobSummary.Tone.NEUTRAL),
                JobSummary.Item("Failed", failed, JobSummary.Tone.BAD),
                JobSummary.Item("Not processed", items.size - restored - changedSince - failed, JobSummary.Tone.NEUTRAL),
            ),
            note = when {
                undoStoppedBy != null -> "Stopped: ${undoStoppedBy.message}. ${recoveryNote.orEmpty()}"
                wasCancelled -> "Tap Undo again to continue."
                failed > 0 -> "The batch is kept so you can retry."
                else -> ""
            },
        )
    }

    // ------------------------------------------------------------------ recovery

    /**
     * Settles a photo write that was interrupted (app killed, power loss). Runs before every job.
     * Returns null if nothing was pending.
     */
    suspend fun recover(req: JobRequest.Recover? = null): JobSummary? {
        val outcome = try {
            when {
                req?.saveTo != null -> writer.pendingName()?.let { name ->
                    writer.saveBackupTo(req.saveTo)
                    SafeWriter.Recovery(name, WriteJournal.Action.COMPLETED, "saved")
                }
                req?.force == true -> writer.restoreAnyway()
                else -> writer.recover()
            }
        } catch (ex: Exception) {
            Log.w(TAG, "recovery failed", ex)
            SafeWriter.Recovery(writer.pendingName() ?: "unknown file", WriteJournal.Action.ASK_USER, ex.message ?: "error")
        } ?: return null
        withContext(Dispatchers.Main) {
            Session.recoveryNeeded = outcome.takeIf { it.action == WriteJournal.Action.ASK_USER }
        }
        val (title, note) = when (outcome.action) {
            WriteJournal.Action.RESTORE -> "Interrupted write repaired" to "${outcome.name}: the original was restored."
            WriteJournal.Action.COMPLETED -> if (outcome.detail == "saved") {
                "Original saved" to "${outcome.name}: the kept original was saved."
            } else {
                "Interrupted write checked" to "${outcome.name}: the write had completed."
            }
            WriteJournal.Action.UNTOUCHED -> "Interrupted write checked" to "${outcome.name}: the file was not changed."
            WriteJournal.Action.ASK_USER -> "Interrupted write needs attention" to
                "${outcome.name}: ${outcome.detail}. The original is kept safe in Exifix."
        }
        return JobSummary(
            if (outcome.action == WriteJournal.Action.ASK_USER) JobSummary.Kind.FAILED else JobSummary.Kind.RECOVER,
            title, note = note,
        )
    }

    companion object {
        private const val TAG = "Exifix"
    }
}
