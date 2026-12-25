package com.fersaiyan.cyanbridge.shared.audio

import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.delay

/**
 * The camera of AIMB glasses (AIMB-G9, 2026-12-25). Asked for an AI photo, they send the JPEG over Bluetooth on C5A2 in
 * numbered pieces: group 3 type 4 announces it (or takes it back), type 5 is a piece, type 6 the end with its CRC-32.
 *
 * For a photo four requests are written (characteristic C5A1): leave the AI voice mode, take an AI photo, send these pieces
 * again, picture received; the user's server may add those of [AimbPlan.mayWrite], and [AimbFiles] reads files. Main thread only.
 */
class AimbCamera(
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
    private val write: (ByteArray) -> Boolean,
) {
    private class Picture(val id: Long, val size: Long, val pieces: Int) {
        val parts = HashMap<Int, ByteArray>()
        var last = -1
        var crc: Long? = null
        var changedAt = 0L
        /** Newer glasses number the transfer; they wait for "received" and can send pieces again. */
        val numbered = id != 0L && size > 0 && pieces > 0

        fun missing(): List<Int> = (0 until if (pieces > 0) pieces else last + 1).filter { it !in parts }
    }

    private var sequence = 0
    private val replies = HashMap<Long, ByteArray>()
    private var picture: Picture? = null
    private var waiting = false
    private var finished: ByteArray? = null
    private var cancelled = false

    /** What the server says about the photo. */
    var plan = AimbPlan()

    /** Why the last photo failed, without anything of the picture (for the log); null when it did not. */
    var problem: String? = null
        private set

    /** One message of the glasses; true when it was the camera's or an answer to a request. */
    fun heard(kind: Int, group: Int, type: Int, number: Long, payload: ByteArray): Boolean {
        if (kind == REPLY) {
            if (replies.size > 50) replies.clear()
            replies[number] = payload
            return true
        }
        if (group != 3 || type !in 4..6) return false
        // A picture nobody asked for is not kept.
        if (!waiting) return true
        val fields = AimbFields(payload)
        when (type) {
            4 -> {
                val action = fields.number(1) ?: 0L
                if (action == 0L) {
                    val pieces = (fields.number(9) ?: 0L).coerceIn(0L, MAX_PIECES).toInt()
                    picture = Picture(fields.number(3) ?: 0L, fields.number(5) ?: 0L, pieces).also { it.changedAt = clock() }
                } else if (action == 1L) {
                    cancelled = true
                    picture = null
                }
            }
            5 -> {
                val index = (fields.number(1) ?: 0L).toInt()
                val data = fields.bytes(2)
                // The first glasses announce nothing and start with piece 0.
                val into = picture ?: Picture(0L, 0L, 0).also { picture = it }
                if (data != null && index in 0 until MAX_PIECES.toInt() && index !in into.parts) {
                    into.parts[index] = data
                    into.changedAt = clock()
                }
            }
            6 -> picture?.let {
                it.last = (fields.number(1) ?: 0L).coerceIn(0L, MAX_PIECES - 1).toInt()
                it.crc = fields.number(2)
                it.changedAt = clock()
            }
        }
        finish()
        return true
    }

    private fun finish() {
        val done = picture ?: return
        if (done.last < 0 || done.missing().isNotEmpty()) return
        val end = if (done.pieces > 0) done.pieces else done.last + 1
        val whole = ByteArray((0 until end).sumOf { done.parts.getValue(it).size })
        var at = 0
        for (index in 0 until end) {
            val part = done.parts.getValue(index)
            part.copyInto(whole, at)
            at += part.size
        }
        picture = null
        when {
            done.size > 0 && done.size != whole.size.toLong() -> problem = "${whole.size} of ${done.size} bytes"
            done.crc != null && done.crc != crc32(whole) -> problem = "damaged on the way (${whole.size} bytes)"
            whole.size < 4 || whole[0] != 0xFF.toByte() || whole[1] != 0xD8.toByte() -> problem = "not a JPEG (${whole.size} bytes)"
            else -> {
                if (done.numbered) request(3, 4, byteArrayOf(0x08, 0x03, 0x18) + varint(done.id))
                finished = whole
            }
        }
    }

    /** Ends the glasses' AI voice mode: the next press starts a new question, and the camera is free. */
    fun leaveVoiceMode() = request(3, 3, ByteArray(0))

    /** A request of the server's plan; false when it is not allowed or could not be written. */
    fun send(group: Int, type: Int, payload: ByteArray): Boolean =
        AimbPlan.mayWrite(group, type) && payload.size <= 100 && request(group, type, payload) != null

    /** The same, with the glasses' whole answer; null when there was none. */
    suspend fun query(group: Int, type: Int, payload: ByteArray): ByteArray? =
        if (AimbPlan.mayWrite(group, type) && payload.size <= 100) replyTo(request(group, type, payload), ANSWER_MS) else null

    /** The files on the glasses, only to read them. */
    val files = AimbFiles { type, payload ->
        if (type in FILE_REQUESTS && payload.size <= 200) replyTo(request(5, type, payload), FILE_ANSWER_MS) else null
    }

    /** One new photo, or null ([problem] says why). */
    suspend fun takePhoto(): ByteArray? {
        problem = null
        finished = null
        picture = null
        cancelled = false
        waiting = true
        try {
            // They refuse the camera while their microphone is on.
            if (plan.leaveVoiceFirst) answerTo(leaveVoiceMode())
            val order = AimbPlan.hex(plan.photoRequest) ?: return fail("the server's photo request is not hex")
            for (attempt in 1..TRIES) {
                val asked = request(1, 10, order) ?: return fail("the request could not be sent")
                val status = answerTo(asked)
                if (status == null || status == 0) break
                if (status !in BUSY || attempt == TRIES) return fail("the glasses refused (status $status)")
                delay(BUSY_PAUSE_MS)
            }
            val started = clock()
            var again = 0
            while (true) {
                finished?.let { return it }
                if (problem != null) return null
                if (cancelled) return fail("the glasses cancelled it")
                val now = clock()
                val coming = picture
                if (coming == null) {
                    if (now - started > plan.photoWaitMs) return fail("no picture within ${plan.photoWaitMs / 1000} s")
                } else if (now - coming.changedAt > QUIET_MS) {
                    val missing = coming.missing()
                    if (coming.numbered && missing.isNotEmpty() && again < 2) {
                        again++
                        coming.changedAt = now
                        missing.chunked(64).forEach { part ->
                            val list = part.fold(ByteArray(0)) { all, index -> all + varint(index.toLong()) }
                            request(3, 4, byteArrayOf(0x08, 0x02, 0x18) + varint(coming.id) + 0x52 + varint(list.size.toLong()) + list)
                        }
                    } else if (now - coming.changedAt > GIVE_UP_MS) {
                        return fail("it stopped after ${coming.parts.size} of ${if (coming.pieces > 0) coming.pieces else coming.last + 1} pieces")
                    }
                }
                if (now - started > WHOLE_MS) return fail("not complete within ${WHOLE_MS / 1000} s")
                delay(50)
            }
        } finally {
            waiting = false
            picture = null
            finished = null
        }
    }

    private fun fail(why: String): ByteArray? {
        problem = why
        return null
    }

    /** The status an answer starts with; 0 is yes. */
    private suspend fun answerTo(number: Long?): Int? = replyTo(number, ANSWER_MS)?.let { if (it.isEmpty()) 0 else it[0].toInt() and 0xFF }

    private suspend fun replyTo(number: Long?, waitMs: Long): ByteArray? {
        if (number == null) return null
        var waited = 0L
        while (waited < waitMs) {
            replies.remove(number)?.let { return it }
            delay(10)
            waited += 10
        }
        return null
    }

    /** The request's number, or null when it could not be written. */
    private fun request(group: Int, type: Int, payload: ByteArray): Long? {
        sequence++
        val head = byteArrayOf(
            0x43, 0x53, 0, 0, group.toByte(), type.toByte(),
            sequence.toByte(), (sequence shr 8).toByte(), (sequence shr 16).toByte(), (sequence shr 24).toByte(),
            payload.size.toByte(), (payload.size shr 8).toByte(),
        )
        return if (write(head + payload)) sequence.toLong() else null
    }

    companion object {
        const val REPLY = 1
        private const val MAX_PIECES = 65_536L
        private const val TRIES = 4
        /** Another task, not ready, busy. */
        internal val BUSY = setOf(9, 10, 13)
        private const val BUSY_PAUSE_MS = 700L
        private const val ANSWER_MS = 1_500L
        /** List, open, read, close. Not 3 (write) and 6 (delete). */
        private val FILE_REQUESTS = setOf(0, 1, 2, 4)
        private const val FILE_ANSWER_MS = 4_000L
        private const val QUIET_MS = 1_500L
        private const val GIVE_UP_MS = 5_000L
        private const val WHOLE_MS = 25_000L

        internal fun varint(value: Long): ByteArray {
            var rest = value
            var out = ByteArray(0)
            while (rest >= 0x80) {
                out += ((rest and 0x7F) or 0x80).toByte()
                rest = rest shr 7
            }
            return out + rest.toByte()
        }

        internal fun crc32(bytes: ByteArray): Long {
            var crc = -1
            for (byte in bytes) crc = (crc ushr 8) xor crcTable[(crc xor byte.toInt()) and 0xFF]
            return crc.inv().toLong() and 0xFFFFFFFFL
        }

        private val crcTable = IntArray(256) { start ->
            (1..8).fold(start) { value, _ -> if (value and 1 != 0) (value ushr 1) xor 0xEDB88320.toInt() else value ushr 1 }
        }
    }
}
