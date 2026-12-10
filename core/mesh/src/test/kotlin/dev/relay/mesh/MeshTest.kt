package dev.relay.mesh

import dev.relay.transport.FakeTransport
import dev.relay.transport.Transport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

private class MemoryStore : MeshStore, MeshRows {
    private val rows = linkedMapOf<UUID, Entry>()
    override fun <T> transaction(block: MeshRows.() -> T): T = synchronized(this) { block() }
    override fun prune(now: Long) { rows.values.removeAll { it.packet.expires <= now } }
    override fun count() = rows.size
    override fun get(id: UUID) = rows[id]
    override fun all() = rows.values.toList()
    override fun put(entry: Entry) { rows[entry.packet.id] = entry }
}

class MeshTest {
    private var now = 2 * DAY_MS
    private fun node(id: Long, store: MemoryStore = MemoryStore()) = MeshNode(id, store) { now }
    private val a = node(1)
    private val relayStore = MemoryStore()
    private val b = node(2, relayStore)
    private val c = node(3)

    // Opening exactly one edge models a physical encounter. All packet and inventory traffic
    // uses the production sync protocol over bounded duplex fake transports.
    private suspend fun encounter(
        left: MeshNode, right: MeshNode, dropAck: Boolean = false, beforeReply: (Frame) -> Unit = {},
    ) = coroutineScope {
        val (tx, rx) = FakeTransport.pair(queueCapacity = 2)
        val rightLink = object : Transport by rx {
            override fun send(frame: ByteArray): Transport.SendResult {
                val outgoing = MeshWire.decode(frame)
                beforeReply(outgoing)
                if (dropAck && outgoing is Frame.Data && outgoing.packet.kind == Kind.ACK) {
                    rx.close()
                    return Transport.SendResult.CLOSED
                }
                return rx.send(frame)
            }
        }
        try {
            withTimeout(3_000) {
                launch { MeshSync(right, rightLink, Dispatchers.Unconfined).round(false) }
                MeshSync(left, tx, Dispatchers.Unconfined).round(true)
            }
        } finally { tx.close() }
        Unit
    }

    @Test fun partitionRestartLostAckAndReversePath() = runBlocking {
        val id = a.enqueue(c.id)!!
        encounter(a, b)
        assertTrue(c.entries().isEmpty())
        val restarted = node(2, relayStore)
        assertEquals(1, restarted.entries().single().packet.hops)
        try { encounter(restarted, c, dropAck = true); fail("expected broken link") }
        catch (_: MeshProtocolException) { }
        assertEquals(2, c.entries().single { it.packet.id == id }.packet.hops)
        assertEquals(1, c.entries().count { it.packet.kind == Kind.ACK })
        assertFalse(a.entries().single().receipt)
        encounter(restarted, c)
        encounter(restarted, a)
        assertTrue(a.entries().single { it.packet.id == id }.receipt)
        assertEquals(2, a.entries().single { it.packet.kind == Kind.ACK }.packet.hops)
        assertEquals(2, c.entries().size)
    }

    @Test fun cycleDeduplicatesPacketsAndMultipleInventoryPagesReachDestination() = runBlocking {
        val d = node(4)
        repeat(PAGE + 2) { a.enqueue(d.id) }
        encounter(a, b)
        encounter(b, c)
        encounter(c, a)
        encounter(c, d)
        encounter(d, b)
        encounter(b, a)
        repeat(2) { encounter(a, b); encounter(b, c); encounter(c, d) }
        for (n in listOf(a, b, c, d)) {
            assertEquals(PAGE + 2, n.entries().count { it.packet.kind == Kind.PROBE })
        }
        assertEquals(PAGE + 2, d.entries().count { it.packet.kind == Kind.ACK })
        assertEquals(PAGE + 2, a.entries().count { it.receipt })
    }

    @Test fun expirySurvivesRestartAndReleasesCapacity() = runBlocking {
        val id = a.enqueue(c.id)!!
        encounter(a, b)
        val previous = b.entries().single().packet.copy(hops = 2)
        now += DAY_MS
        assertTrue(node(2, relayStore).entries().isEmpty())
        assertNull(a.prepare(b.id, id))
        assertFalse(c.accept(b.id, previous))
        repeat(450) { assertNotNull(a.enqueue(b.id)) }
        assertNull(a.enqueue(b.id))
        now += DAY_MS
        assertNotNull(a.enqueue(b.id))
    }

    @Test fun expiryDuringInventorySkipsEveryRequestedPacketOnABoundedLink() = runBlocking {
        repeat(PAGE) { a.enqueue(c.id) }
        var requested = 0
        encounter(a, b) { reply ->
            if (reply is Frame.Want && reply.ids.isNotEmpty()) {
                requested = reply.ids.size
                now += DAY_MS
            }
        }
        assertEquals(PAGE, requested)
        assertTrue(a.entries().isEmpty())
        assertTrue(b.entries().isEmpty())
    }

