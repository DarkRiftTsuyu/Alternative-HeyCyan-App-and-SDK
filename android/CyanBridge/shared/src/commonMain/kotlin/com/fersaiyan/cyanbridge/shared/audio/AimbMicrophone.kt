package com.fersaiyan.cyanbridge.shared.audio

import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis

/**
 * The AI button and microphone of AIMB glasses (AIMB-G9, 2026-12-25). A press makes them stream their microphone on
 * characteristic C5A2 without being asked. A question that ends before they stop by themselves tells them so ([release]),
 * or the next press would only end this one.
 *
 * A message is "CS", 02 (their own) or 01 (an answer), 00, group, type, a 32-bit counter, the payload's length (little endian) and the payload:
 * group 3 type 0 is the microphone's state (08 01 on, 08 02 off, 08 04 and 08 07 on because the app asked), group 3 type 1 is sound (08 index, 12 length, then
 * 40-byte Opus packets of 20 ms, 16 kHz mono); group 0 is housekeeping, several times a minute.
 *
 * The sound of a press is kept from its first packet, so words said before the app listens are not lost. Main thread only.
 */
class AimbMicrophone(
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
    /** Messages of the camera come in between; true when it took one. */
    private val camera: AimbCamera? = null,
    private val release: () -> Unit = {},
) : PacketMicrophone {
    /** [REOPENED]: it opened without a press, after [expect] or for the next question of a conversation. */
    enum class Signal { PRESSED, REOPENED, ENDED, SOUND, CAMERA, HOUSEKEEPING, UNKNOWN }

    private var partial = ByteArray(0)
    private val kept = ArrayList<ByteArray>()
    private var sink: ((ByteArray) -> Unit)? = null
    private var press = 0
    private var takenPress = 0
    private var open = false
    private var streaming = false
    private var pressedAt = 0L
    private var expected = false

    /** Why the glasses ended it the last time: 2 is a second press, 3 and 4 are silence; 0 when they did not say. */
    var endReason = 0
        private set

    /** The app asks for the microphone now ([yes]), so sound without a press is a question too. */
    fun expect(yes: Boolean) {
        expected = yes
        if (yes) open = false
    }

    private fun opened() {
        press++
        open = true
        streaming = true
        pressedAt = clock()
        soundMessages = 0
        kept.clear()
        sink = null
        expected = false
    }

    /** Sound messages of the last press. */
    var soundMessages = 0
        private set

    /** A press whose sound no question has used up yet. */
    override val isAvailable: Boolean get() = open && clock() - pressedAt < PRESS_LIFETIME_MS

    /** One Bluetooth notification; the last signal in it. */
    fun heard(bytes: ByteArray): Signal {
        partial = if (startsMessage(bytes)) bytes else if (partial.isEmpty()) return Signal.UNKNOWN else partial + bytes
        var last = Signal.SOUND // A message still in parts is a long one: sound or a picture.
        while (partial.size >= HEADER) {
            val end = HEADER + u8(partial, 10) + (u8(partial, 11) shl 8)
            if (partial.size < end) break
            val payload = partial.copyOfRange(HEADER, end)
            val number = (0..3).fold(0L) { all, i -> all or (u8(partial, 6 + i).toLong() shl (8 * i)) }
            last = when {
                camera?.heard(u8(partial, 2), u8(partial, 4), u8(partial, 5), number, payload) == true -> Signal.CAMERA
                u8(partial, 2) != 2 -> Signal.UNKNOWN
                else -> message(u8(partial, 4), u8(partial, 5), payload)
            }
            partial = partial.copyOfRange(end, partial.size)
            if (partial.isNotEmpty() && !startsMessage(partial)) partial = ByteArray(0)
        }
        return last
    }

    private fun message(group: Int, type: Int, payload: ByteArray): Signal {
        if (group == 0) return Signal.HOUSEKEEPING
        if (group != 3 || payload.size < 2 || u8(payload, 0) != 0x08) return Signal.UNKNOWN
        if (type == 0) {
            val fields = AimbFields(payload)
            return when (u8(payload, 1)) {
                1 -> {
                    // The user's own press (trigger 2) wins from an expected opening.
                    val byItself = fields.number(3) == NEXT_QUESTION || (expected && fields.number(3) != BUTTON)
                    opened()
                    if (byItself) Signal.REOPENED else Signal.PRESSED
                }
                4, 7 -> {
                    if (!expected) return Signal.UNKNOWN
                    opened()
                    Signal.REOPENED
                }
                0, 2, 6, 9 -> {
                    streaming = false
                    endReason = (fields.number(4) ?: 0L).toInt()
                    Signal.ENDED
                }
                else -> Signal.UNKNOWN
            }
        }
        if (type != 1) return Signal.UNKNOWN
        val packets = sound(payload) ?: return Signal.SOUND
        if (!open && expected) opened()
        if (!open) return Signal.SOUND
        soundMessages++
        val listener = sink
        if (listener != null) listener(packets) else if (kept.size < MAX_KEPT) kept += packets
        return Signal.SOUND
    }

    private fun sound(payload: ByteArray): ByteArray? {
        var at = skipNumber(payload, 1)
        if (at >= payload.size || u8(payload, at) != 0x12) return null
        at = skipNumber(payload, at + 1)
        return if (at < payload.size) payload.copyOfRange(at, payload.size) else null
    }

    /** The index after the variable-length number at [from]. */
    private fun skipNumber(bytes: ByteArray, from: Int): Int {
        var at = from
        while (at < bytes.size && u8(bytes, at) >= 0x80) at++
        return at + 1
    }

    private fun startsMessage(bytes: ByteArray) =
        bytes.size >= HEADER && u8(bytes, 0) == 0x43 && u8(bytes, 1) == 0x53 && u8(bytes, 2) in 1..2 && u8(bytes, 3) == 0

    private fun u8(bytes: ByteArray, at: Int) = bytes[at].toInt() and 0xFF

    /** The kept sound first, then the rest as it comes. Asked again while it is open, nothing is repeated. */
    override suspend fun startBleMicrophone(onPacket: (ByteArray) -> Unit): Boolean {
        if (!isAvailable) return false
        if (takenPress == press) return true
        takenPress = press
        sink = onPacket
        val earlier = kept.toList()
        kept.clear()
        earlier.forEach(onPacket)
        return true
    }

    /** Ends the press that was listened to; a newer one, not listened to yet, stays. */
    override suspend fun stopBleMicrophone() {
        if (takenPress != press) return
        open = false
        if (streaming) release()
        streaming = false
        sink = null
        kept.clear()
    }

    private companion object {
        const val HEADER = 12
        /** What opened it. */
        const val BUTTON = 2L
        const val NEXT_QUESTION = 4L
        const val PRESS_LIFETIME_MS = 20_000L
        /** 20 s of 80 ms messages. */
        const val MAX_KEPT = 250
    }
}
