package com.example.exifix

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.exifinterface.media.ExifInterface
import com.example.exifix.core.ChannelIO
import com.example.exifix.core.ExifDiff
import com.example.exifix.core.ExifStructure
import com.example.exifix.core.IoCompare
import com.example.exifix.core.JournalRecord
import com.example.exifix.core.JpegSegments
import com.example.exifix.core.RandomAccessIO
import com.example.exifix.core.UnsafeEditException
import com.example.exifix.core.WriteJournal
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/** An interrupted write could not be settled automatically; no further photo writes until it is. */
class PendingRecoveryException(message: String) : IOException(message)

/**
 * Rewrites JPEG metadata so that the original can always be recovered:
 *
 * 1. The document is copied to a private backup (length checked, hashed, synced to disk).
 * 2. A second copy is edited with ExifInterface and checked: image data, appended data
 *    (Motion Photo video) and every non-EXIF segment byte-identical; inside EXIF only the date
 *    tags changed; the photo still decodes to the same size.
 * 3. Free space and "file unchanged since step 1" are checked, the undo entry is written, then
 *    the journal record (both synced).
 * 4. The document is overwritten in place, then read back and compared by SHA-256.
 *    Any failure puts the backup back and verifies it. Only a verified result removes the journal.
 *
 * If the app dies during step 4, [recover] finishes the job on the next start.
 * Blocking: call from a background thread, one write at a time.
 */
class SafeWriter(private val context: Context) {
    private val cr = context.contentResolver
    val journal = WriteJournal(File(context.filesDir, "inflight"), ::syncDir)

    data class Recovery(val name: String, val action: WriteJournal.Action, val detail: String = "")

    fun hasPending(): Boolean = runCatching { journal.current() != null }.getOrDefault(true)

    /**
     * Sets EXIF tags (null removes a tag). [beforeOverwrite] gets the tags as they were and runs
     * right before the document is touched (used for the undo log); it doesn't run if the write
     * is refused earlier.
     */
    fun writeImageTags(uri: Uri, name: String, values: Map<String, String?>, beforeOverwrite: (Map<String, String?>) -> Unit) {
        if (hasPending()) throw PendingRecoveryException("an interrupted write must be settled first")
        journal.reset()
        val backup = journal.backup
        val edited = journal.edited
        var started = false
        try {
            val stat0 = stat(uri)
            stat0.size?.let { requireSpace(context.filesDir.path, 2 * it, "app storage") }
            val originalSha = copyToFile(uri, backup, stat0.size)
            backup.copyTo(edited, overwrite = true)
            val before = exifOf(backup)
            ExifInterface(edited.absolutePath).apply {
                // ExifInterface invents these when they're missing (placeholders, or the JPEG comment
                // copied into UserComment); keep them out unless the photo really has them
                for ((tag, id) in INVENTED_TAGS) if (before?.has(id) != true) setAttribute(tag, null)
                values.forEach { (tag, value) -> setAttribute(tag, value) }
                saveAttributes()
            }
            repairExif(backup, edited)
            checkOnlyDatesChanged(backup, edited, values)
            val growth = edited.length() - backup.length()
            if (growth > 0) volumePath(uri)?.let { requireSpace(it, growth, "the photo's storage") }
            FileOutputStream(edited, true).use { it.fd.sync() }
            val editedSha = sha256(edited)
            val previous = MediaAccess.readTags(ExifInterface(backup.absolutePath))
            if (stat(uri) != stat0) throw IOException("file changed while preparing, left untouched")

            val record = JournalRecord(uri.toString(), name, backup.length(), originalSha, edited.length(), editedSha, System.currentTimeMillis())
            var failure: Exception? = null
            val pfd = cr.openFileDescriptor(uri, "rw") ?: throw IOException("cannot open for writing")
            pfd.use {
                if (it.statSize >= 0 && it.statSize != backup.length()) throw IOException("file changed while preparing, left untouched")
                beforeOverwrite(previous)
                journal.begin(record)
                started = true
                try {
                    copyInto(it.fileDescriptor, edited, restoring = false)
                } catch (ex: Exception) {
                    failure = ex
                }
            }
            val written = failure == null && runCatching { sha256(uri) }.getOrNull() == editedSha
            if (!written) {
                restoreOrKeep(uri, record)
                throw IOException(
                    failure?.let { "write failed (${it.message}); original restored" }
                        ?: "written file didn't match when read back; original restored",
                )
            }
            journal.clear()
        } finally {
            if (!started) runCatching { journal.reset() } // nothing was touched: drop the private copies
        }
    }

