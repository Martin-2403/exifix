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
import com.example.exifix.core.MediaKind
import com.example.exifix.core.MotionPhotoDetector
import com.example.exifix.core.RandomAccessIO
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
        (cr.openInputStream(uri) ?: throw IOException("cannot open")).use { input -> readTags(ExifInterface(input)) }

    /** Cheap sanity check so obviously broken files are reported at scan time. */
    fun looksLikeJpeg(uri: Uri): Boolean =
        (cr.openInputStream(uri) ?: throw IOException("cannot open")).use { input ->
            val b = ByteArray(3)
            input.read(b) == 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        }

    fun readImageDate(uri: Uri): LocalDateTime? = embeddedDateFromTags(readImageTags(uri))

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
        /** TIFF tag numbers of [DATE_TAGS] and [OFFSET_TAGS], for the byte-level EXIF check. */
        val TAG_IDS = mapOf(
            ExifInterface.TAG_DATETIME to 0x0132,
            ExifInterface.TAG_DATETIME_ORIGINAL to 0x9003,
            ExifInterface.TAG_DATETIME_DIGITIZED to 0x9004,
            ExifInterface.TAG_OFFSET_TIME to 0x9010,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL to 0x9011,
            ExifInterface.TAG_OFFSET_TIME_DIGITIZED to 0x9012,
        )

        /** Date + offset tags as stored in the file; values ExifInterface synthesized (no file offset) count as absent. */
        fun readTags(exif: ExifInterface): Map<String, String?> =
            (DATE_TAGS + OFFSET_TAGS).associateWith { tag ->
                exif.getAttribute(tag)?.takeIf {
                    val range = runCatching { exif.getAttributeRange(tag) }.getOrNull()
                    range != null && range[0] >= 0
                }
            }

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
