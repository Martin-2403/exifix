package com.example.exifix.core

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** What Exifix is about to overwrite: the document and the hashes of its old and new content. */
data class JournalRecord(
    val uri: String,
    val name: String,
    val originalSize: Long,
    val originalSha256: String,
    val editedSize: Long,
    val editedSha256: String,
    val startedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("uri", uri).put("name", name)
        .put("originalSize", originalSize).put("originalSha256", originalSha256)
        .put("editedSize", editedSize).put("editedSha256", editedSha256)
        .put("startedAt", startedAt)

    companion object {
        fun fromJson(o: JSONObject) = JournalRecord(
            o.getString("uri"), o.getString("name"),
            o.getLong("originalSize"), o.getString("originalSha256"),
            o.getLong("editedSize"), o.getString("editedSha256"),
            o.getLong("startedAt"),
        )
    }
}

/**
 * Write-ahead journal for in-place photo rewrites. Before a document is overwritten, a full copy
 * of the original ([backup]) and the new content ([edited]) are stored durably in [dir], followed
 * by the journal record. The record is removed only after the document was verified to hold
 * either the new content or, after a failure, the original again. If the app dies in between,
 * the record is still there on the next start and the original can be put back.
 *
 * [syncDir] makes directory entries durable (fsync on the directory); a no-op in unit tests.
 */
class WriteJournal(val dir: File, private val syncDir: (File) -> Unit = {}) {
    val backup = File(dir, "original.bin")
    val edited = File(dir, "edited.bin")
    private val record = File(dir, "journal.json")
    private val tmp = File(dir, "journal.tmp")

    enum class Action { COMPLETED, UNTOUCHED, RESTORE, ASK_USER }

    fun current(): JournalRecord? =
        if (!record.exists()) null else JournalRecord.fromJson(JSONObject(record.readText()))

    /** Removes leftovers of a finished write. Must not be called while a record exists. */
    fun reset() {
        check(!record.exists()) { "an interrupted write is pending" }
        dir.mkdirs()
        backup.delete()
        edited.delete()
        tmp.delete()
    }

    /** Durably stores [rec]. [backup] and [edited] must already be complete and synced. */
    fun begin(rec: JournalRecord) {
        FileOutputStream(tmp).use { out ->
            out.write(rec.toJson().toString().toByteArray())
            out.fd.sync()
        }
        if (!tmp.renameTo(record)) throw java.io.IOException("cannot create write journal")
        syncDir(dir)
    }

    /** The write is settled (verified written, or verified restored): drop the record, then the copies. */
    fun clear() {
        record.delete()
        syncDir(dir)
        backup.delete()
        edited.delete()
    }

    companion object {
        /**
         * What to do with a document after an interrupted write. [currentSha] is the hash of the
         * document now (null if it can't be read); [interrupted] tells whether its content is a mix
         * of the original and the new bytes, i.e. nobody else changed it since.
         */
        fun decide(rec: JournalRecord, currentSha: String?, interrupted: Boolean): Action = when {
            currentSha == null -> Action.ASK_USER
            currentSha == rec.editedSha256 -> Action.COMPLETED
            currentSha == rec.originalSha256 -> Action.UNTOUCHED
            interrupted -> Action.RESTORE
            else -> Action.ASK_USER
        }
    }
}