    /** Puts the backup back after a failed overwrite. Keeps the journal if that can't be verified. */
    private fun restoreOrKeep(uri: Uri, record: JournalRecord) {
        val ok = runCatching {
            writeBack(uri, journal.backup)
            sha256(uri) == record.originalSha256
        }.getOrDefault(false)
        if (ok) {
            journal.clear()
        } else {
            throw PendingRecoveryException(
                "${record.name} could not be restored right away; the original is kept safe in Exifix and restored on the next start",
            )
        }
    }

    /**
     * Settles an interrupted write (app killed, power loss): if the document holds a mix of
     * original and new bytes, the original is put back; if it is complete or untouched, the
     * leftovers are removed. Returns null if nothing was pending.
     */
    fun recover(): Recovery? {
        val rec = try {
            journal.current()
        } catch (ex: Exception) {
            return Recovery("unknown file", WriteJournal.Action.ASK_USER, "the write journal is unreadable")
        } ?: return null
        if (!journal.backup.exists() || sha256(journal.backup) != rec.originalSha256) {
            return Recovery(rec.name, WriteJournal.Action.ASK_USER, "the kept original is damaged")
        }
        val uri = Uri.parse(rec.uri)
        val currentSha = runCatching { sha256(uri) }.getOrNull()
        val interrupted = currentSha != null && journal.edited.exists() && runCatching {
            withDocument(uri) { doc ->
                FileInputStream(journal.backup).channel.use { o ->
                    FileInputStream(journal.edited).channel.use { e ->
                        IoCompare.looksLikeInterruptedOverwrite(doc, ChannelIO(o), ChannelIO(e))
                    }
                }
            }
        }.getOrDefault(false)
        return when (val action = WriteJournal.decide(rec, currentSha, interrupted)) {
            WriteJournal.Action.COMPLETED, WriteJournal.Action.UNTOUCHED -> {
                journal.clear()
                Recovery(rec.name, action)
            }
            WriteJournal.Action.RESTORE -> {
                val ok = runCatching {
                    writeBack(uri, journal.backup)
                    sha256(uri) == rec.originalSha256
                }.getOrDefault(false)
                if (ok) {
                    journal.clear()
                    Recovery(rec.name, action)
                } else {
                    Recovery(rec.name, WriteJournal.Action.ASK_USER, "restoring failed")
                }
            }
            WriteJournal.Action.ASK_USER -> Recovery(
                rec.name, action,
                if (currentSha == null) "the file can't be opened" else "the file was changed by something else since",
            )
        }
    }

    /** The user chose to put the kept original back even though the file changed since. */
    fun restoreAnyway(): Recovery {
        val rec = journal.current() ?: throw IOException("nothing to restore")
        val uri = Uri.parse(rec.uri)
        writeBack(uri, journal.backup)
        if (sha256(uri) != rec.originalSha256) throw IOException("restored file didn't match when read back")
        journal.clear()
        return Recovery(rec.name, WriteJournal.Action.RESTORE)
    }

    /** Saves the kept original to a document the user picked, then drops the journal. */
    fun saveBackupTo(target: Uri) {
        val rec = journal.current() ?: throw IOException("nothing to save")
        (cr.openOutputStream(target, "wt") ?: throw IOException("cannot open target")).use { out ->
            FileInputStream(journal.backup).use { it.copyTo(out) }
        }
        if (sha256(target) != rec.originalSha256) throw IOException("saved copy didn't match when read back")
        journal.clear()
    }

    fun pendingName(): String? = runCatching { journal.current()?.name }.getOrNull()

    // ------------------------------------------------------------------ checks

    /** The EXIF segment and its parsed content, or null if the file has none (throws if it has several). */
    private fun exifOf(io: RandomAccessIO): Pair<JpegSegments.Segment, ExifStructure>? {
        val exif = JpegSegments.layout(io).let { l -> l.segments.filter { JpegSegments.isExif(io, it) } }
        if (exif.size > 1) throw UnsafeEditException("more than one EXIF block, file left untouched")
        return exif.firstOrNull()?.let { it to ExifStructure.parse(JpegSegments.exifPayload(io, it)) }
    }

    private fun exifOf(f: File): ExifStructure? = FileInputStream(f).channel.use { exifOf(ChannelIO(it))?.second }

