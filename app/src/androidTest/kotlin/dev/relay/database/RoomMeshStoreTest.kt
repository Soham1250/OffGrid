package dev.relay.database

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.relay.mesh.Kind
import dev.relay.mesh.Entry
import dev.relay.mesh.MeshNode
import dev.relay.mesh.MeshRows
import dev.relay.mesh.MeshStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RoomMeshStoreTest {
    @Test fun migrateVersionOneKeepsPacketsAndAddress() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "mesh-migration-" + UUID.randomUUID()
        try {
            context.openOrCreateDatabase(name, 0, null).use { old ->
                old.execSQL("CREATE TABLE local_address (singleton INTEGER PRIMARY KEY NOT NULL, address INTEGER NOT NULL)")
                old.execSQL("CREATE TABLE packets (id TEXT PRIMARY KEY NOT NULL, expires INTEGER NOT NULL, " +
                    "envelope BLOB NOT NULL, forwarding BLOB NOT NULL, receipt INTEGER NOT NULL)")
                old.execSQL("INSERT INTO local_address VALUES (1, 45)")
                old.execSQL("INSERT INTO packets VALUES ('legacy', 100, X'01', X'', 1)")
                old.version = 1
            }
            val db = Room.databaseBuilder(context, MeshDatabase::class.java, name).build()
            try {
                assertEquals(45L, db.rows().address().address)
                val row = db.rows().get("legacy")
                assertTrue(row.receipt)
                assertArrayEquals(byteArrayOf(1), row.envelope)
                assertNull(row.localBody)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun upgradeKeepsLegacyAddressAndForwardingHistory() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, MeshDatabase::class.java).build()
        try {
            val rows = db.rows()
            val legacyId = 0xfedcba98L
            rows.insert(MeshDatabase.Address().apply { address = legacyId })
            val node = RoomMeshStore(db).node()
            assertEquals(legacyId, node.id)
            val widePeer = 0x123456789abcdefL
            val id = node.enqueue(widePeer)!!
            val stored = rows.get(id.toString())!!
            stored.forwarding = java.nio.ByteBuffer.allocate(5).putInt(0xdeadbeef.toInt()).put(2).array()
            rows.put(stored)
            assertNotNull(node.prepare(widePeer, id))
            assertEquals(mapOf(0xdeadbeefL to 2, widePeer to 1), node.entries().single().peers)
        } finally { db.close() }
    }

    @Test fun ackWriteFailureRollsBackRecipientAdmission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, MeshDatabase::class.java).build()
        try {
            val store = RoomMeshStore(db)
            val failingStore = object : MeshStore {
                override fun <T> transaction(block: MeshRows.() -> T): T = store.transaction {
                    val rows = this
                    val fault = object : MeshRows by rows {
                        override fun put(entry: Entry) {
                            check(entry.packet.kind != Kind.ACK) { "injected storage failure" }
                            rows.put(entry)
                        }
                    }
                    fault.block()
                }
            }
            val now = System.currentTimeMillis()
            val probe = dev.relay.mesh.Packet(UUID.randomUUID(), Kind.PROBE, 1, 2, now,
                now + dev.relay.mesh.DAY_MS, 1, 8, UUID.randomUUID())
            val recipient = MeshNode(2, failingStore)
            try {
                recipient.accept(1, probe)
                fail("expected transaction rollback")
            } catch (_: IllegalStateException) { }
            assertTrue(recipient.entries().isEmpty())
            assertTrue(MeshNode(2, store).accept(1, probe))
            assertEquals(2, recipient.entries().size)
        } finally { db.close() }
    }

    @Test fun reopenPreservesAddressDedupReceiptAndRetryBudget() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "mesh-instrumentation-" + UUID.randomUUID()
        fun open() = Room.databaseBuilder(context, MeshDatabase::class.java, name).build()
        var db = open()
        try {
            val node = RoomMeshStore(db).node()
            val peer = if (node.id == 1L) 2L else 1L
            val peerStore = Room.inMemoryDatabaseBuilder(context, MeshDatabase::class.java).build()
            try {
                val other = MeshNode(peer, RoomMeshStore(peerStore))
                val id = other.enqueue(node.id)!!
                val probe = other.prepare(node.id, id)!!
                assertTrue(node.accept(peer, probe))
                val ackId = node.entries().single { it.packet.kind == Kind.ACK }.packet.id
                assertNotNull(node.prepare(peer, ackId))
                db.close()
                db = open()
                val reopened = RoomMeshStore(db).node()
                assertEquals(node.id, reopened.id)
                assertTrue(reopened.accept(peer, probe))
                assertEquals(2, reopened.entries().size)
                assertNotNull(reopened.prepare(peer, ackId))
                assertTrue(other.accept(node.id, reopened.prepare(peer, ackId)!!))
                assertNull(reopened.prepare(peer, ackId))
                assertTrue(other.entries().single { it.packet.id == id }.receipt)
            } finally { peerStore.close() }
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
