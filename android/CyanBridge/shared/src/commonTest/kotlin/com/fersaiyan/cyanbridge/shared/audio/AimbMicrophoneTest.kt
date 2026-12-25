package com.fersaiyan.cyanbridge.shared.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class AimbMicrophoneTest {
    private var now = 0L
    private var released = 0
    private val glasses = AimbMicrophone({ now }) { released++ }
    private val heard = mutableListOf<ByteArray>()

    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val on = hex("435302000300200a000012000801120c080010807d1801201428807d1802")
    private val off = hex("4353020003002a0a00000600080218022002")

    private fun sound(index: Int, fill: Int): ByteArray {
        val number = if (index < 128) byteArrayOf(index.toByte()) else byteArrayOf((index % 128 + 128).toByte(), (index / 128).toByte())
        val payload = byteArrayOf(8) + number + hex("12a001") + ByteArray(160) { fill.toByte() }
        return hex("435302000301220a0000") + byteArrayOf(payload.size.toByte(), 0) + payload
    }

    @Test
    fun aPressKeepsItsSoundForTheQuestion() = runTest {
        assertFalse(glasses.isAvailable)
        assertEquals(AimbMicrophone.Signal.PRESSED, glasses.heard(on))
        assertTrue(glasses.isAvailable)
        assertEquals(AimbMicrophone.Signal.SOUND, glasses.heard(sound(0, 1)))
        glasses.heard(sound(200, 2))
        assertTrue(glasses.startBleMicrophone { heard += it })
        glasses.heard(sound(201, 3))
        assertEquals(listOf(1, 2, 3), heard.map { it[0].toInt() })
        assertTrue(heard.all { it.size == 160 })
        assertTrue(glasses.startBleMicrophone { heard += it })
        assertEquals(3, heard.size)
        assertEquals(AimbMicrophone.Signal.ENDED, glasses.heard(off))
        glasses.stopBleMicrophone()
        assertFalse(glasses.isAvailable)
        assertFalse(glasses.startBleMicrophone { })
        assertEquals(0, released) // They had ended it themselves.
        glasses.heard(on)
        glasses.startBleMicrophone { }
        glasses.stopBleMicrophone()
        assertEquals(1, released)
    }

    @Test
    fun theEndOfAnOldQuestionLeavesANewPressAlone() = runTest {
        glasses.heard(on)
        glasses.startBleMicrophone { heard += it }
        glasses.heard(on)
        glasses.heard(sound(0, 7))
        glasses.stopBleMicrophone()
        assertTrue(glasses.isAvailable)
        assertTrue(heard.isEmpty())
        glasses.startBleMicrophone { heard += it }
        assertEquals(7, heard.single()[0].toInt())
    }

    @Test
    fun aMessageInPartsIsPutTogetherAndHousekeepingIsNoPress() = runTest {
        assertEquals(AimbMicrophone.Signal.HOUSEKEEPING, glasses.heard(hex("4353020000071d0a0000030008d301")))
        assertFalse(glasses.isAvailable)
        assertEquals(AimbMicrophone.Signal.UNKNOWN, glasses.heard(byteArrayOf(1, 2, 3)))
        glasses.heard(on)
        val whole = sound(0, 5)
        glasses.heard(whole.copyOfRange(0, 100))
        glasses.heard(whole.copyOfRange(100, whole.size))
        glasses.startBleMicrophone { heard += it }
        assertEquals(160, heard.single().size)
        now = 30_000
        assertFalse(glasses.isAvailable)
    }

    @Test
    fun anExpectedMicrophoneOpensWithoutAPress() = runTest {
        glasses.heard(sound(0, 9))
        assertFalse(glasses.isAvailable)
        glasses.expect(true)
        assertEquals(AimbMicrophone.Signal.SOUND, glasses.heard(sound(1, 4)))
        assertTrue(glasses.isAvailable)
        glasses.startBleMicrophone { heard += it }
        assertEquals(4, heard.single()[0].toInt())
        glasses.stopBleMicrophone()
        glasses.heard(sound(2, 5))
        assertFalse(glasses.isAvailable)

        val next = hex("435302000300200a000004000801" + "1804")
        assertEquals(AimbMicrophone.Signal.REOPENED, glasses.heard(next))
        glasses.expect(true)
        assertFalse(glasses.isAvailable)
        assertEquals(AimbMicrophone.Signal.PRESSED, glasses.heard(on))
        assertEquals(AimbMicrophone.Signal.UNKNOWN, glasses.heard(hex("435302000300200a000004000807" + "1803")))
        assertEquals(AimbMicrophone.Signal.ENDED, glasses.heard(hex("435302000300760100000600080218022002")))
        assertEquals(2, glasses.endReason)
    }
}
