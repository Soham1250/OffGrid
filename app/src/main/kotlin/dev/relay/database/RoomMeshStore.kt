package dev.relay.database

import android.content.Context
import androidx.room.Room
import dev.relay.mesh.Entry
import dev.relay.mesh.MeshNode
import dev.relay.mesh.MeshRows
import dev.relay.mesh.MeshStore
import dev.relay.mesh.decodePacket
import dev.relay.mesh.encode
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Callable

internal class RoomMeshStore(private val db: MeshDatabase) : MeshStore, MeshRows {
    private val dao = db.rows()
    fun node(context: Context? = null): MeshNode {
        return db.runInTransaction(Callable {
            val existing = dao.address()
            val identity = context?.let { MeshIdentity(it, existing?.address) }
            val address = existing ?: MeshDatabase.Address().also { row ->
                row.address = identity?.address ?: SecureRandom().nextLong().and(Long.MAX_VALUE).coerceAtLeast(1L)
                dao.insert(row)
            }
            MeshNode(address.address, this, identity)
        })
    }

    override fun <T> transaction(block: MeshRows.() -> T): T = db.runInTransaction(Callable { block() })
    override fun prune(now: Long) = dao.prune(now)
    override fun count(): Int = dao.count()
    override fun all() = dao.all().map { it.toEntry() }
    override fun get(id: UUID) = dao.get(id.toString())?.toEntry()

    override fun put(entry: Entry) {
        dao.put(MeshDatabase.StoredPacket().apply {
            id = entry.packet.id.toString()
            expires = entry.packet.expires
            envelope = entry.packet.encode()
            receipt = entry.receipt
            localBody = entry.localBody
            // A legacy record ends in an attempt count (1..4), or is empty.
            val buffer = ByteBuffer.allocate(entry.peers.size * 9 + 1)
            entry.peers.forEach { (peer, attempts) -> buffer.putLong(peer).put(attempts.toByte()) }
            forwarding = buffer.put((-1).toByte()).array()
        })
    }

    private fun MeshDatabase.StoredPacket.toEntry(): Entry {
        val buffer = ByteBuffer.wrap(forwarding)
        val peers = buildMap {
            if (forwarding.lastOrNull() != (-1).toByte()) {
                while (buffer.hasRemaining()) put(buffer.int.toLong() and 0xffff_ffffL, buffer.get().toInt())
            } else {
                require(forwarding.size % 9 == 1 && forwarding.size <= 145)
                repeat(forwarding.size / 9) { put(buffer.long, buffer.get().toInt()) }
            }
        }
        return Entry(decodePacket(envelope), peers, receipt, localBody)
    }
}

internal object MeshRepository {
    @Volatile private var instance: MeshNode? = null

    // Called on Dispatchers.IO. A single DB handle serves successive activity instances.
    fun node(context: Context): MeshNode = instance ?: synchronized(this) {
        instance ?: RoomMeshStore(Room.databaseBuilder(
            context.applicationContext, MeshDatabase::class.java, "mesh-test.db",
        ).build()).node(context).also { instance = it }
    }
}
