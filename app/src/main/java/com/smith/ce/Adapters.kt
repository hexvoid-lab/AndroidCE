package com.smith.ce

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class FoundAdapter(
    private val onClick: (FoundRow) -> Unit,
    private val onLong: (FoundRow) -> Unit
) : RecyclerView.Adapter<FoundAdapter.VH>() {

    private val rows = ArrayList<FoundRow>()

    fun set(list: List<FoundRow>) { rows.clear(); rows.addAll(list); notifyDataSetChanged() }
    fun append(list: List<FoundRow>) { val s = rows.size; rows.addAll(list); notifyItemRangeInserted(s, list.size) }
    fun clear() = set(emptyList())
    override fun getItemCount() = rows.size

    fun updateCur(first: Int, list: List<FoundRow>) {
        var changed = false
        for ((k, r) in list.withIndex()) {
            val i = first + k
            if (i in rows.indices && rows[i].addr == r.addr && rows[i].cur != r.cur) {
                rows[i].cur = r.cur
                changed = true
            }
        }
        if (changed) notifyItemRangeChanged(first, list.size)
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val addr: TextView = v.findViewById(R.id.tvAddr)
        val value: TextView = v.findViewById(R.id.tvVal)
        val prev: TextView = v.findViewById(R.id.tvPrev)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_found, parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val r = rows[position]
        h.addr.text = r.addr.hex16()
        h.value.text = r.cur
        h.prev.text = r.prev
        h.value.setTextColor(if (r.cur != r.prev) Color.RED else Color.BLACK)
        h.itemView.setOnClickListener { onClick(r) }
        h.itemView.setOnLongClickListener { onLong(r); true }
    }
}

class TableAdapter(
    private val entries: List<Entry>,
    private val onToggle: (Entry, Boolean) -> Unit,
    private val onClick: (Entry) -> Unit
) : RecyclerView.Adapter<TableAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val active: CheckBox = v.findViewById(R.id.cbActive)
        val desc: TextView = v.findViewById(R.id.tvDesc)
        val addr: TextView = v.findViewById(R.id.tvAddr)
        val type: TextView = v.findViewById(R.id.tvType)
        val value: TextView = v.findViewById(R.id.tvValue)
    }

    override fun getItemCount() = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_table, parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val e = entries[position]
        h.desc.text = e.desc
        h.addr.text = if (e.ptr != null) "P→" + (if (e.addr != 0L) e.addr.hex() else "?") else e.addr.hex()
        h.type.text = VT.numeric[e.type.coerceIn(0, 5)]
        h.value.text = e.value
        // красный = значение только что изменилось (как в CE), синий = заморожено
        h.value.setTextColor(when {
            e.frozen -> Color.parseColor("#0000C8")
            e.changed -> Color.RED
            else -> Color.BLACK
        })
        h.active.setOnCheckedChangeListener(null)
        h.active.isChecked = e.frozen
        h.active.setOnCheckedChangeListener { _, on -> onToggle(e, on) }
        h.itemView.setOnClickListener { onClick(e) }
        h.itemView.setOnLongClickListener { onClick(e); true }
    }
}
