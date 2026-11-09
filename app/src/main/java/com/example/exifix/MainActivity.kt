package com.example.exifix

import android.Manifest
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.exifix.core.DateOrder
import com.example.exifix.core.Decision
import com.example.exifix.core.Precision
import com.example.exifix.core.Status
import com.example.exifix.core.UndoLog
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private enum class Mode { CONFIRM, RESULTS }

    private lateinit var prefs: Prefs
    private lateinit var list: ListView
    private lateinit var groupAdapter: GroupAdapter
    private lateinit var resultAdapter: ResultAdapter
    private lateinit var summaryTable: SummaryTable
    private var mode = Mode.RESULTS
    private var filter = 0
    private var sort = 0

    private val filters = listOf(
        "All files", "Mismatch", "Date missing", "Match", "No date in name",
        "Skipped / unsupported / error", "Written / failed", "Selected",
    )
    private val sorts = listOf("Sort: status", "Sort: biggest difference", "Sort: name")

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persist(uri)
            startScan(JobRequest.Scan(uri, emptyList(), Session.options))
        }
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach(::persist)
            startScan(JobRequest.Scan(null, uris, Session.options))
        }
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val saveOriginal = registerForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        // cancelled picker: check again, which brings the dialog back
        startJob(if (uri != null) JobRequest.Recover(saveTo = uri) else JobRequest.Recover())
    }
    private var recoveryDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        if (Session.entries.isEmpty()) Session.options = prefs.loadOptions()
        savedInstanceState?.let {
            mode = Mode.entries[it.getInt("mode", Mode.RESULTS.ordinal)]
            filter = it.getInt("filter", 0)
            sort = it.getInt("sort", 0)
        }

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left + dp(12), bars.top, bars.right + dp(12), bars.bottom)
            insets
        }

        list = findViewById(R.id.list)
        groupAdapter = GroupAdapter(
            layoutInflater,
            remembered = { prefs.rememberedPatterns() },
            onDecision = { g, d -> Session.setDecision(g.pattern, d) },
            onSwap = { g -> Session.swap(g) },
            onRemember = { g, r ->
                prefs.setRemembered(g.pattern, r)
                if (r && Session.decisions[g.pattern] == Decision.PENDING) Session.setDecision(g.pattern, Decision.CONFIRMED)
            },
        )
        resultAdapter = ResultAdapter(layoutInflater) { e, checked ->
            e.selected = checked
            render()
        }
        list.setOnItemClickListener { _, _, position, _ ->
            if (mode == Mode.RESULTS) showRowMenu(resultAdapter.items[position])
        }

        click(R.id.btnFolder) { pickFolder.launch(null) }
        click(R.id.btnFiles) { pickFiles.launch(arrayOf("image/*", "video/*")) }
        click(R.id.btnRescan) { Session.lastSource?.let { startScan(it.copy(options = Session.options)) } }
        click(R.id.btnOptions) { showOptions() }
        click(R.id.btnUndo) { confirmUndo() }
        click(R.id.btnCancel) {
            Session.cancelRequested = true
            Session.progress.value = Session.progress.value.copy(message = "Cancelling after the current file…")
        }
        click(R.id.tabConfirm) { mode = Mode.CONFIRM; render() }
        click(R.id.tabResults) { mode = Mode.RESULTS; render() }
        click(R.id.btnConfirmClear) {
            Session.groups.filter { !it.needsExplicitConfirmation && Session.decisions[it.pattern] == Decision.PENDING }
                .forEach { Session.setDecision(it.pattern, Decision.CONFIRMED) }
        }
        click(R.id.btnSelectMismatches) {
            Session.entries.filter { it.status == Status.MISMATCH && Session.isWritable(it) }.forEach { it.selected = true }
            render()
        }
        click(R.id.btnExport) { exportCsv() }
        click(R.id.btnWrite) { confirmWrite() }

        setupSpinner(R.id.filterSpinner, filters, filter) { filter = it; render() }
        summaryTable = SummaryTable(this, findViewById(R.id.summaryBox)) { f ->
            mode = Mode.RESULTS
            filter = f
            findViewById<Spinner>(R.id.filterSpinner).setSelection(f) // listener re-renders
            render()
        }
        setupSpinner(R.id.sortSpinner, sorts, sort) { sort = it; render() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Session.progress.combine(Session.version) { p, _ -> p }.collect { render() }
            }
        }

        // A photo write interrupted by a crash or power loss is settled before anything else.
        if (!Session.recoveryChecked && !Session.progress.value.running) {
            Session.recoveryChecked = true
            if (SafeWriter(this).hasPending()) startJob(JobRequest.Recover())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("mode", mode.ordinal)
        outState.putInt("filter", filter)
        outState.putInt("sort", sort)
    }

    // ------------------------------------------------------------------ rendering

    private var lastRunning = false

    private fun render() {
        val p = Session.progress.value
        val running = p.running
        val hasEntries = Session.entries.isNotEmpty()
        if (lastRunning && !running && hasEntries && mode == Mode.RESULTS && Session.pendingGroups() > 0 &&
            Session.lastResult?.kind == JobSummary.Kind.SCAN
        ) {
            mode = Mode.CONFIRM
        }
        lastRunning = running
        if (!running && Session.recoveryNeeded != null && recoveryDialog == null) showRecoveryDialog()

        show(R.id.progressBox, running)
        if (running) {
            text(R.id.progressText, listOf(p.title, if (p.total > 0) "${p.done} / ${p.total}" else "", p.message)
                .filter { it.isNotEmpty() }.joinToString("  ·  "))
            findViewById<ProgressBar>(R.id.progressBar).apply {
                isIndeterminate = p.total == 0
                max = maxOf(p.total, 1)
                progress = p.done
            }
        }
        listOf(R.id.btnFolder, R.id.btnFiles, R.id.btnOptions).forEach { enable(it, !running) }
        enable(R.id.btnRescan, !running && Session.lastSource != null)
        enable(R.id.btnUndo, !running && UndoLog(File(filesDir, "undo")).latest() != null)

        summaryTable.render(
            Session.entries,
            Session.lastResult.takeIf { !running },
            activeFilter = if (mode == Mode.RESULTS) filter else -1,
        )

        val pending = Session.pendingGroups()
        show(R.id.tabs, hasEntries)
        findViewById<Button>(R.id.tabConfirm).text =
            getString(R.string.tab_confirm) + if (pending > 0) " ($pending open)" else " ✓"
        findViewById<Button>(R.id.tabConfirm).isSelected = mode == Mode.CONFIRM
        findViewById<Button>(R.id.tabResults).isSelected = mode == Mode.RESULTS
        findViewById<Button>(R.id.tabConfirm).alpha = if (mode == Mode.CONFIRM) 1f else 0.6f
        findViewById<Button>(R.id.tabResults).alpha = if (mode == Mode.RESULTS) 1f else 0.6f

        val confirmMode = hasEntries && mode == Mode.CONFIRM
        show(R.id.confirmBar, confirmMode && Session.groups.isNotEmpty())
        enable(
            R.id.btnConfirmClear,
            !running && Session.groups.any { !it.needsExplicitConfirmation && Session.decisions[it.pattern] == Decision.PENDING },
        )
        show(R.id.resultsBar, hasEntries && mode == Mode.RESULTS)
        show(R.id.bottomBar, hasEntries && mode == Mode.RESULTS)

        if (confirmMode) {
            if (list.adapter !== groupAdapter) list.adapter = groupAdapter
            groupAdapter.groups = Session.groups
            groupAdapter.notifyDataSetChanged()
        } else {
            if (list.adapter !== resultAdapter) list.adapter = resultAdapter
            resultAdapter.items = filtered()
            resultAdapter.notifyDataSetChanged()
        }
        val emptyList = !hasEntries || (confirmMode && Session.groups.isEmpty())
        show(R.id.list, !emptyList)
        show(R.id.emptyText, emptyList)
        text(
            R.id.emptyText,
            if (!hasEntries) getString(R.string.empty_hint) else "No filename contained a date, so there is nothing to confirm.",
        )

        val toWrite = Session.toWrite().size
        findViewById<Button>(R.id.btnWrite).text = "${getString(R.string.write)} ($toWrite)"
        enable(R.id.btnWrite, !running && toWrite > 0)
        enable(R.id.btnExport, !running && hasEntries)
        enable(R.id.btnSelectMismatches, !running)
    }

    private fun filtered(): List<FileEntry> {
        val items = Session.entries.filter { e ->
            when (filter) {
                1 -> e.status == Status.MISMATCH
                2 -> e.status == Status.EMBEDDED_MISSING
                3 -> e.status == Status.MATCH
                4 -> e.status == Status.NO_FILENAME_DATE
                5 -> e.status in setOf(Status.MOTION_PHOTO, Status.UNSUPPORTED, Status.ERROR)
                6 -> e.result != null
                7 -> e.selected && Session.isWritable(e)
                else -> true
            }
        }
        return when (sort) {
            1 -> items.sortedByDescending { abs(it.deltaSeconds ?: -1) }
            2 -> items.sortedBy { it.path.lowercase() }
            else -> items.sortedWith(compareBy({ statusOrder(it.status) }, { it.path.lowercase() }))
        }
    }

    private fun statusOrder(s: Status) = when (s) {
        Status.MISMATCH -> 0
        Status.EMBEDDED_MISSING -> 1
        Status.ERROR -> 2
        Status.MATCH -> 3
        else -> 4 + s.ordinal
    }

    // ------------------------------------------------------------------ actions

    private fun startScan(req: JobRequest.Scan) {
        Session.lastSource = req
        Session.lastResult = null
        mode = Mode.RESULTS
        startJob(req)
    }

    private fun startJob(req: JobRequest) {
        if (Session.progress.value.running) return
        askNotificationPermissionOnce()
        JobService.start(this, req)
    }

    private fun askNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33 || prefs.notificationPermissionAsked) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        prefs.notificationPermissionAsked = true
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun persist(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: SecurityException) {
            // not persistable (or limit reached): works for this session, undo after restart may not
        }
    }

    private fun confirmWrite() {
        val items = Session.toWrite()
        if (items.isEmpty()) return
        val overwrite = items.count { it.embedded != null }
        val videos = items.count { it.kind == com.example.exifix.core.MediaKind.VIDEO }
        val msg = buildString {
            append("Write the filename date into ${items.size} file(s).")
            if (overwrite > 0) append("\n\n$overwrite of them already have a different date, which will be replaced.")
            if (videos > 0) append("\n\nVideos store the time in UTC; your phone's time zone is used to convert it.")
            if (Session.options.writeOffset && videos < items.size) {
                append("\n\nPhotos also get your phone's time-zone offset, so Android's gallery picks up the date.")
            }
            append("\n\nEvery photo is backed up inside Exifix until the rewritten file has been read back and verified. An undo record is kept.")
        }
        AlertDialog.Builder(this)
            .setTitle("Write dates?")
            .setMessage(msg)
            .setPositiveButton("Write") { _, _ ->
                startJob(JobRequest.Apply(items.map { it to Session.target(it)!! }, Session.options))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRecoveryDialog() {
        val r = Session.recoveryNeeded ?: return
        recoveryDialog = AlertDialog.Builder(this)
            .setTitle("Interrupted write")
            .setMessage(
                "Exifix was interrupted while writing ${r.name}. It did not restore the file automatically because " +
                    "${r.detail}.\n\nA full copy of the original is kept safe inside Exifix. No other photo is " +
                    "written until this is settled.",
            )
            .setPositiveButton("Save original as…") { _, _ ->
                Session.recoveryNeeded = null
                saveOriginal.launch(r.name)
            }
            .setNeutralButton("Restore original") { _, _ ->
                Session.recoveryNeeded = null
                startJob(JobRequest.Recover(force = true))
            }
            .setNegativeButton("Later") { _, _ -> Session.recoveryNeeded = null }
            .setCancelable(false)
            .setOnDismissListener { recoveryDialog = null }
            .show()
    }

    private fun confirmUndo() {
        val log = UndoLog(File(filesDir, "undo"))
        val batch = log.latest() ?: return
        val n = runCatching { log.read(batch).size }.getOrDefault(0)
        AlertDialog.Builder(this)
            .setTitle("Undo last batch?")
            .setMessage("Restore the previous dates of $n file(s) from the last write. Files changed by something else since then are left as they are.")
            .setPositiveButton("Undo") { _, _ -> startJob(JobRequest.Undo(Session.options)) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRowMenu(e: FileEntry) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        val canWriteKind = e.unsupported == null && e.error == null
        if (canWriteKind) actions += "Edit date…" to { editDate(e) }
        if (e.manualDate != null) actions += "Remove manual date" to {
            e.manualDate = null
            Session.recompute(e)
            Session.changed()
        }
        actions += (if (e.excluded) "Include again" else "Exclude") to {
            e.excluded = !e.excluded
            if (e.excluded) e.selected = false
            Session.changed()
        }
        AlertDialog.Builder(this)
            .setTitle(e.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun editDate(e: FileEntry) {
        val start = Session.target(e) ?: e.embedded ?: LocalDateTime.now().withSecond(0).withNano(0)
        DatePickerDialog(this, { _, y, m, d ->
            TimePickerDialog(this, { _, h, min ->
                e.manualDate = LocalDateTime.of(y, m + 1, d, h, min)
                e.excluded = false
                e.selected = true
                Session.recompute(e)
                Session.changed()
            }, start.hour, start.minute, true).show()
        }, start.year, start.monthValue - 1, start.dayOfMonth).show()
    }

    private fun exportCsv() {
        val file = CsvExporter.write(this, Session.entries)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/csv")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share report"))
    }

    private fun showOptions() {
        val o = Session.options
        var time = o.defaultTime
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        fun label(t: String) = TextView(this).apply {
            text = t
            setPadding(0, dp(12), 0, 0)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        fun radios(vararg labels: String, checked: Int): RadioGroup = RadioGroup(this).apply {
            labels.forEachIndexed { i, l -> addView(RadioButton(context).apply { text = l; id = 1000 + i }) }
            check(1000 + checked)
        }

        box.addView(label("Compare filename and embedded date"))
        val precision = radios("Same day (recommended)", "Same time (±1 min)", checked = o.precision.ordinal)
        box.addView(precision)
        box.addView(label("Ambiguous dates like 03-04-2023"))
        val order = radios("Day first (3 April)", "Month first (4 March)", checked = o.ambiguousOrder.ordinal)
        box.addView(order)
        box.addView(label("Time for names that only contain a date"))
        val timeBtn = Button(this).apply { text = time.format(DateTimeFormatter.ofPattern("HH:mm")) }
        timeBtn.setOnClickListener {
            TimePickerDialog(this, { _, h, m ->
                time = LocalTime.of(h, m)
                timeBtn.text = time.format(DateTimeFormatter.ofPattern("HH:mm"))
            }, time.hour, time.minute, true).show()
        }
        box.addView(timeBtn)
        val subfolders = CheckBox(this).apply { text = "Include subfolders"; isChecked = o.includeSubfolders }
        val motion = CheckBox(this).apply {
            text = "Include Motion Photos (risky: JPEG with embedded video)"
            isChecked = o.includeMotionPhotos
        }
        val offset = CheckBox(this).apply {
            text = "Write time-zone offset for photos (Android's gallery index ignores EXIF dates without it)"
            isChecked = o.writeOffset
        }
        box.addView(subfolders)
        box.addView(offset)
        box.addView(motion)

        AlertDialog.Builder(this)
            .setTitle("Options")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val new = Options(
                    precision = Precision.entries[precision.checkedRadioButtonId - 1000],
                    defaultTime = time,
                    ambiguousOrder = DateOrder.entries[order.checkedRadioButtonId - 1000],
                    includeSubfolders = subfolders.isChecked,
                    includeMotionPhotos = motion.isChecked,
                    writeOffset = offset.isChecked,
                )
                prefs.saveOptions(new)
                val reparse = new.parserOptions != o.parserOptions
                Session.options = new
                if (reparse) {
                    Session.reparse()
                } else {
                    Session.recomputeAll()
                    Session.changed()
                }
                if (new.includeSubfolders != o.includeSubfolders && Session.lastSource?.treeUri != null) {
                    Toast.makeText(this, "Tap Rescan to apply the subfolder setting", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ helpers

    private fun setupSpinner(id: Int, items: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        val s = findViewById<Spinner>(id)
        s.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        s.setSelection(selected)
        s.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onSelect(position)
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun click(id: Int, action: () -> Unit) = findViewById<View>(id).setOnClickListener { action() }
    private fun show(id: Int, visible: Boolean) {
        findViewById<View>(id).visibility = if (visible) View.VISIBLE else View.GONE
    }
    private fun enable(id: Int, enabled: Boolean) {
        findViewById<View>(id).isEnabled = enabled
    }
    private fun text(id: Int, value: String) {
        findViewById<TextView>(id).text = value
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
