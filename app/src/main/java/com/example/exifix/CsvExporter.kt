package com.example.exifix

import android.content.Context
import com.example.exifix.core.Auditor
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object CsvExporter {
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    fun write(context: Context, entries: List<FileEntry>): File {
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // keep only the newest report
        val file = File(dir, "exifix-report-${stamp.format(LocalDateTime.now())}.csv")
        file.bufferedWriter().use { w ->
            w.write(
                listOf(
                    "path", "type", "filename_date", "pattern", "embedded_date", "status", "delta_seconds",
                    "delta", "manual_date", "excluded", "result", "note",
                ).joinToString(",") + "\n",
            )
            for (e in entries) {
                val row = listOf(
                    e.path,
                    e.kind.name.lowercase(),
                    e.parsed?.dateTime?.let(fmt::format) ?: "",
                    e.parsed?.pattern?.label ?: "",
                    e.embedded?.let(fmt::format) ?: "",
                    e.status.label,
                    e.deltaSeconds?.toString() ?: "",
                    Auditor.describeDelta(e.deltaSeconds),
                    e.manualDate?.let(fmt::format) ?: "",
                    if (e.excluded) "yes" else "",
                    e.result?.label ?: "",
                    listOfNotNull(e.unsupported, e.error, e.resultMessage).joinToString("; "),
                )
                w.write(row.joinToString(",") { escape(it) } + "\n")
            }
        }
        return file
    }

    fun escape(v: String): String =
        if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
}
