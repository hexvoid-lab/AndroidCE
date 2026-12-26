package com.smith.ce

object VT {
    /** Типы, которые умеет читать/писать адресный список (совпадает с кодами нативного ядра). */
    val numeric = listOf("Byte", "2 Bytes", "4 Bytes", "8 Bytes", "Float", "Double")

    /** Выпадающий список "Value Type" в панели сканирования. */
    val scanTypes = numeric + listOf("Text", "Unicode text", "Array of byte")

    const val TEXT = 6
    const val UNICODE = 7
    const val AOB = 8
}

data class Entry(
    var desc: String,
    var addr: Long,
    var type: Int = 2,
    var frozen: Boolean = false,
    var value: String = "??",
    var changed: Boolean = false,
    var ptr: String? = null          // "module,HEXOFF,HEXo1,HEXo2" - pointer-цепочка (если задана, addr - последний разрешённый)
)

/** Токен адреса для протокола: hex или @spec. */
fun Entry.addrToken(): String = if (ptr != null) "@$ptr" else addr.hex()
fun Entry.mreadToken(): String = if (ptr != null) "@$ptr=$type" else "${addr.hex()}:$type"

data class FoundRow(val addr: Long, val prev: String, var cur: String)

fun Long.hex(): String = java.lang.Long.toHexString(this).uppercase()
fun Long.hex16(): String = String.format("%016X", this)

object Values {
    /** Число -> строка для протокола (знаковое десятичное для целых; как есть для float). null = неверный ввод. */
    fun encodeNumber(text: String, vt: Int, hex: Boolean): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return when (vt) {
            4, 5 -> {
                val n = t.replace(',', '.')
                if (n.toDoubleOrNull() != null) n else null
            }
            else -> {
                val v: Long? =
                    if (hex) t.removePrefix("0x").removePrefix("0X").toULongOrNull(16)?.toLong()
                    else t.toLongOrNull() ?: t.toULongOrNull()?.toLong()
                v?.toString()
            }
        }
    }

    /** Text / Unicode / AOB -> "41,42,??,43". null = неверный ввод. */
    fun encodePattern(text: String, kind: Int): String? {
        if (text.isEmpty()) return null
        val bytes: List<String> = when (kind) {
            VT.TEXT -> text.toByteArray(Charsets.UTF_8).map { "%02X".format(it.toInt() and 0xFF) }
            VT.UNICODE -> text.toByteArray(Charsets.UTF_16LE).map { "%02X".format(it.toInt() and 0xFF) }
            else -> text.trim().split(Regex("\\s+")).map { tok ->
                when {
                    tok == "??" || tok == "?" || tok == "**" -> "??"
                    Regex("^[0-9A-Fa-f]{1,2}$").matches(tok) -> tok.uppercase().padStart(2, '0')
                    else -> return null
                }
            }
        }
        if (bytes.isEmpty() || bytes.size > 256) return null
        return bytes.joinToString(",")
    }
}
