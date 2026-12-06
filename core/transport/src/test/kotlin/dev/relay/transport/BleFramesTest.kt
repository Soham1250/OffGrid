package dev.relay.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BleFramesTest {
    @Test
    fun roundTripsLongUtf8AtDefaultAndNegotiatedMtu() {
        val text = ("a".repeat(15) + "🌍 café ").repeat(80).encodeToByteArray()
        for (mtu in listOf(23, 247, 517)) {
            val limit = BleFrames.attributeLimit(mtu)
            val packets = BleFrames.fragment(text, limit).toList()
            assertTrue(packets.size > 1)
            assertTrue(packets.all { it.size <= limit })
            val receiver = BleFrames.Reassembler()
            packets.dropLast(1).forEachIndexed { index, packet ->
                assertEquals(BleFrames.Result.Pending, receiver.accept(packet, limit, index.toLong()))
            }
            val result = receiver.accept(packets.last(), limit, packets.size.toLong())
            assertArrayEquals(text, (result as BleFrames.Result.Complete).frame)
        }
    }

    @Test
    fun rejectsMissingSequenceAndAcceptsNextFrame() {
        val receiver = BleFrames.Reassembler()
        val packets = BleFrames.fragment(ByteArray(48), 20).toList()
        assertEquals(BleFrames.Result.Pending, receiver.accept(packets[0], 20, 0))
        assertEquals(BleFrames.Result.Invalid, receiver.accept(packets[2], 20, 1))
        val result = receiver.accept(byteArrayOf(0, 0, 1, 0, 42), 20, 2)
        assertArrayEquals(byteArrayOf(42), (result as BleFrames.Result.Complete).frame)
    }

    @Test
    fun rejectsMalformedAndOversizedPackets() {
        val receiver = BleFrames.Reassembler()
        for (packet in listOf(
            byteArrayOf(),
            byteArrayOf(0, 0, 0, 0, 42),
            byteArrayOf(0, 0, 1, 16, 42),
            byteArrayOf(0, 0, 1, 0, 42, 43),
            ByteArray(21),
        )) {
            assertEquals(BleFrames.Result.Invalid, receiver.accept(packet, 20, 0))
        }
    }

    @Test
    fun expiresAnIncompleteFrame() {
        val receiver = BleFrames.Reassembler()
        val packets = BleFrames.fragment(ByteArray(20), 20).toList()
        assertEquals(BleFrames.Result.Pending, receiver.accept(packets[0], 20, 0))
        assertEquals(BleFrames.Result.Invalid, receiver.accept(packets[1], 20, 10_000))
    }

    @Test
    fun recognizesSessionEndAndClearsPartialReassembly() {
        val receiver = BleFrames.Reassembler()
        val packets = BleFrames.fragment(ByteArray(20), 20).toList()
        assertEquals(BleFrames.Result.Pending, receiver.accept(packets[0], 20, 0))
        assertEquals(BleFrames.Result.EndOfSession, receiver.accept(BleFrames.endSession(), 20, 1))
        assertEquals(BleFrames.Result.Invalid, receiver.accept(packets[1], 20, 2))
    }
}
