package dev.relay.mesh

import java.util.UUID

const val MAX_PACKETS = 500
const val MAX_HOPS = 8
const val DAY_MS = 86_400_000L
private const val SKEW_MS = 300_000L
private const val ACK_RESERVE = 50
private const val MAX_PEERS = 16
internal const val MAX_TRIES = 3
private const val KNOWN = MAX_TRIES + 1

enum class Kind { PROBE, ACK, MESSAGE, SIGNED_ACK }

/** The body is a generated 16-byte test token, or the original probe ID for an ACK. */
data class Packet(
    val id: UUID, val kind: Kind, val source: Long, val destination: Long,
    val created: Long, val expires: Long, val hops: Int, val limit: Int, val body: UUID, val sealed: String = "",
)
data class Entry(val packet: Packet, val peers: Map<Long, Int> = emptyMap(), val receipt: Boolean = false)

interface MeshRows {
    fun prune(now: Long)
    fun count(): Int
    fun all(): List<Entry>
    fun get(id: UUID): Entry?
    fun put(entry: Entry)
}

/** The whole block commits or rolls back, including probe admission and ACK creation. */
interface MeshStore {
    fun <T> transaction(block: MeshRows.() -> T): T
}

fun validNode(id: Long) = id in 1..0xffff_ffffL
fun nodeLabel(id: Long): String = id.toString(16).padStart(8, '0')

interface MeshSecurity {
    fun seal(packet: Packet, text: String): String
    fun open(packet: Packet): String?
}

class MeshNode(
    val id: Long, private val store: MeshStore, val security: MeshSecurity? = null, private val clock: () -> Long = System::currentTimeMillis,
) {
    init { require(validNode(id)) }

    private fun <T> live(block: MeshRows.(Long) -> T): T = store.transaction {
        val now = clock()
        prune(now)
        block(now)
    }

    fun entries(): List<Entry> = live { all() }

    fun enqueue(destination: Long, text: String? = null): UUID? = live { now ->
        require(validNode(destination) && destination != id)
        if (count() >= MAX_PACKETS - ACK_RESERVE) return@live null
        val packet = Packet(UUID.randomUUID(), if (text == null) Kind.PROBE else Kind.MESSAGE, id, destination, now, now + DAY_MS,
            0, MAX_HOPS, UUID.randomUUID())
        put(Entry(if (text == null) packet else packet.copy(sealed = requireNotNull(security).seal(packet, text))))
        packet.id
    }

    private fun Entry.eligible(peer: Long): Boolean {
        val p = packet
        if (receipt || p.destination == id || p.source == peer || p.hops >= p.limit) return false
        if (p.hops + 1 == p.limit && peer != p.destination) return false
        val tries = peers[peer]
        // Keep the final peer slot available for the intended recipient.
        return if (tries != null) tries < MAX_TRIES else
            peers.size < MAX_PEERS - (if (peer == p.destination || p.destination in peers) 0 else 1)
    }

    fun inventory(peer: Long): List<UUID> = live {
        all().filter { it.eligible(peer) }
            .sortedWith(compareBy<Entry> { it.packet.kind != Kind.ACK }.thenBy { it.packet.created })
            .map { it.packet.id }
    }

    fun missing(ids: List<UUID>): List<UUID> = live { ids.filter { get(it) == null } }

    /** Debit the attempt before writing, including interrupted transmissions. */
    fun prepare(peer: Long, packetId: UUID): Packet? = live {
        val row = get(packetId) ?: return@live null
        if (!row.eligible(peer)) return@live null
        put(row.copy(peers = row.peers + (peer to ((row.peers[peer] ?: 0) + 1))))
        row.packet.copy(hops = row.packet.hops + 1)
    }

    fun markKnown(peer: Long, ids: List<UUID>) = live {
        for (packetId in ids) {
            val row = get(packetId) ?: continue
            if (peer in row.peers || row.eligible(peer)) put(row.copy(peers = row.peers + (peer to KNOWN)))
        }
    }

    fun accept(peer: Long, p: Packet): Boolean = live { now ->
        if (!validNode(peer) || peer == id || !validNode(p.source) || !validNode(p.destination) ||
            p.source == p.destination || p.created < 0 || p.created > now + SKEW_MS ||
            p.expires <= now || p.expires <= p.created || p.expires - p.created > DAY_MS ||
            p.limit !in 1..MAX_HOPS || p.hops !in 1..p.limit ||
            (p.hops == p.limit && p.destination != id)) return@live false
        val prior = get(p.id)
        if (prior != null) return@live prior.packet.copy(hops = p.hops) == p
        if (p.source == id || (p.hops == 1) != (p.source == peer)) return@live false
        val count = count()
        if (count >= MAX_PACKETS || (p.kind in listOf(Kind.PROBE, Kind.MESSAGE) && count >= MAX_PACKETS - ACK_RESERVE)) {
            return@live false
        }
        if (p.destination == id && p.kind in listOf(Kind.MESSAGE, Kind.SIGNED_ACK)) {
            val content = security?.open(p) ?: return@live false
            if (p.kind == Kind.SIGNED_ACK && content != "stored") return@live false
        }
        if (p.destination == id && p.kind in listOf(Kind.ACK, Kind.SIGNED_ACK)) {
            val original = get(p.body) ?: return@live false
            val probe = original.packet
            if (probe.kind != (if (p.kind == Kind.ACK) Kind.PROBE else Kind.MESSAGE) || probe.source != id || probe.destination != p.source ||
                probe.created != p.created || probe.expires != p.expires || probe.limit != p.limit) return@live false
            put(original.copy(receipt = true))
        }
        put(Entry(p, mapOf(peer to KNOWN)))
        if (p.destination == id && p.kind in listOf(Kind.PROBE, Kind.MESSAGE)) {
            val ack = Packet(UUID.randomUUID(), if (p.kind == Kind.MESSAGE) Kind.SIGNED_ACK else Kind.ACK, id, p.source, p.created, p.expires, 0, p.limit, p.id)
            put(Entry(if (ack.kind == Kind.ACK) ack else ack.copy(sealed = requireNotNull(security).seal(ack, "stored"))))
        }
        true
    }
}
