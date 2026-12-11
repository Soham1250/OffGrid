package dev.relay.database

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import dev.relay.mesh.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Host-driven, three-installation test. The host transports public cards out of band. */
class MeshDeviceTest {
    @Test fun encounterCheckpoint() {
        val args = InstrumentationRegistry.getArguments()
        val step = args.getString("meshStep")
        assumeTrue(step != null)
        val runner = InstrumentationRegistry.getInstrumentation()
        val node = MeshRepository.node(runner.targetContext)
        val identity = node.security as MeshIdentity
        val result = when (step) {
            "card" -> identity.card
            "trust" -> {
                identity.trust(requireNotNull(args.getString("card")))
                "verified"
            }
            "syn" -> {
                val peer = requireNotNull(args.getString("peer")).toLong(16)
                assertThrows(IllegalStateException::class.java) { node.enqueue(peer, "premature send") }
                node.checkReachability(peer)!!.toString()
            }
            "latestReceived" -> {
                val peer = requireNotNull(args.getString("peer")).toLong(16)
                node.entries().filter { it.packet.kind == Kind.MESSAGE && it.packet.source == peer &&
                    it.packet.destination == node.id }.maxBy { it.packet.created }.packet.id.toString()
            }
            else -> {
                val id = UUID.fromString(args.getString("probe"))
                val entry = node.entries().single { it.packet.id == id }
                when (step) {
                    "relay" -> {
                        assertEquals(1, entry.packet.hops)
                        assertNull(identity.open(entry.packet))
                        assertFalse(entry.receipt)
                    }
                    "receive" -> {
                        assertEquals(2, entry.packet.hops)
                        assertTrue(node.accept(123, entry.packet))
                        assertEquals(1, node.entries().count { it.packet.id == id })
                        assertEquals("Offline across two hops ${args.getString("runId")}", identity.open(entry.packet))
                        assertNull(identity.open(entry.packet.copy(id = UUID.randomUUID())))
                        assertNull(identity.open(entry.packet.copy(sealed = entry.packet.sealed.reversed())))
                        assertEquals(1, node.entries().count { it.packet.kind == Kind.SIGNED_ACK && it.packet.body == id })
                    }
                    "receipt" -> {
                        assertTrue(entry.receipt)
                        assertEquals("Offline across two hops ${args.getString("runId")}", identity.sentText(entry))
                        val ack = node.entries().single { it.packet.kind == Kind.SIGNED_ACK && it.packet.body == id }.packet
                        assertEquals(2, ack.hops)
                        assertEquals("stored", identity.open(ack))
                        assertNull(identity.open(ack.copy(body = UUID.randomUUID())))
                        assertFalse(node.accept(requireNotNull(args.getString("peer")).toLong(16), ack.copy(id = UUID.randomUUID())))
                    }
                    else -> error("Unknown test step")
                }
                "passed"
            }
        }
        runner.sendStatus(0, Bundle().apply { putString("meshResult",result) })
    }
}
