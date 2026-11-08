package com.example.exifix

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.exifix.core.FilenameDateParser
import com.example.exifix.core.MediaKind
import com.example.exifix.core.Mp4Metadata
import com.example.exifix.core.UndoEntry
import com.example.exifix.core.UndoLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

/** Runs scan / apply / undo jobs. Called from [JobService] on a background dispatcher. */
class JobRunner(private val context: Context, private val progress: (title: String, done: Int, total: Int, msg: String) -> Unit) {
    private val media = MediaAccess(context)
    private val zone: ZoneId = ZoneId.systemDefault()
    private val undoLog = UndoLog(File(context.filesDir, "undo"))

    private fun cancelled() = Session.cancelRequested

    // ------------------------------------------------------------------ scan

    suspend fun scan(req: JobRequest.Scan): String {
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
        return (if (wasCancelled) "Scan cancelled after ${entries.size} files. " else "Scanned ${entries.size} files. ") +
            summarize(entries)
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

    private fun summarize(entries: List<FileEntry>): String =
        entries.groupingBy { it.status }.eachCount().entries.sortedBy { it.key.ordinal }
            .joinToString(", ") { "${it.value} ${it.key.label.lowercase()}" }

    // ------------------------------------------------------------------ apply

    suspend fun apply(req: JobRequest.Apply): String {
        val batch = undoLog.startBatch()
        var written = 0
        var verifyFailed = 0
        var failed = 0
        val touched = mutableListOf<Uri>()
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
            }
        } finally {
            batch.finish()
            media.requestMediaRescan(touched)
            withContext(Dispatchers.Main) { Session.changed() }
        }
        val prefix = if (cancelled()) "Cancelled. " else ""
        return "${prefix}Written: $written, verify failed: $verifyFailed, failed: $failed." +
            if (written + verifyFailed > 0) " Undo is available." else ""
    }

    private fun writeImage(e: FileEntry, target: LocalDateTime, batch: UndoLog.Batch, writeOffset: Boolean): Boolean {
        val value = MediaAccess.EXIF_FORMAT.format(target)
        val values = MediaAccess.DATE_TAGS.associateWith { value } +
            if (writeOffset) MediaAccess.OFFSET_TAGS.associateWith { MediaAccess.exifOffset(target, zone) } else emptyMap()
        val before = media.readImageTags(e.uri) // date + offset tags, for undo
        batch.append(UndoEntry(e.uri.toString(), e.name, MediaKind.IMAGE, value, previousTags = before))
        media.writeImageTags(e.uri, values, requireSameTail = e.motionPhoto)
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

    suspend fun undo(): String {
        val batchFile = undoLog.latest() ?: return "Nothing to undo."
        val items = undoLog.read(batchFile)
        var restored = 0
        var changedSince = 0
        var failed = 0
        val touched = mutableListOf<Uri>()
        for ((i, item) in items.withIndex()) {
            if (cancelled()) break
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
                            media.writeImageTags(uri, item.previousTags, requireSameTail = media.isMotionPhoto(uri))
                            val after = media.readImageTags(uri)
                            if (item.previousTags.all { (k, v) -> after[k] == v }) WriteResult.RESTORED else WriteResult.VERIFY_FAILED
                        }
                    }
                    MediaKind.VIDEO -> media.withVideo(uri, write = true) { io ->
                        val fieldsNow = Mp4Metadata.findTimeFields(io)
                        val current = fieldsNow.first { it.box == "mvhd" }.value.toString()
                        if (fieldsNow.map { it.value } == item.previousFields.map { it.value }) {
                            WriteResult.RESTORED // already original
                        } else if (!UndoLog.canRestore(current, item)) {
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
        val prefix = if (cancelled()) "Cancelled. " else ""
        return "${prefix}Undo: restored $restored, changed since (left as is) $changedSince, failed $failed." +
            (if (cancelled()) " Tap Undo again to continue." else "") +
            if (failed > 0) " The batch is kept so you can retry." else ""
    }

    companion object {
        private const val TAG = "Exifix"
    }
}
