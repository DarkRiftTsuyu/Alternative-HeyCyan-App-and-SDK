package com.fersaiyan.cyanbridge.shared.audio

/** The protobuf fields of an AIMB message; what cannot be read is left out. */
internal class AimbFields(bytes: ByteArray) {
    private val numbers = HashMap<Int, Long>()
    private val blocks = HashMap<Int, MutableList<ByteArray>>()

    /** The low 32 bits: a negative number is written with 64. */
    fun number(field: Int): Long? = numbers[field]?.and(0xFFFFFFFFL)
    fun bytes(field: Int): ByteArray? = blocks[field]?.last()
    fun all(field: Int): List<ByteArray> = blocks[field].orEmpty()
    fun text(field: Int): String = bytes(field)?.decodeToString().orEmpty()

    init {
        var at = 0
        fun next(): Long {
            var value = 0L
            var shift = 0
            while (at < bytes.size && shift < 64) {
                val one = bytes[at++].toInt() and 0xFF
                value = value or ((one and 0x7F).toLong() shl shift)
                if (one < 0x80) break
                shift += 7
            }
            return value
        }
        fun fixed(size: Int): Long = (0 until size).fold(0L) { all, i -> all or ((bytes[at + i].toLong() and 0xFF) shl (8 * i)) }.also { at += size }
        while (at < bytes.size) {
            val tag = next().toInt()
            val field = tag ushr 3
            when (tag and 7) {
                0 -> numbers[field] = next()
                1 -> {
                    if (bytes.size - at < 8) break
                    numbers[field] = fixed(8)
                }
                2 -> {
                    val size = next()
                    if (size < 0 || size > bytes.size - at) break
                    blocks.getOrPut(field) { mutableListOf() } += bytes.copyOfRange(at, at + size.toInt())
                    at += size.toInt()
                }
                5 -> {
                    if (bytes.size - at < 4) break
                    numbers[field] = fixed(4)
                }
                else -> break
            }
        }
    }

    companion object {
        /** A number field to write; nothing for 0, as protobuf does. */
        fun number(field: Int, value: Long): ByteArray =
            if (value == 0L) ByteArray(0) else AimbCamera.varint((field shl 3).toLong()) + AimbCamera.varint(value)

        fun text(field: Int, value: String): ByteArray {
            val bytes = value.encodeToByteArray()
            return AimbCamera.varint((field shl 3 or 2).toLong()) + AimbCamera.varint(bytes.size.toLong()) + bytes
        }
    }
}
