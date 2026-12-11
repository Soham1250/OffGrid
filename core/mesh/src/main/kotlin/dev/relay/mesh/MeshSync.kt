package dev.relay.mesh

import dev.relay.transport.Transport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** One bounded, bidirectional inventory exchange. The caller owns the BLE link and its lifetime. */
class MeshSync(
    private val node: MeshNode,
    private val link: Transport,
    private val storage: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {
    private var neighbor: Long? = null

    override fun close() {
        neighbor?.let(node.routes::disconnected)
        neighbor = null
    }

    suspend fun round(initiator: Boolean, previousPeer: Long? = null): Long {
        if (initiator) send(Frame.Hello(node.id))
        val peer = expect<Frame.Hello>().node
        if (peer == node.id || (previousPeer != null && previousPeer != peer)) throw MeshProtocolException()
        if (neighbor == null) {
            node.routes.connected(peer)
            neighbor = peer
        } else {
            if (neighbor != peer) throw MeshProtocolException()
            node.routes.observe(peer, true)
        }
        if (!initiator) send(Frame.Hello(node.id))
        if (initiator) send(Frame.Topology(node.routes.snapshot()))
        node.routes.merge(expect<Frame.Topology>().links)
        if (!initiator) send(Frame.Topology(node.routes.snapshot()))
        if (initiator) {
            offer(peer)
            receiveOffers(peer)
        } else {
            receiveOffers(peer)
            offer(peer)
        }
        return peer
    }

    private suspend fun offer(peer: Long) {
        val inventory = withContext(storage) { node.inventory(peer) }
        for (ids in inventory.chunked(PAGE)) {
            send(Frame.Offer(ids))
            val wanted = expect<Frame.Want>().ids
            if (!ids.containsAll(wanted)) throw MeshProtocolException()
            withContext(storage) { node.markKnown(peer, ids - wanted.toSet()) }
            for (id in wanted) {
                val packet = withContext(storage) { node.prepare(peer, id) }
                send(if (packet == null) Frame.Skip(id) else Frame.Data(packet))
                val result = expect<Frame.Stored>()
                if (result.id != id || (packet == null && result.accepted)) throw MeshProtocolException()
                if (result.accepted) withContext(storage) { node.markKnown(peer, listOf(id)) }
            }
        }
        send(Frame.Offer(emptyList()))
    }

    private suspend fun receiveOffers(peer: Long) {
        val offered = mutableSetOf<UUID>()
        while (true) {
            val ids = expect<Frame.Offer>().ids
            if (ids.isEmpty()) return
            if (offered.size + ids.size > MAX_PACKETS || ids.any { !offered.add(it) }) throw MeshProtocolException()
            val wanted = withContext(storage) { node.missing(ids) }
            send(Frame.Want(wanted))
            for (id in wanted) {
                val accepted = when (val frame = receive()) {
                    is Frame.Skip -> {
                        if (frame.id != id) throw MeshProtocolException()
                        false
                    }
                    is Frame.Data -> {
                        if (frame.packet.id != id) throw MeshProtocolException()
                        withContext(storage) { node.accept(peer, frame.packet) }
                    }
                    else -> throw MeshProtocolException()
                }
                send(Frame.Stored(id, accepted))
            }
        }
    }

    private fun send(frame: Frame) {
        if (link.send(MeshWire.encode(frame)) != Transport.SendResult.ACCEPTED) throw MeshProtocolException()
    }

    private suspend fun receive(): Frame {
        val bytes = withTimeoutOrNull(30_000) { link.receive() } ?: throw MeshProtocolException()
        return MeshWire.decode(bytes)
    }

    private suspend inline fun <reified T : Frame> expect(): T = receive() as? T ?: throw MeshProtocolException()
}
