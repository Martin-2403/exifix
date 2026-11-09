package com.example.exifix

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import com.example.exifix.core.Auditor
import com.example.exifix.core.Decision
import com.example.exifix.core.PatternGroup
import com.example.exifix.core.PatternGrouper
import com.example.exifix.core.Status
import java.time.format.DateTimeFormatter

/** Cards for the "Confirm formats" step: one per filename pattern. */
class GroupAdapter(
    private val inflater: LayoutInflater,
    private val remembered: () -> Set<com.example.exifix.core.DatePattern>,
    private val onDecision: (PatternGroup, Decision) -> Unit,
    private val onSwap: (PatternGroup) -> Unit,
    private val onRemember: (PatternGroup, Boolean) -> Unit,
) : BaseAdapter() {
    var groups: List<PatternGroup> = emptyList()

    /** Groups whose card lists every file (only relevant for groups above [SHOW_ALL_UP_TO]). */
    val expanded = mutableSetOf<com.example.exifix.core.DatePattern>()

    override fun getCount() = groups.size
    override fun getItem(position: Int) = groups[position]
    override fun getItemId(position: Int) = groups[position].pattern.ordinal.toLong()
    override fun isEnabled(position: Int) = false

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = convertView ?: inflater.inflate(R.layout.item_group, parent, false)
        val g = groups[position]
        val decision = Session.decisions[g.pattern] ?: Decision.PENDING
        val swapped = g.pattern in Session.swapped

        v.findViewById<TextView>(R.id.groupTitle).text =
            "${g.pattern.label}  ·  ${g.members.size} file${if (g.members.size == 1) "" else "s"}"

        val state = v.findViewById<TextView>(R.id.groupState)
        state.text = when (decision) {
            Decision.CONFIRMED -> "✓ Confirmed" + if (swapped) " (day/month swapped)" else ""
            Decision.REJECTED -> "✗ Not a date – these files are skipped"
            Decision.PENDING -> if (g.needsExplicitConfirmation) {
                "Please check: this format can be misread" + if (g.canSwap) " (day and month are ambiguous)" else ""
            } else {
                "Please confirm"
            }
        }
        state.setTextColor(
            when (decision) {
                Decision.CONFIRMED -> GREEN
                Decision.REJECTED -> GREY
                Decision.PENDING -> ORANGE
            },
        )

        // small groups: list every file; big groups: 3 samples + "Show all"
        val showAll = g.members.size <= SHOW_ALL_UP_TO || g.pattern in expanded
        val shown = if (showAll) g.members.sortedBy { Session.entries[it].path.lowercase() }.take(MAX_LISTED) else g.samples
        val lines = shown.joinToString(if (showAll) "\n" else "\n\n") { i ->
            val e = Session.entries[i]
            val p = e.parsed ?: return@joinToString e.path
            val main = "${e.path}\n   → ${PatternGrouper.formatLong(p.dateTime, p.hasTime)}"
            val alt = p.alternative?.let { "\n   (other reading: ${PatternGrouper.formatLong(it, p.hasTime)})" } ?: ""
            main + alt
        }
        val more = g.members.size - shown.size
        v.findViewById<TextView>(R.id.groupSamples).text =
            if (showAll && more > 0) "$lines\n\n… and $more more (see Results)" else lines

        v.findViewById<TextView>(R.id.btnExpand).apply {
            visibility = if (g.members.size > SHOW_ALL_UP_TO) View.VISIBLE else View.GONE
            text = if (g.pattern in expanded) "Show fewer ▴" else "Show all ${g.members.size} files ▾"
            setOnClickListener {
                if (!expanded.add(g.pattern)) expanded.remove(g.pattern)
                notifyDataSetChanged()
            }
        }

        v.findViewById<Button>(R.id.btnCorrect).apply {
            isEnabled = decision != Decision.CONFIRMED
            setOnClickListener { onDecision(g, Decision.CONFIRMED) }
        }
        v.findViewById<Button>(R.id.btnSwap).apply {
            visibility = if (g.canSwap) View.VISIBLE else View.GONE
            isEnabled = decision != Decision.REJECTED
            setOnClickListener { onSwap(g) }
        }
        v.findViewById<Button>(R.id.btnReject).apply {
            isEnabled = decision != Decision.REJECTED
            setOnClickListener { onDecision(g, Decision.REJECTED) }
        }
        v.findViewById<CheckBox>(R.id.chkRemember).apply {
            setOnCheckedChangeListener(null)
            visibility = if (g.canRemember) View.VISIBLE else View.GONE
            isChecked = g.pattern in remembered()
            setOnCheckedChangeListener { _, checked -> onRemember(g, checked) }
        }
        return v
    }

    companion object {
        /** Groups up to this size always list all their files. */
        const val SHOW_ALL_UP_TO = 10
        /** Upper bound for an expanded card, so huge groups stay responsive. */
        const val MAX_LISTED = 300

        val GREEN = Color.rgb(46, 125, 50)
        val ORANGE = Color.rgb(230, 81, 0)
        val BLUE = Color.rgb(21, 101, 192)
        val RED = Color.rgb(198, 40, 40)
        val GREY = Color.rgb(117, 117, 117)
    }
}

