package com.smith.ce

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.util.LruCache
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.smith.ce.databinding.ActivityMemoryViewBinding

/** Hex-просмотрщик памяти (аналог Memory View из CE, без дизассемблера). Бесконечный список вверх и вниз. */
class MemoryViewActivity : AppCompatActivity() {

    private companion object {
        const val ROW = 8                  // байт в строке
        const val PAGE = 512               // байт в странице кэша
        const val ROWS_PER_PAGE = PAGE / ROW
        const val MID = (Int.MAX_VALUE / 2 / ROWS_PER_PAGE) * ROWS_PER_PAGE
    }

    private lateinit var b: ActivityMemoryViewBinding
    private var base = 0L                                   // адрес строки на позиции MID
    private val cache = LruCache<Long, String>(256)         // начало страницы -> hex ("??" = нечитаемо)
    private val requested = HashSet<Long>()

    // --- дизассемблер ---
    private class Ins(val addr: Long, val bytes: String, val mnem: String, val ops: String) {
        val size get() = bytes.length / 2
        val isBranch get() = mnem.startsWith("b") || mnem.startsWith("cb") || mnem.startsWith("tb") || mnem.startsWith("adr")
    }
    private val ins = ArrayList<Ins>()
    private var disMode = false
    private var thumb = false
    private var is64 = true
    private var disLoading = false
    private fun modeArg() = if (thumb) 1 else 0

