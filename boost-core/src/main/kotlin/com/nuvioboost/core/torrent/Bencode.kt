package com.nuvioboost.core.torrent

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Minimal, exact Bencode encoder/decoder supporting raw byte slices for SHA-1 `info_hash` computation.
 */
sealed class BValue {
    data class BInt(val value: Long) : BValue()
    data class BBytes(val value: ByteArray) : BValue() {
        fun asUtf8(): String = String(value, Charsets.UTF_8)
        override fun equals(other: Any?): Boolean = other is BBytes && value.contentEquals(other.value)
        override fun hashCode(): Int = value.contentHashCode()
    }
    data class BList(val items: List<BValue>) : BValue()
    data class BDict(val entries: LinkedHashMap<String, BValue>, val rawRange: IntRange? = null) : BValue() {
        operator fun get(key: String): BValue? = entries[key]
        fun getString(key: String): String? = (entries[key] as? BBytes)?.asUtf8()
        fun getBytes(key: String): ByteArray? = (entries[key] as? BBytes)?.value
        fun getLong(key: String): Long? = (entries[key] as? BInt)?.value
        fun getList(key: String): List<BValue>? = (entries[key] as? BList)?.items
        fun getDict(key: String): BDict? = entries[key] as? BDict
    }
}

object Bencode {
    fun decode(data: ByteArray, offset: Int = 0): Pair<BValue, Int> {
        val parser = Parser(data, offset)
        val value = parser.parse()
        return value to parser.pos
    }

    fun decodeAll(data: ByteArray): BValue = decode(data, 0).first

    fun encode(value: BValue): ByteArray {
        val out = ByteArrayOutputStream()
        write(value, out)
        return out.toByteArray()
    }

    fun dictOf(vararg pairs: Pair<String, BValue>): BValue.BDict {
        val map = LinkedHashMap<String, BValue>()
        pairs.sortedBy { it.first }.forEach { (k, v) -> map[k] = v }
        return BValue.BDict(map)
    }

    fun str(s: String): BValue.BBytes = BValue.BBytes(s.toByteArray(Charsets.UTF_8))
    fun bytes(b: ByteArray): BValue.BBytes = BValue.BBytes(b)
    fun int(v: Long): BValue.BInt = BValue.BInt(v)
    fun list(items: List<BValue>): BValue.BList = BValue.BList(items)

    private fun write(v: BValue, out: ByteArrayOutputStream) {
        when (v) {
            is BValue.BInt -> {
                out.write('i'.code)
                out.write(v.value.toString().toByteArray(Charsets.US_ASCII))
                out.write('e'.code)
            }
            is BValue.BBytes -> {
                out.write(v.value.size.toString().toByteArray(Charsets.US_ASCII))
                out.write(':'.code)
                out.write(v.value)
            }
            is BValue.BList -> {
                out.write('l'.code)
                v.items.forEach { write(it, out) }
                out.write('e'.code)
            }
            is BValue.BDict -> {
                out.write('d'.code)
                v.entries.entries.sortedWith { a, b ->
                    compareUnsigned(a.key.toByteArray(Charsets.UTF_8), b.key.toByteArray(Charsets.UTF_8))
                }.forEach { (k, child) ->
                    val kb = k.toByteArray(Charsets.UTF_8)
                    out.write(kb.size.toString().toByteArray(Charsets.US_ASCII))
                    out.write(':'.code)
                    out.write(kb)
                    write(child, out)
                }
                out.write('e'.code)
            }
        }
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private class Parser(private val data: ByteArray, var pos: Int) {
        fun parse(): BValue {
            if (pos >= data.size) throw IOException("Unexpected EOF in bencode")
            return when (val ch = data[pos].toInt().toChar()) {
                'i' -> parseInt()
                'l' -> parseList()
                'd' -> parseDict()
                in '0'..'9' -> parseBytes()
                else -> throw IOException("Invalid bencode token '$ch' at $pos")
            }
        }

        private fun parseInt(): BValue.BInt {
            pos += 1 // skip 'i'
            val end = indexOf('e'.code.toByte(), pos)
            if (end < 0) throw IOException("Unterminated bencode int")
            val text = String(data, pos, end - pos, Charsets.US_ASCII)
            pos = end + 1
            return BValue.BInt(text.toLong())
        }

        private fun parseBytes(): BValue.BBytes {
            val colon = indexOf(':'.code.toByte(), pos)
            if (colon < 0) throw IOException("Unterminated bencode string length")
            val len = String(data, pos, colon - pos, Charsets.US_ASCII).toInt()
            if (len < 0 || colon + 1 + len > data.size) throw IOException("Invalid bencode string length $len")
            val slice = data.copyOfRange(colon + 1, colon + 1 + len)
            pos = colon + 1 + len
            return BValue.BBytes(slice)
        }

        private fun parseList(): BValue.BList {
            pos += 1 // skip 'l'
            val items = mutableListOf<BValue>()
            while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                items.add(parse())
            }
            if (pos >= data.size) throw IOException("Unterminated bencode list")
            pos += 1
            return BValue.BList(items)
        }

        private fun parseDict(): BValue.BDict {
            val start = pos
            pos += 1 // skip 'd'
            val map = LinkedHashMap<String, BValue>()
            while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                val key = parseBytes().asUtf8()
                val value = parse()
                map[key] = value
            }
            if (pos >= data.size) throw IOException("Unterminated bencode dict")
            pos += 1
            return BValue.BDict(map, rawRange = start until pos)
        }

        private fun indexOf(target: Byte, from: Int): Int {
            for (i in from until data.size) {
                if (data[i] == target) return i
            }
            return -1
        }
    }
}
