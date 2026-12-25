package com.fersaiyan.cyanbridge.shared.audio

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class AimbFilesTest {
    private val photo = ByteArray(10_000) { (it * 7).toByte() }
    private val asked = mutableListOf<Int>()
    private var failReads = 0
    private var crc = AimbCamera.crc32(photo)

    private fun block(field: Int, bytes: ByteArray) = AimbCamera.varint((field shl 3 or 2).toLong()) + AimbCamera.varint(bytes.size.toLong()) + bytes

    private val files = AimbFiles { type, payload ->
        asked += type
        val request = AimbFields(payload)
        when (type) {
            0 -> AimbFields.number(1, 2) + listOf("b.jpg", "a.jpg").fold(ByteArray(0)) { all, name ->
                all + block(3, AimbFields.text(1, name) + AimbFields.number(2, 10_000) + AimbFields.number(4, 2))
            }
            1 -> if (request.text(1) != "b.jpg") byteArrayOf(5) else
                AimbFields.number(1, request.number(4) ?: 0L) + AimbFields.number(2, 10_000) + AimbFields.number(3, crc) + AimbFields.number(4, 16_384)
            2 -> if (failReads-- == 1) null else {
                val from = (request.number(1) ?: 0L).toInt()
                AimbFields.number(1, from.toLong()) + block(2, photo.copyOfRange(from, from + (request.number(2) ?: 0L).toInt()))
            }
            else -> ByteArray(0)
        }
    }

    @Test
    fun aPictureIsListedAndReadInParts() = runTest {
        assertEquals(listOf("b.jpg", "a.jpg"), assertNotNull(files.list(AimbFiles.PICTURES)).map { it.name })
        assertContentEquals(photo, files.fetch("b.jpg"))
        assertEquals(listOf(0, 1, 2, 2, 2, 4), asked)
    }

    @Test
    fun aBrokenReadGoesOnWhereItWasAndAQuestionComesFirst() = runTest {
        failReads = 2
        var pauses = 3
        assertContentEquals(photo, files.fetch("b.jpg") { pauses-- == 1 })
        assertTrue(asked.count { it == 2 } <= 5)
        assertEquals(asked.count { it == 1 }, asked.count { it == 4 })
    }

    @Test
    fun refusalsAndDamageGiveNothing() = runTest {
        assertNull(files.fetch("a.jpg"))
        assertEquals("not opened: status 5", files.problem)
        crc = 1
        assertNull(files.fetch("b.jpg"))
        assertEquals("damaged on the way", files.problem)
        assertTrue(asked.all { it in setOf(0, 1, 2, 4) })
        assertNull(AimbFiles { _, _ -> byteArrayOf(3) }.list(AimbFiles.PICTURES))
    }

    @Test
    fun theChecksumIsTheUsualOne() = assertEquals(0xCBF43926L, AimbCamera.crc32("123456789".encodeToByteArray()))
}