fun statusColor(s: Status): Int = when (s) {
    Status.MATCH -> GroupAdapter.GREEN
    Status.MISMATCH -> GroupAdapter.ORANGE
    Status.EMBEDDED_MISSING -> GroupAdapter.BLUE
    Status.ERROR -> GroupAdapter.RED
    else -> GroupAdapter.GREY
}

/** Rows of the results list. */
class ResultAdapter(
    private val inflater: LayoutInflater,
    private val onToggle: (FileEntry, Boolean) -> Unit,
) : BaseAdapter() {
    var items: List<FileEntry> = emptyList()
    private val fmt = DateTimeFormatter.ofPattern("EEE d MMM yyyy HH:mm:ss")

    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = convertView ?: inflater.inflate(R.layout.item_result, parent, false)
        val e = items[position]
        val block = Session.blockReason(e)
        val writable = Session.isWritable(e)

        v.findViewById<TextView>(R.id.name).text = e.path

        val type = when (e.kind) {
            com.example.exifix.core.MediaKind.IMAGE -> "JPEG photo"
            com.example.exifix.core.MediaKind.VIDEO -> e.name.substringAfterLast('.', "").uppercase() + " video"
            com.example.exifix.core.MediaKind.OTHER -> e.name.substringAfterLast('.', "").uppercase().ifEmpty { "unknown" } + " file"
        }
        // confirmation state is already in the status line ("confirm format first" / "format rejected")
        val format = e.parsed?.pattern?.label ?: "no date format detected"
        v.findViewById<TextView>(R.id.format).text = "Format: $format  ·  $type"

        val nameDate = when {
            e.manualDate != null -> "Manual: ${fmt.format(e.manualDate)}"
            e.parsed != null -> "Name: ${fmt.format(e.parsed!!.dateTime)}" + if (!e.parsed!!.hasTime) " (no time)" else ""
            else -> "Name: –"
        }
        val embedded = "Embedded: " + (e.embedded?.let(fmt::format) ?: "–")
        v.findViewById<TextView>(R.id.dates).text = "$nameDate\n$embedded"

        val parts = mutableListOf(e.status.label)
        Auditor.describeDelta(e.deltaSeconds).takeIf { it.isNotEmpty() && e.status == Status.MISMATCH }?.let { parts += it }
        e.result?.let { parts += it.label }
        e.resultMessage?.let { parts += it }
        val redundant = e.status == Status.NO_FILENAME_DATE && block == "no date in filename"
        if (block != null && e.result == null && e.status != Status.MATCH && !redundant) parts += block
        val status = v.findViewById<TextView>(R.id.status)
        status.text = parts.joinToString("  ·  ")
        status.setTextColor(
            when {
                e.result == WriteResult.WRITTEN || e.result == WriteResult.RESTORED -> GroupAdapter.GREEN
                e.result != null -> GroupAdapter.RED
                else -> statusColor(e.status)
            },
        )

        val check = v.findViewById<CheckBox>(R.id.check)
        check.setOnCheckedChangeListener(null)
        check.isChecked = e.selected && writable
        check.isEnabled = writable
        check.setOnCheckedChangeListener { _, c -> onToggle(e, c) }
        v.alpha = if (writable || e.result != null || e.status == Status.MATCH) 1f else 0.55f
        return v
    }
}
