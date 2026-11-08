package com.example.exifix.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class MediaKind { IMAGE, VIDEO, OTHER }

/**
 * What a file looked like before Exifix wrote to it.
 * Images: [previousTags] (EXIF tag -> value, null = tag was absent).
 * Videos: [previousFields] (raw MP4 timestamp fields).
 * [writtenValue] is what Exifix wrote (EXIF string or MP4 seconds), used to detect later changes.
 */
data class UndoEntry(
    val uri: String,
    val name: String,
    val kind: MediaKind,
    val writtenValue: String,
    val previousTags: Map<String, String?> = emptyMap(),
    val previousFields: List<Mp4Metadata.TimeField> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("uri", uri)
        put("name", name)
        put("kind", kind.name)
        put("written", writtenValue)
        put("tags", JSONObject().apply { previousTags.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
        put(
            "fields",
            JSONArray().apply {
                previousFields.forEach { f ->
                    put(JSONObject().put("box", f.box).put("offset", f.offset).put("width", f.width).put("value", f.value))
                }
            },
        )
    }

    companion object {
        fun fromJson(o: JSONObject): UndoEntry {
            val tags = o.getJSONObject("tags")
            val fields = o.getJSONArray("fields")
            return UndoEntry(
                uri = o.getString("uri"),
                name = o.getString("name"),
                kind = MediaKind.valueOf(o.getString("kind")),
                writtenValue = o.getString("written"),
                previousTags = tags.keys().asSequence().associateWith { k -> if (tags.isNull(k)) null else tags.getString(k) },
                previousFields = (0 until fields.length()).map { i ->
                    val f = fields.getJSONObject(i)
                    Mp4Metadata.TimeField(f.getString("box"), f.getLong("offset"), f.getInt("width"), f.getLong("value"))
                },
            )
        }
    }
}

/**
 * Append-only undo log: one JSON-lines file per batch in [dir]. Each entry is written and
 * flushed *before* the file is modified, so a crash mid-batch still leaves an undoable record.
 */
class UndoLog(private val dir: File, private val keep: Int = 5) {

    inner class Batch internal constructor(val file: File) {
        var count = 0
            private set

        fun append(entry: UndoEntry) {
            file.appendText(entry.toJson().toString() + "\n")
            count++
        }

        /** Removes the batch file if nothing was written, then prunes old batches. */
        fun finish() {
            if (count == 0) file.delete()
            prune()
        }
    }

    fun startBatch(now: Long = System.currentTimeMillis()): Batch {
        dir.mkdirs()
        var stamp = now
        while (File(dir, name(stamp)).exists()) stamp++
        return Batch(File(dir, name(stamp)).also { it.createNewFile() })
    }

    fun batches(): List<File> =
        (dir.listFiles { f -> f.name.startsWith(PREFIX) && f.name.endsWith(SUFFIX) } ?: emptyArray())
            .sortedBy { stampOf(it) }

    fun latest(): File? = batches().lastOrNull()

    fun read(batch: File): List<UndoEntry> =
        batch.readLines().filter { it.isNotBlank() }.map { UndoEntry.fromJson(JSONObject(it)) }

    fun discard(batch: File) {
        batch.delete()
    }

    fun prune() {
        val all = batches()
        if (all.size > keep) all.take(all.size - keep).forEach { it.delete() }
    }

    companion object {
        private const val PREFIX = "batch-"
        private const val SUFFIX = ".jsonl"
        private fun name(stamp: Long) = "$PREFIX$stamp$SUFFIX"
        private fun stampOf(f: File) = f.name.removePrefix(PREFIX).removeSuffix(SUFFIX).toLongOrNull() ?: 0L

        /** Only restore when the file still holds exactly what Exifix wrote. */
        fun canRestore(currentValue: String?, entry: UndoEntry): Boolean = currentValue == entry.writtenValue
    }
}