    /** Fixes ExifInterface's type codes and entry order in the private copy (see [ExifDiff.repair]). */
    private fun repairExif(original: File, edited: File) {
        val before = exifOf(original)
        val (segment, payload) = FileInputStream(edited).channel.use { ch ->
            val io = ChannelIO(ch)
            val seg = exifOf(io)?.first ?: return
            seg to JpegSegments.exifPayload(io, seg)
        }
        val repaired = ExifDiff.repair(payload, before)
        if (repaired.contentEquals(payload)) return
        java.io.RandomAccessFile(edited, "rw").use { f ->
            f.seek(segment.offset + 10) // marker, length, "Exif\0\0"
            f.write(repaired)
        }
    }

    /**
     * Proves that [edited] differs from [original] only in the EXIF date tags. Throws
     * [UnsafeEditException] otherwise, before anything touches the document.
     */
    private fun checkOnlyDatesChanged(original: File, edited: File, values: Map<String, String?>) {
        FileInputStream(original).channel.use { ca ->
            FileInputStream(edited).channel.use { cb ->
                val a = ChannelIO(ca)
                val b = ChannelIO(cb)
                val la = JpegSegments.layout(a)
                val lb = JpegSegments.layout(b)

                // image data and anything appended (e.g. Motion Photo video): byte-identical
                val tail = a.size - la.scanOffset
                if (b.size - lb.scanOffset != tail || !IoCompare.rangesEqual(a, la.scanOffset, b, lb.scanOffset, tail)) {
                    throw UnsafeEditException("image data would change, file left untouched")
                }

                // every other segment (JFIF, XMP, ICC profile, tables, ...): same order, byte-identical
                val exifA = la.segments.filter { JpegSegments.isExif(a, it) }
                val exifB = lb.segments.filter { JpegSegments.isExif(b, it) }
                if (exifA.size > 1) throw UnsafeEditException("more than one EXIF block, file left untouched")
                if (exifB.size != 1) throw UnsafeEditException("EXIF block missing after rewrite, file left untouched")
                val otherA = la.segments - exifA.toSet()
                val otherB = lb.segments - exifB.toSet()
                val sameOthers = otherA.size == otherB.size && otherA.zip(otherB).all { (x, y) ->
                    x.marker == y.marker && x.length == y.length && IoCompare.rangesEqual(a, x.offset, b, y.offset, x.length)
                }
                if (!sameOthers) throw UnsafeEditException("other JPEG metadata would change, file left untouched")

                // inside EXIF: only the date tags
                val before = exifA.firstOrNull()?.let { ExifStructure.parse(JpegSegments.exifPayload(a, it)) }
                val after = ExifStructure.parse(JpegSegments.exifPayload(b, exifB.single()))
                val expected = values.mapKeys { (tag, _) -> MediaAccess.TAG_IDS.getValue(tag) }
                val problems = ExifDiff.problems(before, after, expected, JpegSegments.frameSize(a, la))
                if (problems.isNotEmpty()) {
                    val more = if (problems.size > 3) " (+${problems.size - 3} more)" else ""
                    throw UnsafeEditException("other EXIF data would change: ${problems.take(3).joinToString("; ")}$more – file left untouched")
                }
            }
        }
        val sizeA = bounds(original)
        if (sizeA.first <= 0 || bounds(edited) != sizeA) throw UnsafeEditException("photo wouldn't decode the same, file left untouched")
    }