    private val disAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = ins.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val tv = TextView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                typeface = Typeface.MONOSPACE
                textSize = 11.5f
                setPadding(dp(4), dp(4), dp(4), dp(4))
                isSingleLine = true
            }
            return object : RecyclerView.ViewHolder(tv) {}
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val i = ins[position]
            val sb = SpannableStringBuilder()
            fun add(t: String, color: Int, bold: Boolean = false) {
                val st = sb.length
                sb.append(t)
                sb.setSpan(ForegroundColorSpan(color), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (bold) sb.setSpan(StyleSpan(Typeface.BOLD), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            add(String.format("%012X  ", i.addr), Color.parseColor("#008000"))
            add(i.bytes.padEnd(if (thumb) 8 else 8) + "  ", Color.parseColor("#838383"))
            val mc = when {
                i.mnem == ".word" || i.mnem == ".short" -> Color.parseColor("#838383")
                i.mnem == "nop" -> Color.parseColor("#2E7D32")
                i.mnem.startsWith("ret") || i.mnem == "bx" -> Color.RED
                i.isBranch -> Color.parseColor("#0000C8")
                else -> Color.BLACK
            }
            add(i.mnem.padEnd(6) + " ", mc, true)
            add(i.ops, Color.BLACK)
            (h.itemView as TextView).text = sb
            h.itemView.setOnClickListener { insMenu(i) }
        }
    }

    private fun addrAt(pos: Int): Long = base + (pos - MID).toLong() * ROW

    private val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = Int.MAX_VALUE
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val tv = TextView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                typeface = Typeface.MONOSPACE
                textSize = 12f
                setPadding(dp(4), dp(3), dp(4), dp(3))
                setTextColor(0xFF000000.toInt())
                isSingleLine = true
            }
            return object : RecyclerView.ViewHolder(tv) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val addr = addrAt(position)
            val tv = h.itemView as TextView
            if (addr < 0) { tv.text = "................"; return }
            val page = addr and (PAGE - 1).toLong().inv()
            val hex = cache.get(page)
            if (hex == null) {
                fetch(page)
                tv.text = String.format("%012X  .. .. .. .. .. .. .. ..", addr)
                return
            }
            val off = (addr - page).toInt() * 2
            val sb = StringBuilder(String.format("%012X  ", addr))
            val ascii = StringBuilder()
            for (i in 0 until ROW) {
                val t = hex.substring(off + i * 2, off + i * 2 + 2)
                sb.append(if (t == "??") ".." else t).append(' ')
                val v = if (t == "??") -1 else t.toInt(16)
                ascii.append(if (v in 32..126) v.toChar() else '.')
            }
            tv.text = sb.append(' ').append(ascii).toString()
            tv.setOnClickListener { rowMenu(addr) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMemoryViewBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.mvTitle.text = "Memory Viewer — " + (intent.getStringExtra("title") ?: "")

        b.mvList.layoutManager = LinearLayoutManager(this)
        b.mvList.adapter = adapter
        b.mvList.itemAnimator = null

        b.mvGoto.setOnClickListener { inputDialog("Goto address (hex)", "", "7F00000000") { s ->
            val a = s.trim().removePrefix("0x").toULongOrNull(16)?.toLong()
            if (a == null) Toast.makeText(this, "Неверный адрес", Toast.LENGTH_SHORT).show() else goto(a)
        } }
        b.mvRegions.setOnClickListener { showRegions() }
        b.mvRefresh.setOnClickListener { cache.evictAll(); requested.clear(); adapter.notifyDataSetChanged() }

        b.mvDis.layoutManager = LinearLayoutManager(this)
        b.mvDis.adapter = disAdapter
        b.mvDis.itemAnimator = null
        b.mvDis.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (disLoading || ins.isEmpty()) return
                val lm = rv.layoutManager as LinearLayoutManager
                if (dy < 0 && lm.findFirstVisibleItemPosition() < 6) loadUp()
                else if (dy > 0 && lm.findLastVisibleItemPosition() > ins.size - 8) loadDown()
            }
        })
        b.mvMode.setOnClickListener { toggleMode() }
        b.mvThumb.setOnClickListener {
            thumb = !thumb
            b.mvThumb.text = if (thumb) "Mode: Thumb" else "Mode: ARM"
            if (disMode) showDisasm(topAddress())
        }
        Thread {
            val r = RootShell.call("INFO")
            is64 = !r.startsWith("OK 32")
            runOnUiThread { b.mvThumb.visibility = if (is64) View.GONE else View.VISIBLE }
        }.start()

        val a = intent.getLongExtra("addr", 0L)
        goto(if (a != 0L) a else 0x10000L)
        if (a == 0L) showRegions()
        if (intent.getBooleanExtra("dis", false) && a != 0L) toggleMode(a)
    }

    private fun goto(addr: Long) {
        if (disMode) { showDisasm(addr); return }
        base = addr and 7L.inv()
        (b.mvList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(MID, 0)
        adapter.notifyDataSetChanged()
        b.mvHint.text = "0x${addr.hex()}  ·  tap a row to edit bytes"
    }

    /** Адрес верхней видимой строки текущего режима. */
    private fun topAddress(): Long {
        if (disMode) {
            val p = (b.mvDis.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
            return ins.getOrNull(p.coerceAtLeast(0))?.addr ?: base
        }
        val p = (b.mvList.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
        return addrAt(p.coerceAtLeast(0))
    }

    private fun toggleMode(startAt: Long? = null) {
        val at = startAt ?: topAddress()
        disMode = !disMode
        b.mvMode.text = if (disMode) "Hex view" else "Disassembler"
        b.mvList.visibility = if (disMode) View.GONE else View.VISIBLE
        b.mvDis.visibility = if (disMode) View.VISIBLE else View.GONE
        b.mvHeader.text = if (disMode) "Address       Bytes     Instruction" else "Address       00 01 02 03 04 05 06 07  Text"
        if (disMode) showDisasm(at) else { disMode = false; goto(at) }
    }

    private fun parseIns(r: String): List<Ins> = if (!r.isOk()) emptyList() else r.payloadLines().mapNotNull { l ->
        val p = l.split('|', limit = 4)
        val a = p.getOrNull(0)?.toLongOrNull(16)
        if (a == null || p.size < 4) null else Ins(a, p[1], p[2], p[3])
    }

    private fun showDisasm(addr: Long) {
        disLoading = true
        Thread {
            val up = parseIns(RootShell.call("DISASMUP ${addr.hex()} 24 ${modeArg()}"))
            val dn = RootShell.call("DISASM ${addr.hex()} 64 ${modeArg()}")
            val down = parseIns(dn)
            runOnUiThread {
                ins.clear(); ins.addAll(up); ins.addAll(down)
                disAdapter.notifyDataSetChanged()
                (b.mvDis.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(up.size, 0)
                b.mvHint.text = if (down.isEmpty()) (if (dn.isOk()) "нет данных" else dn)
                                else "0x${addr.hex()}  ·  tap an instruction for actions"
                disLoading = false
            }
        }.start()
    }

    private fun loadDown() {
        val last = ins.lastOrNull() ?: return
        disLoading = true
        Thread {
            val list = parseIns(RootShell.call("DISASM ${(last.addr + last.size).hex()} 48 ${modeArg()}"))
            runOnUiThread {
                if (list.isNotEmpty()) { val s = ins.size; ins.addAll(list); disAdapter.notifyItemRangeInserted(s, list.size) }
                disLoading = false
            }
        }.start()
    }

    private fun loadUp() {
        val first = ins.firstOrNull() ?: return
        disLoading = true
        Thread {
            val list = parseIns(RootShell.call("DISASMUP ${first.addr.hex()} 32 ${modeArg()}"))
            runOnUiThread {
                if (list.isNotEmpty()) {
                    val lm = b.mvDis.layoutManager as LinearLayoutManager
                    val fp = lm.findFirstVisibleItemPosition()
                    val off = b.mvDis.getChildAt(0)?.top ?: 0
                    ins.addAll(0, list)
                    disAdapter.notifyItemRangeInserted(0, list.size)
                    lm.scrollToPositionWithOffset(fp + list.size, off)
                }
                disLoading = false
            }
        }.start()
    }

    private fun nopBytes(i: Ins): String = when {
        !thumb && is64 -> "1F2003D5"
        !thumb -> "00F020E3"
        i.size == 2 -> "00BF"
        else -> "AFF30080"
    }

    private fun insMenu(i: Ins) {
        val target = Regex("#0x([0-9a-fA-F]+)").findAll(i.ops).lastOrNull()?.groupValues?.get(1)?.toLongOrNull(16)
        val items = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        if (i.isBranch && target != null) { items.add("Go to 0x${target.hex()}"); acts.add { showDisasm(target) } }
        items.add("Patch: NOP"); acts.add { patch(i, nopBytes(i)) }
        items.add("Patch bytes…"); acts.add {
            inputDialog("Bytes at ${i.addr.hex()} (${i.size} B now)", i.bytes.chunked(2).joinToString(" "), "AA BB CC DD") { t -> patch(i, t) }
        }
        items.add("View in hex"); acts.add { toggleMode(i.addr) }
        items.add("Copy address"); acts.add {
            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("addr", i.addr.hex()))
        }
        AlertDialog.Builder(this).setTitle("${i.addr.hex()}  ${i.mnem} ${i.ops}")
            .setItems(items.toTypedArray()) { _, k -> acts[k]() }.show()
    }

    private fun patch(i: Ins, text: String) {
        val clean = text.replace(Regex("[\\s,]"), "").removePrefix("0x")
        if (clean.isEmpty() || clean.length % 2 != 0 || !clean.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            Toast.makeText(this, "Нужен hex чётной длины", Toast.LENGTH_SHORT).show(); return
        }
        Thread {
            val r = RootShell.call("WRITEMEM ${i.addr.hex()} ${clean.uppercase()}")
            runOnUiThread {
                if (!r.isOk()) Toast.makeText(this, r, Toast.LENGTH_LONG).show()
                showDisasm(i.addr)
            }
        }.start()
    }

    private fun fetch(page: Long) {
        if (!requested.add(page)) return
        Thread {
            val r = RootShell.call("READMEM ${page.hex()} $PAGE")
            val hex = r.payloadLines().firstOrNull()?.takeIf { it.length == PAGE * 2 } ?: "??".repeat(PAGE)
            runOnUiThread {
                cache.put(page, hex)
                requested.remove(page)
                val first = MID + ((page - base) / ROW).toInt()
                adapter.notifyItemRangeChanged(first, ROWS_PER_PAGE)
            }
        }.start()
    }

    private fun showRegions() {
        Thread {
            val r = RootShell.call("MAPS")
            val lines = r.payloadLines()
            runOnUiThread {
                if (!r.isOk() || lines.isEmpty()) { Toast.makeText(this, r, Toast.LENGTH_LONG).show(); return@runOnUiThread }
                val labels = lines.map { l ->
                    val p = l.split(' ', limit = 3)
                    val path = p.getOrNull(2)?.substringAfterLast('/') ?: ""
                    "${p[0]} ${p.getOrNull(1) ?: ""} $path"
                }
                AlertDialog.Builder(this).setTitle("Memory regions (${lines.size})")
                    .setItems(labels.toTypedArray()) { _, i ->
                        lines[i].substringBefore('-').toULongOrNull(16)?.let { goto(it.toLong()) }
                    }.show()
            }
        }.start()
    }

    private fun rowMenu(addr: Long) {
        AlertDialog.Builder(this).setTitle("0x${addr.hex()}")
            .setItems(arrayOf("Edit bytes…", "Goto here")) { _, i ->
                when (i) {
                    0 -> inputDialog("Bytes at ${addr.hex()} (hex, e.g. 90 90 90)", "", "AA BB CC") { s -> writeBytes(addr, s) }
                    1 -> goto(addr)
                }
            }.show()
    }

    private fun writeBytes(addr: Long, text: String) {
        val clean = text.replace(Regex("[\\s,]"), "").removePrefix("0x")
        if (clean.isEmpty() || clean.length % 2 != 0 || !clean.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            Toast.makeText(this, "Нужен hex чётной длины", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val r = RootShell.call("WRITEMEM ${addr.hex()} ${clean.uppercase()}")
            runOnUiThread {
                if (!r.isOk()) Toast.makeText(this, r, Toast.LENGTH_LONG).show()
                cache.evictAll(); requested.clear(); adapter.notifyDataSetChanged()
            }
        }.start()
    }
}
