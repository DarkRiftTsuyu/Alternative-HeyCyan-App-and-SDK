package com.fersaiyan.cyanbridge.shared.audio

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AimbCameraTest {
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(498) { it.toByte() }
    private val pieces = jpeg.toList().chunked(200).map { it.toByteArray() }

    /** Glasses that answer like the real ones; [lost] pieces only arrive when asked for again. */
    private inner class Glasses(scope: TestScope, val status: List<Int> = listOf(0), val lost: Set<Int> = emptySet(), val numbered: Boolean = true) {
        val written = mutableListOf<ByteArray>()
        var asked = 0
        val camera: AimbCamera = AimbCamera({ scope.currentTime }) { written += it; true }
        val ears = AimbMicrophone({ scope.currentTime }, camera)
        private var answered = 0

        fun hear(kind: Int, group: Int, type: Int, number: Int, payload: ByteArray) {
            val message = byteArrayOf(0x43, 0x53, kind.toByte(), 0, group.toByte(), type.toByte(), number.toByte(), 0, 0, 0, payload.size.toByte(), (payload.size shr 8).toByte()) + payload
            message.toList().chunked(180).forEach { assertTrue(ears.heard(it.toByteArray()) in setOf(AimbMicrophone.Signal.CAMERA, AimbMicrophone.Signal.SOUND)) }
        }

        fun piece(index: Int) = hear(2, 3, 5, 9, (if (index == 0) ByteArray(0) else byteArrayOf(8, index.toByte())) + 0x12 + AimbCamera.varint(pieces[index].size.toLong()) + pieces[index])

        fun work(crc: Long = AimbCamera.crc32(jpeg)) {
            while (answered < written.size) {
                val request = written[answered++]
                val number = request[6].toInt()
                when (request[4].toInt() to request[5].toInt()) {
                    3 to 3 -> hear(1, 3, 3, number, byteArrayOf(0))
                    1 to 10 -> {
                        assertContentEquals(byteArrayOf(8, 1), request.copyOfRange(12, 14))
                        val now = status[asked++.coerceAtMost(status.lastIndex)]
                        hear(1, 1, 10, number, byteArrayOf(now.toByte()))
                        if (now != 0) continue
                        if (numbered) hear(2, 3, 4, 8, byteArrayOf(8, 0, 0x10, 2, 0x18, 7, 0x28) + AimbCamera.varint(500) + byteArrayOf(0x48, 3))
                        pieces.indices.filter { it !in lost }.forEach(::piece)
                        hear(2, 3, 6, 10, byteArrayOf(8, 2, 0x10) + AimbCamera.varint(crc))
                    }
                    3 to 4 -> if (request[13].toInt() == 2) request.drop(18).forEach { piece(it.toInt()) }
                }
            }
        }
    }

    private suspend fun TestScope.photo(glasses: Glasses, crc: Long = AimbCamera.crc32(jpeg)): ByteArray? {
        val photo = async { glasses.camera.takePhoto() }
        repeat(1_000) { if (!photo.isCompleted) { advanceTimeBy(50); glasses.work(crc) } }
        return photo.await()
    }

    @Test
    fun aPictureInPiecesIsPutTogetherAndConfirmed() = runTest {
        val glasses = Glasses(this)
        assertContentEquals(jpeg, photo(glasses))
        assertNull(glasses.camera.problem)
        assertContentEquals(byteArrayOf(8, 3, 0x18, 7), glasses.written.last().drop(12).toByteArray())
        assertEquals(3, glasses.written.size)
    }

    @Test
    fun lostPiecesAreAskedForAgain() = runTest {
        val glasses = Glasses(this, lost = setOf(0, 2))
        assertContentEquals(jpeg, photo(glasses))
        assertContentEquals(byteArrayOf(8, 2, 0x18, 7, 0x52, 2, 0, 2), glasses.written[2].drop(12).toByteArray())
    }

    @Test
    fun olderGlassesSendNoAnnouncementAndGetNoConfirmation() = runTest {
        val glasses = Glasses(this, numbered = false)
        assertContentEquals(jpeg, photo(glasses))
        assertEquals(2, glasses.written.size)
    }

    @Test
    fun busyGlassesAreAskedAgainAndARefusalIsExplained() = runTest {
        assertNotNull(photo(Glasses(this, status = listOf(9, 0))))
        val refusing = Glasses(this, status = listOf(8))
        assertNull(photo(refusing))
        assertEquals("the glasses refused (status 8)", refusing.camera.problem)
        assertEquals(1, refusing.asked)
    }

    @Test
    fun aDamagedOrMissingPictureIsNotUsed() = runTest {
        val glasses = Glasses(this)
        assertNull(photo(glasses, crc = 1))
        assertTrue(glasses.camera.problem!!.startsWith("damaged"))
        val silent = AimbCamera({ currentTime }) { true }
        assertNull(silent.takePhoto())
        assertEquals("no picture within 8 s", silent.problem)
    }

    @Test
    fun theChecksumIsTheUsualOne() = assertEquals(0xCBF43926L, AimbCamera.crc32("123456789".encodeToByteArray()))
}
