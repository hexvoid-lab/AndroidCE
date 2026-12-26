package com.smith.ce

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.smith.ce.databinding.ActivityPointerScanBinding

/**
 * Pointer scan: ищет цепочки  модуль+смещение -> [+o1] -> [+o2] ... -> целевой адрес,
 * которые переживают перезапуск игры (ASLR меняет кучу, но не пару "модуль + смещение").
 */
class PointerScanActivity : AppCompatActivity() {

    private class Row(val module: String, val modOff: String, val offs: String, val cur: String) {
        val spec get() = "$module,$modOff,$offs"
        val text get() = "$module+$modOff  →  " + offs.split(',').joinToString("  →  ") { "[+$it]" }
    }

    private lateinit var b: ActivityPointerScanBinding
    private val rows = ArrayList<Row>()
    private var target = 0L
    private var type = 2
    @Volatile private var scanning = false

    private val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val tv = TextView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(dp(6), dp(7), dp(6), dp(7))
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(0xFF000000.toInt())
            }
            return object : RecyclerView.ViewHolder(tv) {}
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val r = rows[position]
            (h.itemView as TextView).text = r.text
            h.itemView.setOnClickListener { rowMenu(r) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPointerScanBinding.inflate(layoutInflater)
        setContentView(b.root)

        target = intent.getLongExtra("addr", 0L)
        type = intent.getIntExtra("type", 2)
        b.psTitle.text = "Pointer scan — 0x${target.hex()}  (${intent.getStringExtra("title") ?: ""})"

        b.psList.layoutManager = LinearLayoutManager(this)
        b.psList.adapter = adapter
        b.psStart.setOnClickListener { start() }
        b.psStop.setOnClickListener { Thread { RootShell.call("CANCEL") }.start() }
    }

    private fun start() {
        if (scanning) return
        val depth = (b.psDepth.text.toString().toIntOrNull() ?: 3).coerceIn(1, 6)
        val maxOff = b.psMaxOff.text.toString().trim().removePrefix("0x").toLongOrNull(16)
        val maxRes = (b.psMaxRes.text.toString().toIntOrNull() ?: 2000).coerceIn(1, 20000)
        if (maxOff == null || maxOff < 1 || maxOff > 0xFFFF) { b.psStatus.text = "Max offset: hex 1..FFFF"; return }

        scanning = true
        b.psStart.isEnabled = false
        b.psStop.isEnabled = true
        b.psProgress.progress = 0
        b.psStatus.text = "Сканирую память (уровней: $depth)…"
        rows.clear(); adapter.notifyDataSetChanged()

        Thread {   // опрос прогресса
            while (scanning) {
                val p = RootShell.call("PROGRESS").removePrefix("OK").trim().toIntOrNull()
                if (p != null) runOnUiThread { b.psProgress.progress = p }
                Thread.sleep(400)
            }
        }.start()

        Thread {
            val r = RootShell.call("PSCAN ${target.hex()} $depth ${maxOff.toString(16)} $maxRes")
            scanning = false
            val res = if (r.isOk()) RootShell.call("PRES 0 $maxRes") else r
            val list = if (res.isOk()) res.payloadLines().mapNotNull { l ->
                val p = l.split('|')
                if (p.size < 4) null else Row(p[0], p[1], p[2], p[3])
            } else emptyList()
            runOnUiThread {
                b.psStart.isEnabled = true
                b.psStop.isEnabled = false
                b.psProgress.progress = 100
                if (!r.isOk()) { b.psStatus.text = r; return@runOnUiThread }
                rows.addAll(list)
                adapter.notifyDataSetChanged()
                b.psStatus.text = "Найдено цепочек: ${list.size}" +
                    (if (r.contains("TRUNC")) "  (обрезано — сузьте offset/уровни)" else "") +
                    if (list.isEmpty()) "\nПопробуйте больше уровней или больший offset." else "\nТап по строке — добавить в список."
            }
        }.start()
    }

    private fun rowMenu(r: Row) {
        AlertDialog.Builder(this).setTitle(r.text)
            .setItems(arrayOf("Add to address list", "Copy chain")) { _, i ->
                when (i) {
                    0 -> {
                        val cur = r.cur.toLongOrNull(16) ?: target
                        setResult(RESULT_OK, Intent().putExtra("ptr", r.spec).putExtra("addr", cur).putExtra("type", type))
                        finish()
                    }
                    1 -> (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("ptr", r.text))
                }
            }.show()
    }
}
