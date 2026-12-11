package dev.relay

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.relay.database.MeshIdentity
import dev.relay.mesh.Entry
import dev.relay.mesh.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun Conversation(entries: List<Entry>, local: Long, peer: Long, identity: MeshIdentity) {
    val messages = entries.filter {
        val packet = it.packet
        packet.kind == Kind.MESSAGE && ((packet.source == local && packet.destination == peer) ||
            (packet.source == peer && packet.destination == local))
    }.sortedBy { it.packet.created }
    var limit by remember(peer) { mutableIntStateOf(12) }
    if (messages.isEmpty()) Text("No messages in this conversation.")
    if (messages.size > limit) TextButton(onClick = { limit += 12 }) { Text("Show earlier messages") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (entry in messages.takeLast(limit)) key(entry.packet.id) {
            val sent = entry.packet.source == local
            val body by produceState<String?>(null, entry.packet.id) {
                value = withContext(Dispatchers.IO) {
                    if (sent) identity.sentText(entry) else identity.open(entry.packet)
                } ?: "Message text unavailable"
            }
            val color = if (sent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
            Surface(modifier = Modifier.align(if (sent) Alignment.End else Alignment.Start).widthIn(max = 300.dp),
                shape = MaterialTheme.shapes.medium, color = color) {
                Column(Modifier.padding(12.dp)) {
                    Text(body ?: "Opening message…")
                    Text(when {
                        !sent -> "Received"
                        entry.receipt -> "Delivered"
                        else -> "Awaiting signed receipt"
                    }, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
