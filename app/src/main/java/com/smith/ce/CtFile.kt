package com.smith.ce

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.OutputStream

/** Минимальный формат .CT, совместимый по структуре с Cheat Engine (CheatTable/CheatEntries/CheatEntry). */
object CtFile {
    private val typeNames = VT.numeric

    fun save(entries: List<Entry>, out: OutputStream) {
        val xs = Xml.newSerializer()
        xs.setOutput(out, "UTF-8")
        xs.startDocument("UTF-8", true)
        xs.text("\n")
        xs.startTag(null, "CheatTable")
        xs.attribute(null, "CheatEngineTableVersion", "29")
        xs.startTag(null, "CheatEntries")
        entries.forEachIndexed { i, e ->
            xs.startTag(null, "CheatEntry")
            tag(xs, "ID", i.toString())
            tag(xs, "Description", "\"${e.desc}\"")
            tag(xs, "VariableType", typeNames[e.type.coerceIn(0, 5)])
            val pp = e.ptr?.split(',')
            if (pp != null && pp.size >= 3) {
                // формат CE: <Offsets> перечислены от ПОСЛЕДНЕГО применяемого смещения к первому
                tag(xs, "Address", "\"${pp[0]}\"+${pp[1]}")
                xs.startTag(null, "Offsets")
                for (o in pp.drop(2).reversed()) tag(xs, "Offset", o)
                xs.endTag(null, "Offsets")
            } else if (pp != null && pp.size == 2) {
                tag(xs, "Address", "\"${pp[0]}\"+${pp[1]}")
            } else {
                tag(xs, "Address", e.addr.hex())
            }
            xs.endTag(null, "CheatEntry")
        }
        xs.endTag(null, "CheatEntries")
        xs.endTag(null, "CheatTable")
        xs.endDocument()
        out.flush()
    }

    private fun tag(xs: org.xmlpull.v1.XmlSerializer, name: String, text: String) {
        xs.startTag(null, name)
        xs.text(text)
        xs.endTag(null, name)
    }

    class Result(val entries: List<Entry>, val skipped: Int)

    /** moduleBase: имя модуля -> база (для адресов вида "libfoo.so"+1A2B). */
    fun load(input: InputStream, moduleBase: (String) -> Long?): Result {
        val p = Xml.newPullParser()
        p.setInput(input, "UTF-8")
        val list = ArrayList<Entry>()
        var skipped = 0

        var inEntry = false
        var desc = ""
        var type = ""
        var addr = ""
        var cur = ""
        var depth = 0
        val offsets = ArrayList<String>()
        val stack = ArrayList<Boolean>()   // стек: открыт ли CheatEntry на каждом уровне

        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    cur = ""
                    if (p.name == "CheatEntry") {
                        stack.add(inEntry)
                        inEntry = true
                        desc = ""; type = ""; addr = ""; offsets.clear()
                    }
                    depth++
                }
                XmlPullParser.TEXT -> cur += p.text
                XmlPullParser.END_TAG -> {
                    depth--
                    when (p.name) {
                        "Description" -> if (inEntry) desc = cur.trim().removeSurrounding("\"")
                        "VariableType" -> if (inEntry) type = cur.trim()
                        "Address" -> if (inEntry) addr = cur.trim()
                        "Offset" -> if (inEntry) offsets.add(cur.trim())
                        "CheatEntry" -> {
                            if (addr.isNotEmpty()) {
                                val t = typeNames.indexOf(type)
                                val d = desc.ifEmpty { "No description" }
                                val mo = moduleOffset(addr)
                                if (t >= 0 && offsets.isNotEmpty()) {
                                    // pointer-запись: разрешается на стороне root-демона, нужен модуль+смещение
                                    if (mo != null && offsets.all { o -> o.toLongOrNull(16) != null })
                                        list.add(Entry(d, 0L, t, ptr = (listOf(mo.first, mo.second) + offsets.reversed()).joinToString(",")))
                                    else skipped++
                                } else {
                                    val a = resolve(addr, moduleBase)
                                    if (t >= 0 && a != null) list.add(Entry(d, a, t)) else skipped++
                                }
                            }
                            inEntry = if (stack.isNotEmpty()) stack.removeAt(stack.size - 1) else false
                        }
                    }
                    cur = ""
                }
            }
            ev = p.next()
        }
        return Result(list, skipped)
    }

    /** "libfoo.so"+1A2B -> (libfoo.so, 1A2B) */
    private fun moduleOffset(s: String): Pair<String, String>? {
        val q = s.lastIndexOf('"')
        if (!s.startsWith("\"") || q <= 0) return null
        val off = s.substring(q + 1).trim().removePrefix("+")
        if (off.toLongOrNull(16) == null) return null
        return s.substring(1, q) to off
    }

    private fun resolve(s: String, moduleBase: (String) -> Long?): Long? {
        val plus = s.indexOf('+')
        if (s.startsWith("\"") && plus > 0) {
            val mod = s.substring(1, s.lastIndexOf('"', plus))
            val off = s.substring(plus + 1).trim().toLongOrNull(16) ?: return null
            val base = moduleBase(mod) ?: return null
            return base + off
        }
        return s.removePrefix("0x").toULongOrNull(16)?.toLong()
    }
}
