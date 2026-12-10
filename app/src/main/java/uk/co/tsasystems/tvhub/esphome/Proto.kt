package uk.co.tsasystems.tvhub.esphome

import java.io.ByteArrayOutputStream

/** Minimal protobuf writer for the ESPHome native API messages. */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    private fun varint(value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
    }

    private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

    private fun le32(v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    fun uint32(field: Int, v: Int): ProtoWriter = apply {
        if (v != 0) { tag(field, 0); varint(v.toLong() and 0xFFFFFFFFL) }
    }

    fun enumValue(field: Int, v: Int): ProtoWriter = uint32(field, v)

    fun bool(field: Int, v: Boolean): ProtoWriter = apply {
        if (v) { tag(field, 0); varint(1) }
    }

    fun fixed32(field: Int, v: Int): ProtoWriter = apply { tag(field, 5); le32(v) }

    fun float(field: Int, v: Float): ProtoWriter = apply { tag(field, 5); le32(java.lang.Float.floatToRawIntBits(v)) }

    fun bytes(field: Int, b: ByteArray): ProtoWriter = apply {
        tag(field, 2); varint(b.size.toLong()); out.write(b)
    }

    fun string(field: Int, v: String?): ProtoWriter = apply {
        if (!v.isNullOrEmpty()) bytes(field, v.toByteArray(Charsets.UTF_8))
    }

    /** Repeated string: one entry per value, empty strings included. */
    fun strings(field: Int, values: List<String>): ProtoWriter = apply {
        for (v in values) bytes(field, v.toByteArray(Charsets.UTF_8))
    }

    fun message(field: Int, w: ProtoWriter): ProtoWriter = bytes(field, w.toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Minimal protobuf reader: field number → values (Long for varint, Int for fixed32, ByteArray for bytes). */
class ProtoReader(private val data: ByteArray) {
    private var pos = 0
    val fields: Map<Int, List<Any>> = parse()

    private fun varint(): Long {
        var result = 0L
        var shift = 0
        while (pos < data.size) {
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
            if (shift > 63) break
        }
        throw IllegalArgumentException("Bad varint")
    }

    private fun parse(): Map<Int, List<Any>> {
        val map = HashMap<Int, MutableList<Any>>()
        while (pos < data.size) {
            val key = varint()
            val field = (key ushr 3).toInt()
            val value: Any = when ((key and 7).toInt()) {
                0 -> varint()
                1 -> {
                    var v = 0L
                    for (i in 0 until 8) v = v or ((data[pos + i].toLong() and 0xFF) shl (8 * i))
                    pos += 8
                    v
                }
                2 -> {
                    val len = varint().toInt()
                    val b = data.copyOfRange(pos, pos + len)
                    pos += len
                    b
                }
                5 -> {
                    var v = 0
                    for (i in 0 until 4) v = v or ((data[pos + i].toInt() and 0xFF) shl (8 * i))
                    pos += 4
                    v
                }
                else -> throw IllegalArgumentException("Unsupported wire type")
            }
            map.getOrPut(field) { mutableListOf() }.add(value)
        }
        return map
    }

    fun fixed32(field: Int): Int = (fields[field]?.firstOrNull() as? Int) ?: 0
    fun float(field: Int): Float = java.lang.Float.intBitsToFloat(fixed32(field))
    fun varint(field: Int): Long = (fields[field]?.firstOrNull() as? Long) ?: 0L
    fun bool(field: Int): Boolean = varint(field) != 0L
    fun string(field: Int): String = (fields[field]?.firstOrNull() as? ByteArray)?.toString(Charsets.UTF_8) ?: ""
    fun bytes(field: Int): ByteArray = (fields[field]?.firstOrNull() as? ByteArray) ?: ByteArray(0)
    fun messages(field: Int): List<ProtoReader> = fields[field].orEmpty().mapNotNull { (it as? ByteArray)?.let(::ProtoReader) }

    /** sint32 (zigzag) value. */
    fun sint32(field: Int): Int {
        val n = varint(field)
        return ((n ushr 1) xor -(n and 1)).toInt()
    }
}
