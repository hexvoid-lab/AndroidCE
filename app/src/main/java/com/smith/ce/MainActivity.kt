package com.smith.ce

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.smith.ce.databinding.ActivityMainBinding
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private val worker = Executors.newSingleThreadExecutor()          // последовательные команды root-демону
    private val ui = Handler(Looper.getMainLooper())
    private val tickThread = HandlerThread("ce-tick").apply { start() } // обновление значений / прогресса
    private val tick by lazy { Handler(tickThread.looper) }

    private val entries = mutableListOf<Entry>()
    private lateinit var foundAdapter: FoundAdapter
    private lateinit var tableAdapter: TableAdapter

    private var pid = 0
    private var scanning = false
    private var hasScan = false
    private var foundTotal = 0
    private var loadingMore = false
    private var scanVt = 2
    private var tickN = 0
    private var tableUri: Uri? = null

    private var modes: List<Pair<String, Int>> = FIRST_MODES

    companion object {
        private val FIRST_MODES = listOf(
            "Exact Value" to 0, "Bigger than..." to 1, "Smaller than..." to 2,
            "Value between..." to 3, "Unknown initial value" to 4
        )
        private val NEXT_MODES = listOf(
            "Exact Value" to 0, "Bigger than..." to 1, "Smaller than..." to 2, "Value between..." to 3,
            "Increased value" to 5, "Increased value by..." to 9,
            "Decreased value" to 6, "Decreased value by..." to 10,
            "Changed value" to 7, "Unchanged value" to 8
        )
        private val NEEDS_VALUE = setOf(0, 1, 2, 3, 9, 10)
        private const val PAGE = 1000
    }

    // ---------- Activity results ----------

    private val pickProcess = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = r.data
        if (r.resultCode == RESULT_OK && d != null) {
            val p = d.getIntExtra("pid", 0)
            if (p > 0) attach(p, d.getStringExtra("name") ?: "")
        }
    }
    private val pickPointer = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = r.data
        val spec = d?.getStringExtra("ptr")
        if (r.resultCode == RESULT_OK && d != null && spec != null) {
            addEntry(Entry("Pointer", d.getLongExtra("addr", 0L), d.getIntExtra("type", 2), ptr = spec))
        }
    }
    private val openTable = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadTable(uri)
    }
    private val saveTableAs = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) { tableUri = uri; saveTable(uri) }
    }

    // ---------- Lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        foundAdapter = FoundAdapter(
            onClick = { row -> addToTable(row) },
            onLong = { row -> foundMenu(row) }
        )
        b.foundList.layoutManager = LinearLayoutManager(this)
        b.foundList.adapter = foundAdapter
        b.foundList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as LinearLayoutManager
                if (!loadingMore && foundAdapter.itemCount < foundTotal &&
                    lm.findLastVisibleItemPosition() >= foundAdapter.itemCount - 15
                ) loadFound(foundAdapter.itemCount, PAGE, replace = false)
            }
        })

        tableAdapter = TableAdapter(entries, onToggle = { e, on -> setFrozen(e, on) }, onClick = { e -> entryMenu(e) })
        b.tableList.layoutManager = LinearLayoutManager(this)
        b.tableList.adapter = tableAdapter

        setupSpinners()
        setupMenus()

        b.btnOpenProcess.setOnClickListener { openProcessList() }
        b.btnOpenTable.setOnClickListener { openTable.launch(arrayOf("*/*")) }
        b.btnSaveTable.setOnClickListener { saveTable() }
        b.btnFirst.setOnClickListener { if (!scanning) { if (hasScan) newScan() else firstScan() } }
        b.btnNext.setOnClickListener { if (!scanning) nextScan() }
        b.btnUndo.setOnClickListener { if (!scanning) undoScan() }
        b.btnStop.setOnClickListener { Thread { RootShell.call("CANCEL") }.start() }
        b.btnMemView.setOnClickListener { openMemoryView(0L) }
        b.btnAddAddr.setOnClickListener { addAddressDialog { d, a, t -> addEntry(Entry(d, a, t)) } }
        b.footer.setOnClickListener { openChannel() }
        b.cbFast.setOnCheckedChangeListener { _, on -> b.etAlign.isEnabled = on }
        b.optToggle.setOnClickListener {
            val show = b.optPanel.visibility != View.VISIBLE
            b.optPanel.visibility = if (show) View.VISIBLE else View.GONE
            b.optToggle.text = if (show) "▾ Memory Scan Options" else "▸ Memory Scan Options"
        }

        resetScanUi()
        startRoot()
    }

    override fun onDestroy() {
        super.onDestroy()
        tickThread.quitSafely()
        if (isFinishing) Thread { RootShell.shutdown() }.start()
    }

    // ---------- Root ----------

    private fun startRoot() {
        b.processLabel.text = "Requesting root…"
        worker.execute {
            val err = RootShell.start(applicationContext)
            ui.post {
                if (err != null) {
                    b.processLabel.text = "ROOT NOT AVAILABLE"
                    showMessage("Root", err)
                } else {
                    b.processLabel.text = "No Process Selected"
                    startTicks()
                }
            }
        }
    }

    private fun needRoot(): Boolean {
        if (RootShell.alive) return false
        Toast.makeText(this, "Нет root-демона. Перезапустите приложение и выдайте root.", Toast.LENGTH_LONG).show()
        return true
    }

    // ---------- Menus ----------

    private fun setupMenus() {
        b.menuFile.setOnClickListener {
            popup(it, listOf("Open Process…", "Load Table…", "Save Table", "Save Table As…", "Exit")) { i ->
                when (i) {
                    0 -> openProcessList()
                    1 -> openTable.launch(arrayOf("*/*"))
                    2 -> saveTable()
                    3 -> saveTableAs.launch("table.CT")
                    4 -> finish()
                }
            }
        }
        b.menuEdit.setOnClickListener {
            popup(it, listOf("New Scan", "Undo Scan", "Add Address Manually…")) { i ->
                when (i) {
                    0 -> if (!scanning) newScan()
                    1 -> if (!scanning) undoScan()
                    2 -> addAddressDialog { d, a, t -> addEntry(Entry(d, a, t)) }
                }
            }
        }
        b.menuTable.setOnClickListener {
            popup(it, listOf("Unfreeze all", "Clear address list")) { i ->
                when (i) {
                    0 -> { entries.forEach { e -> e.frozen = false }; tableAdapter.notifyDataSetChanged(); worker.execute { RootShell.call("UNFREEZEALL") } }
                    1 -> AlertDialog.Builder(this).setMessage("Очистить адресный список?")
                        .setPositiveButton("Да") { _, _ ->
                            entries.clear(); tableAdapter.notifyDataSetChanged()
                            worker.execute { RootShell.call("UNFREEZEALL") }
                        }.setNegativeButton("Нет", null).show()
                }
            }
        }
        b.menuHelp.setOnClickListener {
            popup(it, listOf("About", "Telegram channel")) { i ->
                when (i) {
                    0 -> AlertDialog.Builder(this)
                        .setTitle("AndroidCE 1.3")
                        .setMessage("Cheat Engine core for Android (root).\n\nMR.BARIN  •  сделано на заказ для канала\nt.me/skull21x03x32")
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Открыть канал") { _, _ -> openChannel() }
                        .show()
                    1 -> openChannel()
                }
            }
        }
    }

    private fun popup(anchor: View, items: List<String>, onPick: (Int) -> Unit) {
        val pm = PopupMenu(this, anchor)
        items.forEachIndexed { i, s -> pm.menu.add(0, i, i, s) }
        pm.setOnMenuItemClickListener { onPick(it.itemId); true }
        pm.show()
    }

    private fun openChannel() {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.channel_url)))) }
        catch (e: Exception) { Toast.makeText(this, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show() }
    }

    // ---------- Process ----------

    private fun openProcessList() {
        if (needRoot()) return
        pickProcess.launch(Intent(this, ProcessListActivity::class.java))
    }

    private fun attach(p: Int, name: String) {
        worker.execute {
            val r = RootShell.call("ATTACH $p")
            ui.post {
                if (r.isOk()) {
                    pid = p
                    b.processLabel.text = String.format("%08X-%s", p, name)
                    entries.forEach { e -> e.frozen = false; e.value = "??" }
                    tableAdapter.notifyDataSetChanged()
                    hasScan = false
                    resetScanUi()
                } else showMessage("Attach", r)
            }
        }
    }

    // ---------- Spinners / inputs ----------

    private fun setupSpinners() {
        b.spValueType.adapter = spinnerAdapter(VT.scanTypes)
        b.spValueType.setSelection(2)
        b.spValueType.onItemSelectedListener = listener { rebuildScanTypes(); updateInputs() }
        b.spScanType.onItemSelectedListener = listener { updateInputs() }
        rebuildScanTypes()
    }

    private fun spinnerAdapter(items: List<String>) =
        ArrayAdapter(this, R.layout.item_spinner, items).also { it.setDropDownViewResource(R.layout.item_spinner_dropdown) }

    private fun listener(f: () -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = f()
        override fun onNothingSelected(p: AdapterView<*>?) {}
    }

    private fun valueTypePos() = b.spValueType.selectedItemPosition.coerceAtLeast(0)

    private fun rebuildScanTypes() {
        val pattern = valueTypePos() >= 6
        modes = when {
            pattern -> listOf("Exact Value" to 0)
            !hasScan -> FIRST_MODES
            else -> NEXT_MODES
        }
        val sel = b.spScanType.selectedItemPosition.coerceIn(0, modes.size - 1)
        b.spScanType.adapter = spinnerAdapter(modes.map { it.first })
        b.spScanType.setSelection(sel)
    }

    private fun currentMode(): Int = modes[b.spScanType.selectedItemPosition.coerceIn(0, modes.size - 1)].second

    private fun updateInputs() {
        val mode = currentMode()
        val vt = valueTypePos()
        b.etValue.visibility = if (mode in NEEDS_VALUE) View.VISIBLE else View.INVISIBLE
        b.etValue2.visibility = if (mode == 3 && vt < 6) View.VISIBLE else View.GONE
        b.cbHex.isEnabled = vt <= 3
        if (vt > 3) b.cbHex.isChecked = false
        b.etValue.hint = when (vt) {
            VT.TEXT, VT.UNICODE -> "text"
            VT.AOB -> "AA BB ?? CC"
            else -> ""
        }
    }

    private fun scanFlags(): Int {
        var f = 0
        if (b.cbWritable.isChecked) f = f or 1
        if (b.cbExec.isChecked) f = f or 2
        if (b.cbCow.isChecked) f = f or 4
        if (b.cbPause.isChecked) f = f or 8
        return f
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** (v1, v2) для протокола или null при ошибке ввода. */
    private fun encodeInputs(vt: Int, mode: Int): Pair<String, String>? {
        if (vt >= 6) {
            val p = Values.encodePattern(b.etValue.text.toString(), vt)
            if (p == null) { toast("Неверный шаблон"); return null }
            return p to "-"
        }
        var v1 = "-"
        var v2 = "-"
        if (mode in NEEDS_VALUE) {
            v1 = Values.encodeNumber(b.etValue.text.toString(), vt, b.cbHex.isChecked) ?: run { toast("Неверное значение"); return null }
        }
        if (mode == 3) {
            v2 = Values.encodeNumber(b.etValue2.text.toString(), vt, b.cbHex.isChecked) ?: run { toast("Неверное второе значение"); return null }
        }
        return v1 to v2
    }

    // ---------- Scanning ----------

    private fun firstScan() {
        if (needRoot()) return
        if (pid == 0) { toast("Сначала выберите процесс (File → Open Process)"); return }
        val vt = valueTypePos()
        val mode = currentMode()
        val enc = encodeInputs(vt, mode) ?: return
        val start = b.etStart.text.toString().trim().ifEmpty { "0" }
        val stop = b.etStop.text.toString().trim().ifEmpty { "7fffffffffff" }
        if (start.toULongOrNull(16) == null || stop.toULongOrNull(16) == null) { toast("Start/Stop: нужен hex"); return }
        val align = if (b.cbFast.isChecked) (b.etAlign.text.toString().toIntOrNull() ?: 0) else 1
        scanVt = vt
        val nativeVt = if (vt >= 6) 6 else vt
        runScan("FIRST $nativeVt $mode ${enc.first} ${enc.second} ${scanFlags()} $start $stop $align")
    }

    private fun nextScan() {
        if (needRoot()) return
        val mode = currentMode()
        val enc = encodeInputs(scanVt, mode) ?: return
        runScan("NEXT $mode ${enc.first} ${enc.second} ${scanFlags()}")
    }

    private fun undoScan() {
        worker.execute {
            val r = RootShell.call("UNDO")
            ui.post {
                if (!r.isOk()) { toast("Нечего отменять"); return@post }
                foundTotal = r.removePrefix("OK").trim().toIntOrNull() ?: 0
                loadFound(0, PAGE, replace = true)
            }
        }
    }

    private fun newScan() {
        worker.execute { RootShell.call("RESET") }
        hasScan = false
        resetScanUi()
    }

    private fun runScan(cmd: String) {
        scanning = true
        setBusy(true)
        worker.execute {
            val r = RootShell.call(cmd)
            ui.post {
                scanning = false
                setBusy(false)
                if (!r.isOk()) { showMessage("Scan", r); return@post }
                val parts = r.trim().split(' ')
                foundTotal = parts.getOrNull(1)?.toIntOrNull() ?: 0
                hasScan = true
                onScanDone()
                if (parts.contains("TRUNC"))
                    showMessage("Scan", "Слишком много совпадений - сохранены первые ${foundTotal}. Сузьте диапазон или тип значения.")
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        b.progress.progress = 0
        b.btnStop.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnFirst.isEnabled = !busy
        b.btnNext.isEnabled = !busy && hasScan
        b.btnUndo.isEnabled = !busy && hasScan
        if (busy) b.foundCount.text = "Scanning…"
    }

    private fun resetScanUi() {
        foundTotal = 0
        foundAdapter.clear()
        updateFoundHeader()
        b.btnFirst.text = "First Scan"
        b.btnFirst.isEnabled = true
        b.btnNext.isEnabled = false
        b.btnUndo.isEnabled = false
        b.spValueType.isEnabled = true
        b.progress.progress = 0
        rebuildScanTypes()
        updateInputs()
    }

    private fun onScanDone() {
        b.btnFirst.text = "New Scan"
        b.btnNext.isEnabled = true
        b.btnUndo.isEnabled = true
        b.spValueType.isEnabled = false      // как в CE: тип значения фиксируется после первого скана
        b.progress.progress = 100
        rebuildScanTypes()
        updateInputs()
        loadFound(0, PAGE, replace = true)
    }

    private fun updateFoundHeader() {
        b.foundCount.text = "Found: %,d".format(foundTotal)
    }

    private fun loadFound(offset: Int, count: Int, replace: Boolean) {
        loadingMore = true
        worker.execute {
            val r = RootShell.call("RES $offset $count")
            val rows = if (r.isOk()) r.payloadLines().mapNotNull { line ->
                val p = line.split('|')
                if (p.size < 3) null else p[0].toLongOrNull(16)?.let { FoundRow(it, p[1], p[2]) }
            } else emptyList()
            ui.post {
                if (replace) foundAdapter.set(rows) else foundAdapter.append(rows)
                updateFoundHeader()
                loadingMore = false
            }
        }
    }

    // ---------- Found list actions ----------

    private fun addToTable(row: FoundRow) {
        addEntry(Entry("No description", row.addr, if (scanVt <= 5) scanVt else 0, value = row.cur))
        toast("Добавлено: ${row.addr.hex()}")
    }

    private fun foundMenu(row: FoundRow) {
        AlertDialog.Builder(this)
            .setTitle(row.addr.hex())
            .setItems(arrayOf("Add to address list", "Pointer scan for this address", "Browse this memory region", "Disassemble this address", "Copy address")) { _, i ->
                when (i) {
                    0 -> addToTable(row)
                    1 -> startPointerScan(row.addr, if (scanVt <= 5) scanVt else 0)
                    2 -> openMemoryView(row.addr)
                    3 -> openMemoryView(row.addr, true)
                    4 -> copy(row.addr.hex())
                }
            }.show()
    }

    private fun copy(s: String) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("addr", s))
        toast("Скопировано")
    }

    private fun startPointerScan(addr: Long, type: Int) {
        if (needRoot()) return
        if (pid == 0 || addr == 0L) { toast("Нужны процесс и адрес"); return }
        pickPointer.launch(
            Intent(this, PointerScanActivity::class.java)
                .putExtra("addr", addr).putExtra("type", type).putExtra("title", b.processLabel.text.toString())
        )
    }

    private fun openMemoryView(addr: Long, dis: Boolean = false) {
        if (needRoot()) return
        if (pid == 0) { toast("Сначала выберите процесс"); return }
        startActivity(Intent(this, MemoryViewActivity::class.java).putExtra("addr", addr).putExtra("dis", dis).putExtra("title", b.processLabel.text.toString()))
    }

    // ---------- Address list ----------

    private fun addEntry(e: Entry) {
        entries.add(e)
        tableAdapter.notifyItemInserted(entries.size - 1)
        b.tableList.scrollToPosition(entries.size - 1)
    }

    private fun setFrozen(e: Entry, on: Boolean) {
        if (needRoot() || pid == 0) { e.frozen = false; tableAdapter.notifyDataSetChanged(); return }
        e.frozen = on
        worker.execute {
            val r = RootShell.call(if (on) "FREEZE ${e.addrToken()} ${e.type}" else "UNFREEZE ${e.addrToken()}")
            if (!r.isOk()) ui.post { e.frozen = false; tableAdapter.notifyDataSetChanged(); showMessage("Freeze", r) }
        }
    }

    private fun entryMenu(e: Entry) {
        AlertDialog.Builder(this)
            .setTitle("${e.desc}  [${e.addr.hex()}]")
            .setItems(arrayOf(
                "Change value", "Change description", "Change type",
                "Pointer scan for this address", "Browse this memory region", "Disassemble this address", "Copy address", "Delete"
            )) { _, i ->
                when (i) {
                    0 -> inputDialog("Change value", if (e.value == "??") "" else e.value) { v -> writeValue(e, v) }
                    1 -> inputDialog("Description", e.desc) { v -> e.desc = v; tableAdapter.notifyDataSetChanged() }
                    2 -> AlertDialog.Builder(this).setTitle("Type")
                        .setItems(VT.numeric.toTypedArray()) { _, t ->
                            if (e.frozen) { e.frozen = false; worker.execute { RootShell.call("UNFREEZE ${e.addrToken()}") } }
                            e.type = t; e.value = "??"; tableAdapter.notifyDataSetChanged()
                        }.show()
                    3 -> startPointerScan(e.addr, e.type)
                    4 -> openMemoryView(e.addr)
                    5 -> openMemoryView(e.addr, true)
                    6 -> copy(e.addr.hex())
                    7 -> {
                        if (e.frozen) worker.execute { RootShell.call("UNFREEZE ${e.addrToken()}") }
                        val idx = entries.indexOf(e)
                        if (idx >= 0) { entries.removeAt(idx); tableAdapter.notifyItemRemoved(idx) }
                    }
                }
            }.show()
    }

    private fun writeValue(e: Entry, text: String) {
        if (needRoot() || pid == 0) return
        val v = Values.encodeNumber(text, e.type, false)
        if (v == null) { toast("Неверное значение"); return }
        worker.execute {
            val r = RootShell.call("WRITE ${e.addrToken()} ${e.type} $v")
            ui.post { if (!r.isOk()) showMessage("Write", r) }
        }
    }

    // ---------- Table files ----------

    private fun saveTable() {
        val u = tableUri
        if (u == null) saveTableAs.launch("table.CT") else saveTable(u)
    }

    private fun saveTable(uri: Uri) {
        try {
            contentResolver.openOutputStream(uri, "wt")!!.use { CtFile.save(entries, it) }
            toast("Сохранено: ${entries.size}")
        } catch (e: Exception) { showMessage("Save", e.toString()) }
    }

    private fun loadTable(uri: Uri) {
        worker.execute {
            try {
                val res = contentResolver.openInputStream(uri)!!.use { ins ->
                    CtFile.load(ins) { mod ->
                        val r = if (RootShell.alive && pid != 0) RootShell.call("MODBASE $mod") else "ERR"
                        if (r.isOk()) r.removePrefix("OK").trim().toLongOrNull(16) else null
                    }
                }
                ui.post {
                    tableUri = uri
                    entries.clear(); entries.addAll(res.entries)
                    tableAdapter.notifyDataSetChanged()
                    toast("Загружено: ${res.entries.size}, пропущено: ${res.skipped}")
                }
            } catch (e: Exception) { ui.post { showMessage("Load", e.toString()) } }
        }
    }

    // ---------- Periodic refresh (прогресс скана, значения адресного списка и найденных) ----------

    private fun startTicks() {
        tick.post(object : Runnable {
            override fun run() {
                try { tickOnce() } catch (_: Exception) {}
                tick.postDelayed(this, 500)
            }
        })
    }

    private fun <T> onUiSync(f: () -> T): T? {
        val ref = AtomicReference<T>()
        val latch = CountDownLatch(1)
        ui.post { try { ref.set(f()) } finally { latch.countDown() } }
        latch.await(2, TimeUnit.SECONDS)
        return ref.get()
    }

    private fun tickOnce() {
        if (!RootShell.alive) return
        if (scanning) {
            val p = RootShell.call("PROGRESS").removePrefix("OK").trim().toIntOrNull()
            if (p != null) ui.post { b.progress.progress = p }
            return
        }
        if (pid == 0) return
        tickN++

        val snap: List<Entry> = onUiSync { ArrayList(entries) } ?: return
        if (snap.isNotEmpty()) {
            val part = snap.take(300)
            val r = RootShell.call("MREAD " + part.joinToString(" ") { it.mreadToken() })
            if (r.isOk()) {
                val vals = r.payloadLines()
                ui.post {
                    var any = false
                    for ((i, e) in part.withIndex()) {
                        val nv = vals.getOrNull(i) ?: continue
                        val ch = e.value != "??" && nv != e.value
                        if (nv != e.value || ch != e.changed) { e.value = nv; e.changed = ch; any = true }
                    }
                    if (any) tableAdapter.notifyDataSetChanged()
                }
            }
        }

        val ptrs = snap.filter { it.ptr != null }.take(40)
        if (ptrs.isNotEmpty() && tickN % 2 == 1) {
            val res = ptrs.map { e -> RootShell.call("RESOLVE ${e.ptr}").let { r -> if (r.isOk()) r.removePrefix("OK").trim().toLongOrNull(16) else null } }
            ui.post {
                var any = false
                for ((i, e) in ptrs.withIndex()) {
                    val a = res[i] ?: 0L
                    if (a != e.addr) { e.addr = a; any = true }
                }
                if (any) tableAdapter.notifyDataSetChanged()
            }
        }

        if (tickN % 2 == 0 && hasScan) {
            val range = onUiSync {
                val lm = b.foundList.layoutManager as LinearLayoutManager
                val f = lm.findFirstVisibleItemPosition()
                val l = lm.findLastVisibleItemPosition()
                if (f < 0) null else f to (l - f + 1)
            }
            if (range != null && range.second > 0) {
                val r = RootShell.call("RES ${range.first} ${range.second}")
                if (r.isOk()) {
                    val rows = r.payloadLines().mapNotNull { line ->
                        val p = line.split('|')
                        if (p.size < 3) null else p[0].toLongOrNull(16)?.let { FoundRow(it, p[1], p[2]) }
                    }
                    ui.post { foundAdapter.updateCur(range.first, rows) }
                }
            }
        }
    }
}
