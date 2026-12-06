package dev.relay.transport

import dev.relay.transport.Transport.SendResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FakeTransportTest {
    @Test
    fun exchangesFramesInBothDirectionsAndPreservesOrder() = runBlocking {
        withTimeout(5_000) {
            val (first, second) = FakeTransport.pair()
            assertEquals(SendResult.ACCEPTED, first.send(byteArrayOf(1)))
            assertEquals(SendResult.ACCEPTED, first.send(byteArrayOf(2)))
            assertEquals(SendResult.ACCEPTED, second.send(byteArrayOf(3)))
            assertArrayEquals(byteArrayOf(1), second.receive())
            assertArrayEquals(byteArrayOf(2), second.receive())
            assertArrayEquals(byteArrayOf(3), first.receive())
        }
    }

    @Test
    fun copiesFramesAndRejectsSendsWhenMailboxIsFull() = runBlocking {
        withTimeout(5_000) {
            val (first, second) = FakeTransport.pair(queueCapacity = 1)
            val frame = byteArrayOf(4)
            assertEquals(SendResult.ACCEPTED, first.send(frame))
            frame[0] = 5
            assertEquals(SendResult.QUEUE_FULL, first.send(frame))
            assertArrayEquals(byteArrayOf(4), second.receive())
            assertEquals(SendResult.ACCEPTED, first.send(frame))
            assertArrayEquals(byteArrayOf(5), second.receive())
        }
    }

    @Test
    fun enforcesFrameSizeBounds() {
        val (first, _) = FakeTransport.pair()
        assertEquals(SendResult.INVALID_SIZE, first.send(ByteArray(0)))
        assertEquals(SendResult.INVALID_SIZE, first.send(ByteArray(Transport.MAX_FRAME_BYTES + 1)))
        assertEquals(SendResult.ACCEPTED, first.send(ByteArray(Transport.MAX_FRAME_BYTES)))
    }

    @Test
    fun closeDrainsQueuedFramesAndEndsBothDirections() = runBlocking {
        withTimeout(5_000) {
            val (first, second) = FakeTransport.pair()
            assertEquals(SendResult.ACCEPTED, first.send(byteArrayOf(6)))
            second.close()
            first.close()
            assertEquals(SendResult.CLOSED, first.send(byteArrayOf(7)))
            assertEquals(SendResult.CLOSED, second.send(byteArrayOf(8)))
            assertArrayEquals(byteArrayOf(6), second.receive())
            assertNull(second.receive())
            assertNull(first.receive())
        }
    }
}
