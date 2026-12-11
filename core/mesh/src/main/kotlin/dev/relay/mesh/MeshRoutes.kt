package dev.relay.mesh

import java.util.ArrayDeque

internal const val MAX_LINKS = 64
internal const val LINK_LEASE_MS = 60_000L

/** Unauthenticated routing hint. Endpoints are ordered for deterministic merge. */
internal data class LinkReport(val first: Long, val second: Long, val stamp: Long, val up: Boolean)
data class Route(val hops: Int, val next: Long)

/** Each phone maintains its own bounded all-pairs view. Only direct observations may modify local edges. */
class MeshRoutes internal constructor(private val local: Long, private val clock: () -> Long) {
    private val reports = mutableMapOf<Pair<Long, Long>, LinkReport>()
    private var matrix = emptyMap<Long, Map<Long, Route>>()
    private var dirty = true
    private val sessions = mutableMapOf<Long, Int>()

    @Synchronized internal fun connected(peer: Long) {
        sessions[peer] = (sessions[peer] ?: 0) + 1
        observe(peer, true)
    }

    @Synchronized internal fun disconnected(peer: Long) {
        val count = sessions[peer] ?: return
        if (count > 1) sessions[peer] = count - 1
        else {
            sessions.remove(peer)
            observe(peer, false)
        }
    }

    @Synchronized internal fun observe(peer: Long, up: Boolean) {
        require(validNode(peer) && peer != local)
        val now = clock()
        prune(now)
        val edge = minOf(local, peer) to maxOf(local, peer)
        val previous = reports[edge]
        // A withdrawal and reconnect can happen in the same clock tick.
        val stamp = maxOf(now, (previous?.stamp ?: 0) + 1)
        install(LinkReport(edge.first, edge.second, stamp, up))
    }

    @Synchronized internal fun merge(incoming: List<LinkReport>) {
        require(incoming.size <= MAX_LINKS)
        val now = clock()
        prune(now)
        for (r in incoming) {
            if (local == r.first || local == r.second || !validNode(r.first) || r.first >= r.second ||
                r.stamp <= now - LINK_LEASE_MS || r.stamp > now + 5_000) continue
            val old = reports[r.first to r.second]
            if (old == null || r.stamp > old.stamp || (r.stamp == old.stamp && !r.up)) install(r)
        }
    }

    private fun install(r: LinkReport) {
        val edge = r.first to r.second
        if (edge !in reports && reports.size >= MAX_LINKS) {
            val victim = reports.entries.filter { it.value.first != local && it.value.second != local }
                .minByOrNull { it.value.stamp } ?: reports.entries.filter { !it.value.up }.minByOrNull { it.value.stamp }
                ?: return
            if (r.first != local && r.second != local && r.stamp <= victim.value.stamp) return
            reports.remove(victim.key)
            dirty = true
        }
        if (reports.put(edge, r)?.up != r.up) dirty = true
    }

    private fun prune(now: Long) {
        if (reports.entries.removeAll { it.value.stamp <= now - LINK_LEASE_MS || it.value.stamp > now + 5_000 }) dirty = true
    }

    @Synchronized internal fun snapshot(): List<LinkReport> {
        prune(clock())
        return reports.values.toList()
    }

    @Synchronized fun route(source: Long, destination: Long): Route? {
        prune(clock())
        if (dirty) {
            val adjacent = mutableMapOf(local to sortedSetOf<Long>())
            for (r in reports.values.filter { it.up }) {
                adjacent.getOrPut(r.first) { sortedSetOf() }.add(r.second)
                adjacent.getOrPut(r.second) { sortedSetOf() }.add(r.first)
            }
            matrix = adjacent.keys.associateWith { origin ->
                val paths = mutableMapOf(origin to Route(0, origin))
                val queue = ArrayDeque<Long>().apply { add(origin) }
                while (queue.isNotEmpty()) {
                    val current = queue.removeFirst()
                    val path = paths.getValue(current)
                    for (neighbor in adjacent.getValue(current)) {
                        if (neighbor in paths) continue
                        paths[neighbor] = Route(path.hops + 1, if (current == origin) neighbor else path.next)
                        queue.add(neighbor)
                    }
                }
                paths
            }
            dirty = false
        }
        return matrix[source]?.get(destination)
    }
}
