package com.fersaiyan.cyanbridge.shared.audio

import kotlinx.coroutines.delay

/**
 * The files of AIMB glasses over Bluetooth (group 5): the list (type 0), open (1), read a part (2) and close (4), nothing
 * else. Their upload and delete are left out for good, so nothing here can change what is on the glasses. Glasses without
 * this feature refuse the list ([problem]). [ask] writes one of those requests and waits for its answer. Main thread only.
 */
class AimbFiles(private val ask: suspend (type: Int, payload: ByteArray) -> ByteArray?) {
    data class File(val name: String, val size: Long, val type: Int)

    /** Why the last call failed (for the log). */
    var problem: String? = null
        private set

    /** The newest files of [type] ([PICTURES]), newest first, or null when the glasses gave no list. */
    suspend fun list(type: Int, most: Int = 32): List<File>? {
        problem = null
        val answer = ask(0, AimbFields.number(1, 1) + AimbFields.number(2, type.toLong()) + AimbFields.number(4, most.coerceIn(1, 32).toLong()))
        if (answer == null || answer.size == 1) return fail("no list" + status(answer))
        return AimbFields(answer).all(3).map(::AimbFields).map { File(it.text(1), it.number(2) ?: 0L, (it.number(4) ?: 0L).toInt()) }
            .filter { it.name.isNotBlank() }
    }

    /**
     * The whole file, or null. While [paused] (someone is asking something) the file is closed, and goes on where it
     * was afterwards.
     */
    suspend fun fetch(name: String, paused: () -> Boolean = { false }): ByteArray? {
        problem = null
        var data = ByteArray(0)
        var have = 0
        var tries = 0
        while (tries < TRIES) {
            while (paused()) delay(250)
            val opened = ask(1, AimbFields.text(1, name) + AimbFields.number(4, have.toLong()))
            if (opened == null || opened.size == 1) {
                problem = "not opened" + status(opened)
                tries++
                delay(PAUSE_MS)
                continue
            }
            val info = AimbFields(opened)
            val size = info.number(2) ?: 0L
            if (size !in 1..MAX_BYTES) {
                ask(4, ByteArray(0))
                return fail("$size bytes")
            }
            if (data.size.toLong() != size) {
                data = ByteArray(size.toInt())
                if (have > 0) {
                    // Another file than before: from its start.
                    have = 0
                    ask(4, ByteArray(0))
                    tries++
                    continue
                }
            }
            val part = (info.number(4) ?: 0L).coerceIn(512L, 4_096L).toInt()
            var broken = false
            while (have < data.size && !broken && !paused()) {
                val wanted = minOf(part, data.size - have)
                val piece = ask(2, AimbFields.number(1, have.toLong()) + AimbFields.number(2, wanted.toLong()))?.takeIf { it.size > 1 }?.let(::AimbFields)
                val bytes = piece?.bytes(2)
                if (bytes == null || bytes.isEmpty() || bytes.size > wanted || (piece.number(1) ?: 0L) != have.toLong()) {
                    broken = true
                } else {
                    bytes.copyInto(data, have)
                    have += bytes.size
                }
            }
            ask(4, ByteArray(0))
            if (have == data.size) {
                val crc = info.number(3) ?: 0L
                if (crc == 0L || crc == AimbCamera.crc32(data)) return data
                problem = "damaged on the way"
                have = 0
                tries++
            } else if (broken) {
                problem = "stopped at $have of ${data.size} bytes"
                tries++
                delay(PAUSE_MS)
            }
        }
        return null
    }

    private fun status(answer: ByteArray?) = if (answer == null) ": no answer" else ": status ${answer[0].toInt() and 0xFF}"

    private fun <T> fail(why: String): T? {
        problem = why
        return null
    }

    companion object {
        const val PICTURES = 2
        private const val TRIES = 4
        private const val PAUSE_MS = 800L
        private const val MAX_BYTES = 15_000_000L
    }
}
