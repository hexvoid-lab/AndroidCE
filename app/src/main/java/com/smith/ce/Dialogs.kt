package com.smith.ce

import android.content.Context
import android.text.InputType
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

fun Context.showMessage(title: String, msg: String) {
    AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("OK", null).show()
}

fun Context.inputDialog(title: String, initial: String = "", hint: String = "", ok: (String) -> Unit) {
    val et = EditText(this).apply {
        setText(initial)
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine()
        setSelection(text.length)
    }
    val box = LinearLayout(this).apply {
        setPadding(dp(20), dp(8), dp(20), 0)
        addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    AlertDialog.Builder(this)
        .setTitle(title)
        .setView(box)
        .setPositiveButton("OK") { _, _ -> ok(et.text.toString()) }
        .setNegativeButton("Cancel", null)
        .show()
}

/** Окно "Add Address" из Cheat Engine. */
fun Context.addAddressDialog(onOk: (desc: String, addr: Long, type: Int) -> Unit) {
    val col = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
    }
    fun label(t: String) = TextView(this).apply { text = t; textSize = 12f }
    val etAddr = EditText(this).apply {
        hint = "Address (hex)"; setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }
    val sp = Spinner(this).apply {
        adapter = ArrayAdapter(this@addAddressDialog, android.R.layout.simple_spinner_dropdown_item, VT.numeric)
        setSelection(2)
    }
    val etDesc = EditText(this).apply { hint = "Description"; setSingleLine(); setText("No description") }
    col.addView(label("Address")); col.addView(etAddr)
    col.addView(label("Type")); col.addView(sp)
    col.addView(label("Description")); col.addView(etDesc)

    AlertDialog.Builder(this)
        .setTitle("Add Address")
        .setView(col)
        .setPositiveButton("OK") { _, _ ->
            val a = etAddr.text.toString().trim().removePrefix("0x").toULongOrNull(16)?.toLong()
            if (a == null) showMessage("Add Address", "Неверный адрес")
            else onOk(etDesc.text.toString().ifEmpty { "No description" }, a, sp.selectedItemPosition)
        }
        .setNegativeButton("Cancel", null)
        .show()
}
