package com.example.exifix

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import com.example.exifix.core.Status

/**
 * The summary at the top of the screen as two small tables:
 * - "Scan result": one cell per status with its count (tap = filter the list)
 * - "Last write" / "Last undo": the outcome of the last job (tap = show written/failed rows)
 */
class SummaryTable(
    private val context: Context,
    private val container: LinearLayout,
    private val onFilter: (Int) -> Unit,
) {
    private data class Cell(val label: String, val count: Int, val color: Int, val filter: Int)

    private var lastKey: String? = null

    /** @param activeFilter the list filter currently shown, or -1 to highlight nothing */
    fun render(entries: List<FileEntry>, result: JobSummary?, activeFilter: Int) {
        val counts = entries.groupingBy { it.status }.eachCount()
        val key = "${entries.size}|$counts|$result|$activeFilter"
        if (key == lastKey) return // render() runs on every progress tick
        lastKey = key
        container.removeAllViews()

        if (entries.isNotEmpty()) {
            container.addView(header("Scan result", ""))
            val cells = mutableListOf(Cell("All files", entries.size, GroupAdapter.GREY, FILTER_ALL))
            for (s in STATUS_ORDER) counts[s]?.let { cells += Cell(s.label, it, statusColor(s), filterFor(s)) }
            container.addView(table(cells, activeFilter))
        }

        if (result == null) return
        when (result.kind) {
            JobSummary.Kind.SCAN -> {
                // counts are already in the table; only mention an interrupted scan
                if (result.title.contains("cancelled") || entries.isEmpty()) container.addView(header(result.title, result.note))
            }
            JobSummary.Kind.FAILED -> container.addView(header(result.title, result.note, GroupAdapter.RED))
            JobSummary.Kind.RECOVER -> container.addView(header(result.title, result.note, GroupAdapter.GREEN))
            JobSummary.Kind.WRITE, JobSummary.Kind.UNDO -> {
                container.addView(header(result.title, result.note))
                // always show the main outcome and failures; other rows only when they happened
                val shown = result.items.filterIndexed { i, item -> i == 0 || item.label == "Failed" || item.count > 0 }
                val cells = shown.map { item ->
                    val color = when {
                        item.tone == JobSummary.Tone.GOOD && item.count > 0 -> GroupAdapter.GREEN
                        item.tone == JobSummary.Tone.BAD && item.count > 0 -> GroupAdapter.RED
                        else -> GroupAdapter.GREY
                    }
                    Cell(item.label, item.count, color, FILTER_RESULTS)
                }
                container.addView(table(cells, activeFilter))
            }
        }
        if (result.recoveryNote.isNotEmpty()) container.addView(header(result.recoveryNote, "", if (result.recoveryOk) GroupAdapter.GREEN else GroupAdapter.RED))
    }

    private fun header(title: String, note: String, color: Int? = null): TextView = TextView(context).apply {
        val text = SpannableStringBuilder(title)
        text.setSpan(StyleSpan(Typeface.BOLD), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (note.isNotEmpty()) text.append("  ·  ").append(note)
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        color?.let(::setTextColor) ?: run { alpha = 0.8f }
        setPadding(0, dp(6), 0, dp(2))
    }

    private fun table(cells: List<Cell>, activeFilter: Int): TableLayout = TableLayout(context).apply {
        isStretchAllColumns = true
        cells.chunked(COLUMNS).forEach { rowCells ->
            val row = TableRow(context)
            rowCells.forEach { row.addView(cell(it, it.filter == activeFilter)) }
            // keep columns aligned; Space measures to 0 height (a plain View would take all available height)
            repeat(COLUMNS - rowCells.size) { row.addView(Space(context), cellParams()) }
            addView(row)
        }
    }

    private fun cell(c: Cell, active: Boolean): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(5), dp(8), dp(5))
        background = GradientDrawable().apply {
            setStroke(dp(1).coerceAtLeast(1), Color.argb(60, 128, 128, 128))
            setColor(if (active) Color.argb(40, 21, 101, 192) else Color.TRANSPARENT)
        }
        isClickable = true
        isFocusable = true
        contentDescription = "${c.label}: ${c.count}. Tap to show these files."
        setOnClickListener { onFilter(c.filter) }

        addView(
            TextView(context).apply {
                val t = SpannableStringBuilder("● ").append(c.label)
                t.setSpan(ForegroundColorSpan(c.color), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text = t
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 2
                if (active) setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
            TextView(context).apply {
                text = c.count.toString()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(6), 0, 0, 0)
                if (c.count > 0 && c.color != GroupAdapter.GREY) setTextColor(c.color)
            },
        )
        layoutParams = cellParams()
    }

    private fun cellParams() = TableRow.LayoutParams(0, TableRow.LayoutParams.MATCH_PARENT, 1f)

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val COLUMNS = 2

        // must match the order of MainActivity.filters
        const val FILTER_ALL = 0
        const val FILTER_RESULTS = 6

        private val STATUS_ORDER = listOf(
            Status.MISMATCH, Status.EMBEDDED_MISSING, Status.MATCH, Status.NO_FILENAME_DATE,
            Status.MOTION_PHOTO, Status.UNSUPPORTED, Status.ERROR,
        )

        fun filterFor(s: Status) = when (s) {
            Status.MISMATCH -> 1
            Status.EMBEDDED_MISSING -> 2
            Status.MATCH -> 3
            Status.NO_FILENAME_DATE -> 4
            Status.MOTION_PHOTO, Status.UNSUPPORTED, Status.ERROR -> 5
        }
    }
}