    @Test fun destinationAdmissionIsAtomicAndReceiptCapacityIsReserved() = runBlocking {
        repeat(225) { a.enqueue(c.id) }
        encounter(a, c)
        assertEquals(450, c.entries().size)
        assertEquals(225, c.entries().count { it.packet.kind == Kind.ACK })
        val refused = b.enqueue(c.id)!!
        encounter(b, c)
        assertEquals(450, c.entries().size)
        assertFalse(b.entries().single { it.packet.id == refused }.receipt)
        // A different relay offers return traffic from another encounter. Only ACKs
        // can consume the last 50 slots, and none may evict C's durable records.
        val ack = b.entries().first { it.packet.kind == Kind.ACK }.packet
        repeat(50) { assertTrue(c.accept(4, ack.copy(id = UUID.randomUUID(), source = 5, hops = 2))) }
        assertEquals(MAX_PACKETS, c.entries().size)
        assertFalse(c.accept(4, ack.copy(id = UUID.randomUUID(), source = 5, hops = 2)))
    }

    @Test fun malformedTimingHopsAndConflictingDuplicateAreRejected() {
        val outgoing = a.enqueue(c.id)!!
        val p = a.prepare(b.id, outgoing)!!
        for (bad in listOf(p.copy(hops = 0), p.copy(hops = 9), p.copy(limit = 0),
            p.copy(hops = 2), p.copy(source = 0), p.copy(destination = a.id),
            p.copy(limit = 1), p.copy(expires = now), p.copy(expires = now + DAY_MS + 1),
            p.copy(created = now + 300_001))) assertFalse(b.accept(a.id, bad))
        assertTrue(b.accept(a.id, p))
        assertTrue(b.accept(a.id, p))
        assertFalse(b.accept(a.id, p.copy(body = UUID.randomUUID())))
        assertEquals(1, b.entries().size)
    }

    @Test fun lastHopIsReservedForDestination() {
        val id = a.enqueue(c.id)!!
        val p = a.prepare(b.id, id)!!.copy(limit = 2)
        assertTrue(b.accept(a.id, p))
        assertTrue(b.inventory(4).isEmpty())
        assertTrue(c.accept(b.id, b.prepare(c.id, id)!!))
        assertEquals(2, c.entries().single { it.packet.kind == Kind.PROBE }.packet.hops)
    }

    @Test fun forwardingAttemptsAndFanoutAreBoundedAcrossRestarts() {
        val id = a.enqueue(c.id)!!
        assertTrue(b.accept(a.id, a.prepare(b.id, id)!!))
        repeat(MAX_TRIES) { assertNotNull(node(2, relayStore).prepare(4, id)) }
        assertNull(node(2, relayStore).prepare(4, id))
        for (peer in 5L..100L) b.prepare(peer, id)
        assertEquals(15, b.entries().single().peers.size)
        assertNotNull(b.prepare(c.id, id))
        assertEquals(16, b.entries().single().peers.size)
    }

    @Test fun receiptMustReferenceMatchingProbeRecipientAndLifetime() {
        val id = a.enqueue(c.id)!!
        val p = a.prepare(c.id, id)!!
        assertTrue(c.accept(a.id, p))
        val ack = c.entries().single { it.packet.kind == Kind.ACK }.packet.copy(hops = 1)
        assertFalse(a.accept(4, ack.copy(source = 4)))
        assertFalse(a.accept(c.id, ack.copy(body = UUID.randomUUID())))
        assertFalse(a.accept(c.id, ack.copy(expires = ack.expires - 1)))
        assertFalse(a.entries().single().receipt)
        assertTrue(a.accept(c.id, ack))
        assertTrue(a.accept(c.id, ack))
        assertTrue(a.entries().single { it.packet.id == id }.receipt)
    }

    @Test fun strictWireRejectsInvalidVersionsTrailingBytesAndOversizeInventory() {
        val id = a.enqueue(c.id)!!
        val p = a.prepare(b.id, id)!!
        val encoded = p.encode()
        assertEquals(p, decodePacket(encoded))
        val hello = byteArrayOf(0x83.toByte(), 1, 0, 1)
        assertArrayEquals(hello, MeshWire.encode(Frame.Hello(1)))
        val bad = listOf(hello + 0, hello.copyOf(3), byteArrayOf(0x83.toByte(), 2, 0, 1),
            byteArrayOf(0x9f.toByte()), ByteArray(4096), MeshWire.encode(Frame.Offer(listOf(id, id))),
            hello.copyOf().apply { this[3] = 0 }, byteArrayOf(0x83.toByte(), 1, 0, 24, 1))
        for (frame in bad + encoded.indices.map { encoded.copyOf(it) }) {
            assertThrows(MeshProtocolException::class.java) { MeshWire.decode(frame) }
        }
    }

    @Test fun unsolicitedRequestsCannotFetchStoredData() = runBlocking {
        val id = a.enqueue(c.id)!!
        val (link, fake) = FakeTransport.pair()
        val sync = MeshSync(a, link, Dispatchers.Unconfined)
        fake.send(MeshWire.encode(Frame.Hello(b.id)))
        fake.send(MeshWire.encode(Frame.Want(listOf(UUID.randomUUID()))))
        try { sync.round(true); fail("expected rejection") } catch (_: MeshProtocolException) { }
        assertTrue(a.entries().single().peers.isEmpty())
        assertEquals(id, a.inventory(b.id).single())
    }
}
