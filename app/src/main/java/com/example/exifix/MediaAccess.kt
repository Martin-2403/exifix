package com.example.exifix

import android.content.ContentResolver
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.example.exifix.core.ChannelIO
import com.example.exifix.core.JpegSegments
import com.example.exifix.core.MediaKind
import com.example.exifix.core.MotionPhotoDetector
import com.example.exifix.core.RandomAccessIO
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class FileRef(val uri: Uri, val name: String, val path: String, val mime: String)

/** All file access via the Storage Access Framework. Blocking: call from a background thread. */
class MediaAccess(private val context: Context) {
    private val cr: ContentResolver = context.contentResolver

    // ---------------------------------------------------------------- listing

    /** Recursively lists images and videos below a tree URI picked with ACTION_OPEN_DOCUMENT_TREE. */
    fun listTree(treeUri: Uri, recursive: Boolean, isCancelled: () -> Boolean, onFound: (Int) -> Unit): List<FileRef> {
        val result = mutableListOf<FileRef>()
        val queue = ArrayDeque<Pair<String, String>>()
        queue += DocumentsContract.getTreeDocumentId(treeUri) to ""
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        while (queue.isNotEmpty() && !isCancelled()) {
            val (docId, relPath) = queue.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            cr.query(children, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    if (name.startsWith(".")) continue // hidden files, .thumbnails, .trashed-*
                    val path = if (relPath.isEmpty()) name else "$relPath/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (recursive) queue += id to path
                    } else if (mime.startsWith("image/") || mime.startsWith("video/") || kindOf(name, mime) != MediaKind.OTHER) {
                        result += FileRef(DocumentsContract.buildDocumentUriUsingTree(treeUri, id), name, path, mime)
                        onFound(result.size)
                    }
                }
            }
        }
        return result
    }

    /** Name and MIME type for a single picked document. */
    fun describe(uri: Uri): FileRef {
        var name = uri.lastPathSegment ?: "file"
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { name = it }
        }
        return FileRef(uri, name, name, cr.getType(uri) ?: "")
    }

    // ---------------------------------------------------------------- types

    fun kindOf(name: String, mime: String): MediaKind {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            mime == "image/jpeg" || ext == "jpg" || ext == "jpeg" -> MediaKind.IMAGE
            mime in VIDEO_MIMES || ext in VIDEO_EXTS -> MediaKind.VIDEO
            else -> MediaKind.OTHER
        }
    }

    fun unsupportedReason(name: String, mime: String): String {
        val ext = name.substringAfterLast('.', "").uppercase()
        return when {
            mime.startsWith("image/") -> "${ext.ifEmpty { mime }} not writable (JPEG only)"
            mime.startsWith("video/") -> "${ext.ifEmpty { mime }} not supported (MP4/MOV/3GP only)"
            else -> "unsupported file type"
        }
    }

    // ---------------------------------------------------------------- images

    /**
     * The date tags as they are stored in the file. ExifInterface synthesizes `DateTime` from
     * `DateTimeOriginal` when it is missing; such values have no file offset and are reported as
     * absent (null), so undo restores the file faithfully.
     */
    fun readImageTags(uri: Uri): Map<String, String?> =
        (cr.openInputStream(uri) ?: throw IOException("cannot open")).use { input ->
            val exif = ExifInterface(input)
            (DATE_TAGS + OFFSET_TAGS).associateWith { tag ->
                exif.getAttribute(tag)?.takeIf {
                    val range = runCatching { exif.getAttributeRange(tag) }.getOrNull()
                    range != null && range[0] >= 0
                }
            }
        }

    /** Cheap sanity check so obviously broken files are reported at scan time. */
    fun looksLikeJpeg(uri: Uri): Boolean =
        (cr.openInputStream(uri) ?: throw IOException("cannot open")).use { input ->
            val b = ByteArray(3)
            input.read(b) == 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        }

    fun readImageDate(uri: Uri): LocalDateTime? = embeddedDateFromTags(readImageTags(uri))

    /**
     * Writes EXIF tags (null removes a tag). The rewrite happens on a private copy first; for
     * Motion Photos the bytes after the JPEG image are compared before anything touches the
     * original. The original is then overwritten and truncated to the new length.
     */
    fun writeImageTags(uri: Uri, values: Map<String, String?>, requireSameTail: Boolean) {
        val work = File(context.cacheDir, "work").apply { mkdirs() }
        val original = File(work, "original.jpg")
        val edited = File(work, "edited.jpg")
        try {
            (cr.openInputStream(uri) ?: throw IOException("cannot open")).use { input ->
                original.outputStream().use { input.copyTo(it) }
            }
            original.copyTo(edited, overwrite = true)
            val exif = ExifInterface(edited.absolutePath)
            values.forEach { (tag, value) -> exif.setAttribute(tag, value) }
            exif.saveAttributes()

            if (requireSameTail) {
                // Only segments before the image data may change; image data and an appended
                // video (everything from SOS to the end) must be byte-identical.
                val sos = FileInputStream(original).channel.use { JpegSegments.scanDataOffset(ChannelIO(it)) }
                if (!tailsEqual(original, edited, original.length() - sos)) {
                    throw IOException("embedded video would change, file left untouched")
                }
            }

            val pfd = cr.openFileDescriptor(uri, "rw") ?: throw IOException("cannot open for writing")
            pfd.use {
                val out = FileOutputStream(it.fileDescriptor).channel
                FileInputStream(edited).channel.use { src ->
                    var pos = 0L
                    val size = src.size()
                    val buf = ByteBuffer.allocate(64 * 1024)
                    while (pos < size) {
                        buf.clear()
                        val n = src.read(buf, pos)
                        if (n <= 0) break
                        buf.flip()
                        var written = 0
                        while (buf.hasRemaining()) written += out.write(buf, pos + written)
                        pos += n
                    }
                    out.truncate(size)
                    out.force(true)
                }
            }
        } finally {
            original.delete()
            edited.delete()
        }
    }

    /** Compares the last [n] bytes of two files in chunks. */
    private fun tailsEqual(a: File, b: File, n: Long): Boolean {
        if (n <= 0 || n > a.length() || n > b.length()) return false
        FileInputStream(a).channel.use { ca ->
            FileInputStream(b).channel.use { cb ->
                val ioA = ChannelIO(ca)
                val ioB = ChannelIO(cb)
                val bufA = ByteArray(64 * 1024)
                val bufB = ByteArray(64 * 1024)
                var done = 0L
                while (done < n) {
                    val len = minOf(bufA.size.toLong(), n - done).toInt()
                    ioA.readFully(a.length() - n + done, bufA, len)
                    ioB.readFully(b.length() - n + done, bufB, len)
                    for (i in 0 until len) if (bufA[i] != bufB[i]) return false
                    done += len
                }
            }
        }
        return true
    }

    fun isMotionPhoto(uri: Uri): Boolean {
        val pfd = cr.openFileDescriptor(uri, "r") ?: return false
        return pfd.use {
            val ch = FileInputStream(it.fileDescriptor).channel
            val size = ch.size()
            val head = ByteArray(minOf(MotionPhotoDetector.HEAD_BYTES.toLong(), size).toInt())
            ch.read(ByteBuffer.wrap(head), 0)
            val tailLen = minOf(MotionPhotoDetector.TAIL_BYTES.toLong(), size).toInt()
            val tail = ByteArray(tailLen)
            ch.read(ByteBuffer.wrap(tail), size - tailLen)
            MotionPhotoDetector.isMotionPhoto(head, tail)
        }
    }

    // ---------------------------------------------------------------- videos

    fun <T> withVideo(uri: Uri, write: Boolean, block: (RandomAccessIO) -> T): T {
        val pfd = cr.openFileDescriptor(uri, if (write) "rw" else "r") ?: throw IOException("cannot open")
        return pfd.use {
            // Streams created from a FileDescriptor don't own it; the pfd closes it.
            val read = FileInputStream(it.fileDescriptor).channel
            val writeCh = if (write) FileOutputStream(it.fileDescriptor).channel else null
            block(ChannelIO(read, writeCh))
        }
    }

    // ---------------------------------------------------------------- gallery refresh

    /** Best effort: map SAF document URIs on external storage to paths and ask MediaStore to rescan them. */
    fun requestMediaRescan(uris: List<Uri>) {
        val paths = uris.mapNotNull(::localPath)
        if (paths.isNotEmpty()) MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
    }

    private fun localPath(uri: Uri): String? = try {
        if (uri.authority != "com.android.externalstorage.documents") {
            null
        } else {
            val docId = DocumentsContract.getDocumentId(uri)
            val volume = docId.substringBefore(':')
            val rel = docId.substringAfter(':', "")
            @Suppress("DEPRECATION")
            val root = if (volume.equals("primary", true)) Environment.getExternalStorageDirectory().path else "/storage/$volume"
            "$root/$rel"
        }
    } catch (_: Exception) {
        null
    }

    companion object {
        val DATE_TAGS = listOf(
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_DATETIME,
        )
        val OFFSET_TAGS = listOf(
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME,
        )
        val EXIF_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
        private val OFFSET_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("xxx")

        /** EXIF offset string ("+02:00", "+00:00") of [zone] at [dateTime]. */
        fun exifOffset(dateTime: LocalDateTime, zone: java.time.ZoneId): String =
            OFFSET_FORMAT.format(zone.rules.getOffset(dateTime))
        private val VIDEO_MIMES = setOf("video/mp4", "video/quicktime", "video/3gpp", "video/3gpp2", "video/x-m4v")
        private val VIDEO_EXTS = setOf("mp4", "mov", "3gp", "3g2", "m4v")

        fun parseExif(value: String?): LocalDateTime? {
            val v = value?.trim()?.takeIf { it.length >= 19 && !it.startsWith("0000") } ?: return null
            return try {
                LocalDateTime.parse(v.substring(0, 19), EXIF_FORMAT)
            } catch (_: Exception) {
                null
            }
        }

        fun embeddedDateFromTags(tags: Map<String, String?>): LocalDateTime? =
            DATE_TAGS.firstNotNullOfOrNull { parseExif(tags[it]) }
    }
}
