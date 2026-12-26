package com.smith.ce

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.smith.ce.databinding.ActivityProcessListBinding

/** Аналог окна "Process List" из Cheat Engine: вкладки Applications / Processes + фильтр. */
class ProcessListActivity : AppCompatActivity() {

    private data class Proc(val pid: Int, val uid: Int, val name: String)

    private lateinit var b: ActivityProcessListBinding
    private var all: List<Proc> = emptyList()
    private var appsOnly = true
    private val shown = ArrayList<Proc>()

    private val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val tv = TextView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(dp(8), dp(9), dp(8), dp(9))
                textSize = 13f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(0xFF000000.toInt())
                isSingleLine = true
            }
            return object : RecyclerView.ViewHolder(tv) {}
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val p = shown[position]
            (h.itemView as TextView).text = String.format("%08X-%s", p.pid, p.name)
            h.itemView.setOnClickListener {
                setResult(RESULT_OK, Intent().putExtra("pid", p.pid).putExtra("name", p.name))
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityProcessListBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.procList.layoutManager = LinearLayoutManager(this)
        b.procList.adapter = adapter
        b.tabApps.setOnClickListener { appsOnly = true; applyFilter() }
        b.tabProcs.setOnClickListener { appsOnly = false; applyFilter() }
        b.btnRefresh.setOnClickListener { load() }
        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b4: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })
        load()
    }

    private fun load() {
        b.procStatus.text = "Loading…"
        Thread {
            val r = RootShell.call("PROCS")
            val list = if (r.isOk()) r.payloadLines().mapNotNull { line ->
                val p = line.split('|', limit = 3)
                val pid = p.getOrNull(0)?.toIntOrNull()
                val uid = p.getOrNull(1)?.toIntOrNull()
                if (pid == null || uid == null || p.size < 3) null else Proc(pid, uid, p[2])
            } else emptyList()
            runOnUiThread {
                all = list
                if (!r.isOk()) b.procStatus.text = r
                applyFilter()
            }
        }.start()
    }

    private fun applyFilter() {
        val q = b.etSearch.text.toString().trim().lowercase()
        shown.clear()
        shown.addAll(
            all.filter { (!appsOnly || (it.uid >= 10000 && it.name.contains('.'))) && (q.isEmpty() || it.name.lowercase().contains(q) || "%x".format(it.pid).contains(q)) }
                .sortedWith(compareBy({ it.name.lowercase() }, { it.pid }))
        )
        adapter.notifyDataSetChanged()
        b.procStatus.text = "${shown.size} / ${all.size}  ·  ${if (appsOnly) "Applications" else "Processes"}"
    }
}