    private fun bounds(f: File): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, o)
        return o.outWidth to o.outHeight
    }

    private data class DocStat(val size: Long?, val modified: Long?)

    private fun stat(uri: Uri): DocStat = try {
        cr.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)
            ?.use { c ->
                if (!c.moveToFirst()) DocStat(null, null)
                else DocStat(if (c.isNull(0)) null else c.getLong(0), if (c.isNull(1)) null else c.getLong(1))
            } ?: DocStat(null, null)
    } catch (_: Exception) {
        DocStat(null, null)
    }

    private fun requireSpace(path: String, bytes: Long, where: String) {
        val free = runCatching { StatFs(path).availableBytes }.getOrNull() ?: return
        if (free < bytes + MIN_FREE) throw IOException("not enough free space in $where, file left untouched")
    }

    /** Filesystem path of the volume holding [uri] (local storage / SD card only), for free-space checks. */
    private fun volumePath(uri: Uri): String? = try {
        if (uri.authority != "com.android.externalstorage.documents") {
            null
        } else {
            val volume = DocumentsContract.getDocumentId(uri).substringBefore(':')
            @Suppress("DEPRECATION")
            if (volume.equals("primary", true)) Environment.getExternalStorageDirectory().path else "/storage/$volume"
        }
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------ I/O

    /** Copies the document to [file] and syncs it. Returns its SHA-256. Fails on a short read. */
    private fun copyToFile(uri: Uri, file: File, expectedSize: Long?): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var copied = 0L
        val pfd = cr.openFileDescriptor(uri, "r") ?: throw IOException("cannot open")
        val statSize = pfd.use {
            FileInputStream(it.fileDescriptor).use { input ->
                FileOutputStream(file).use { out ->
                    val buf = ByteArray(CHUNK)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        copied += n
                    }
                    out.fd.sync()
                }
            }
            it.statSize
        }
        if ((statSize >= 0 && copied != statSize) || (expectedSize != null && copied != expectedSize)) {
            throw IOException("could not read the whole file, left untouched")
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Overwrites the document with [src] from position 0, truncates and syncs. */
    private fun writeBack(uri: Uri, src: File) {
        val pfd = cr.openFileDescriptor(uri, "rw") ?: throw IOException("cannot open for writing")
        pfd.use {
            if (Faults.hit(context, "restore-error")) throw IOException("injected restore error")
            copyInto(it.fileDescriptor, src, restoring = true)
        }
    }

    private fun copyInto(fd: java.io.FileDescriptor, src: File, restoring: Boolean) {
        // Streams created from a FileDescriptor don't own it; the pfd closes it.
        val out = FileOutputStream(fd).channel
        FileInputStream(src).channel.use { input ->
            val size = input.size()
            val buf = ByteBuffer.allocate(CHUNK)
            var pos = 0L
            while (pos < size) {
                if (!restoring && pos >= size / 2) injectMidWriteFault(out)
                buf.clear()
                val n = input.read(buf, pos)
                if (n <= 0) throw IOException("short read from private copy")
                buf.flip()
                var written = 0
                while (buf.hasRemaining()) written += out.write(buf, pos + written)
                pos += n
            }
            out.truncate(size)
            if (!restoring && Faults.hit(context, "write-corrupt")) out.write(ByteBuffer.wrap(byteArrayOf(0x55)), size / 2)
            out.force(true)
        }
    }

    /** Debug builds only: simulate an I/O error or a crash half-way through the overwrite. */
    private fun injectMidWriteFault(out: java.nio.channels.FileChannel) {
        if (Faults.hit(context, "write-error")) throw IOException("injected write error")
        if (Faults.hit(context, "write-kill")) {
            out.force(true)
            Process.killProcess(Process.myPid())
        }
    }

    private fun <T> withDocument(uri: Uri, block: (RandomAccessIO) -> T): T {
        val pfd = cr.openFileDescriptor(uri, "r") ?: throw IOException("cannot open")
        return pfd.use { block(ChannelIO(FileInputStream(it.fileDescriptor).channel)) }
    }

    private fun sha256(uri: Uri): String = withDocument(uri, IoCompare::sha256)

    private fun sha256(f: File): String = FileInputStream(f).channel.use { IoCompare.sha256(ChannelIO(it)) }

    private fun syncDir(dir: File) {
        try {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        } catch (_: Exception) {
            // best effort: file contents are synced individually
        }
    }

    companion object {
        private const val CHUNK = 64 * 1024
        private val INVENTED_TAGS = mapOf(
            ExifInterface.TAG_IMAGE_WIDTH to 0x0100,
            ExifInterface.TAG_IMAGE_LENGTH to 0x0101,
            ExifInterface.TAG_ORIENTATION to 0x0112,
            ExifInterface.TAG_LIGHT_SOURCE to 0x9208,
            ExifInterface.TAG_USER_COMMENT to 0x9286,
        )
        /** Headroom left on a volume after a write, so a nearly full phone isn't pushed to zero. */
        private const val MIN_FREE = 16L * 1024 * 1024
    }
}

/**
 * Fault injection for testing the recovery paths (debug builds only; compiled out of release
 * builds). Tokens are read from `files/faults` (comma separated) and each one fires once.
 */
object Faults {
    fun hit(context: Context, token: String): Boolean {
        if (!BuildConfig.DEBUG) return false
        val f = File(context.filesDir, "faults")
        if (!f.exists()) return false
        val tokens = f.readText().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (token !in tokens) return false
        val rest = tokens - token
        if (rest.isEmpty()) f.delete() else f.writeText(rest.joinToString(","))
        return true
    }
}
