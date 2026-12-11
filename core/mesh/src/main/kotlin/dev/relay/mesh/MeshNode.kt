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

const val PRESENCE_MS = 300_000L

enum class Kind(val tag: Int, val authenticated: Boolean) {
    PROBE(3, false), ACK(4, false), MESSAGE(7, true), SIGNED_ACK(8, true),
    SYN(9, true), SYN_ACK(10, true);

    val response: Kind? get() = when (this) {
        PROBE -> ACK
        MESSAGE -> SIGNED_ACK
        SYN -> SYN_ACK
        else -> null
    }
}

/** The body is a generated 16-byte test token, or the original probe ID for an ACK. */
data class Packet(
    val id: UUID, val kind: Kind, val source: Long, val destination: Long,
    val created: Long, val expires: Long, val hops: Int, val limit: Int, val body: UUID, val sealed: String = "",
)
data class Entry(val packet: Packet, val peers: Map<Long, Int> = emptyMap(), val receipt: Boolean = false, val localBody: String? = null)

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

fun validNode(id: Long) = id > 0
fun nodeLabel(id: Long): String = id.toString(16).padStart(if (id <= 0xffff_ffffL) 8 else 16, '0')

interface MeshSecurity {
    fun seal(packet: Packet, text: String): String
    fun sealLocal(id: UUID, text: String): String? = null
    fun open(packet: Packet): String?
}

class MeshNode(
    val id: Long, private val store: MeshStore, val security: MeshSecurity? = null, private val clock: () -> Long = System::currentTimeMillis,
) {
    init { require(validNode(id)) }
    val routes = MeshRoutes(id, clock)

    private fun <T> live(block: MeshRows.(Long) -> T): T = store.transaction {
        val now = clock()
        prune(now)
        block(now)
    }

    fun entries(): List<Entry> = live { all() }

    private fun MeshRows.challenge(destination: Long, now: Long) = all().firstOrNull {
        val p = it.packet
        p.kind == Kind.SYN && p.source == id && p.destination == destination &&
            p.created <= now && now < p.expires
    }

    fun checkReachability(destination: Long): UUID? = live { now ->
        require(validNode(destination) && destination != id)
        challenge(destination, now)?.let { return@live it.packet.id }
        if (count() >= MAX_PACKETS - ACK_RESERVE) return@live null
        val syn = Packet(UUID.randomUUID(), Kind.SYN, id, destination, now, now + PRESENCE_MS,
            0, MAX_HOPS, UUID.randomUUID())
        put(Entry(syn.copy(sealed = requireNotNull(security).seal(syn, "syn"))))
        syn.id
    }

    fun enqueue(destination: Long, text: String? = null): UUID? = live { now ->
        require(validNode(destination) && destination != id)
        if (count() >= MAX_PACKETS - ACK_RESERVE) return@live null
        if (text != null) check(challenge(destination, now)?.receipt == true) { "Check recipient reachability first" }
        val packet = Packet(UUID.randomUUID(), if (text == null) Kind.PROBE else Kind.MESSAGE, id, destination, now, now + DAY_MS,
            0, MAX_HOPS, UUID.randomUUID())
        if (text == null) put(Entry(packet))
        else {
            val crypto = requireNotNull(security)
            put(Entry(packet.copy(sealed = crypto.seal(packet, text)), localBody = crypto.sealLocal(packet.id, text)))
        }
        packet.id
    }

    private fun Entry.eligible(peer: Long): Boolean {
        val p = packet
        if (receipt || p.destination == id || p.source == peer || p.hops >= p.limit) return false
        if (p.hops + 1 == p.limit && peer != p.destination) return false
        if (p.kind.authenticated && peer != p.destination) {
            val route = routes.route(id, p.destination)
            if (route != null && (route.next != peer || p.hops + route.hops > p.limit)) return false
        }
        val tries = peers[peer]
        // Keep the final peer slot available for the intended recipient.
        return if (tries != null) tries < MAX_TRIES else
            peers.size < MAX_PEERS - (if (peer == p.destination || p.destination in peers) 0 else 1)
    }

    fun inventory(peer: Long): List<UUID> = live {
        all().filter { it.eligible(peer) }
            .sortedWith(compareBy<Entry> { it.packet.kind.response != null }.thenBy { it.packet.created })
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
        if (p.kind in listOf(Kind.SYN, Kind.SYN_ACK) && p.expires - p.created != PRESENCE_MS) return@live false
        val prior = get(p.id)
        if (prior != null) return@live prior.packet.copy(hops = p.hops) == p
        if (p.source == id || (p.hops == 1) != (p.source == peer)) return@live false
        val count = count()
        if (count >= MAX_PACKETS || (p.kind.response != null && count >= MAX_PACKETS - ACK_RESERVE)) {
            return@live false
        }
        if (p.destination == id && p.kind.authenticated) {
            val content = security?.open(p) ?: return@live false
            if (p.kind == Kind.SYN && content != "syn") return@live false
            if (p.kind == Kind.SYN_ACK && content != "present") return@live false
            if (p.kind == Kind.SIGNED_ACK && content != "stored") return@live false
        }
        if (p.destination == id && p.kind.response == null) {
            val original = get(p.body) ?: return@live false
            val probe = original.packet
            if (probe.kind.response != p.kind || probe.source != id || probe.destination != p.source ||
                probe.created != p.created || probe.expires != p.expires || probe.limit != p.limit) return@live false
            put(original.copy(receipt = true))
        }
        put(Entry(p, mapOf(peer to KNOWN)))
        val response = p.kind.response
        if (p.destination == id && response != null) {
            val ack = Packet(UUID.randomUUID(), response, id, p.source, p.created, p.expires, 0, p.limit, p.id)
            put(Entry(if (ack.kind == Kind.ACK) ack else ack.copy(sealed = requireNotNull(security).seal(ack, if (response == Kind.SYN_ACK) "present" else "stored"))))
        }
        true
    }
}
