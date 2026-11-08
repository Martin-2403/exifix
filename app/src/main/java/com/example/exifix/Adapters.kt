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

        val samples = g.samples.joinToString("\n\n") { i ->
            val e = Session.entries[i]
            val p = e.parsed ?: return@joinToString e.name
            val main = "${e.name}\n   → ${PatternGrouper.formatLong(p.dateTime, p.hasTime)}"
            val alt = p.alternative?.let { "\n   (other reading: ${PatternGrouper.formatLong(it, p.hasTime)})" } ?: ""
            main + alt
        }
        v.findViewById<TextView>(R.id.groupSamples).text = samples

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
        val GREEN = Color.rgb(46, 125, 50)
        val ORANGE = Color.rgb(230, 81, 0)
        val BLUE = Color.rgb(21, 101, 192)
        val RED = Color.rgb(198, 40, 40)
        val GREY = Color.rgb(117, 117, 117)
    }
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
                e.status == Status.MATCH -> GroupAdapter.GREEN
                e.status == Status.MISMATCH -> GroupAdapter.ORANGE
                e.status == Status.EMBEDDED_MISSING -> GroupAdapter.BLUE
                e.status == Status.ERROR -> GroupAdapter.RED
                else -> GroupAdapter.GREY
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
