package dev.relay

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.relay.bluetooth.DirectBleState

@Composable
internal fun FieldLinks(
    incoming: DirectBleState, outgoing: DirectBleState, canHost: Boolean,
    host: () -> Unit, find: () -> Unit, stopHost: () -> Unit, stopFind: () -> Unit,
) {
    var role by rememberSaveable { mutableStateOf("Sender") }
    Text("Long-distance field test", style = MaterialTheme.typography.headlineSmall)
    Text("This phone’s role", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (name in listOf("Sender", "Relay", "Recipient")) {
            FilterChip(selected = role == name, onClick = { role = name }, label = { Text(name) })
        }
    }
    Text(when (role) {
        "Relay" -> "B · Find C first. Once connected, host a second link for A. Keep both links open."
        "Recipient" -> "C · Host a link for B. Verify A in Contacts, then watch Activity for the received message."
        else -> "A · Wait for B to host, then find B. Verify C in Contacts and select C as the destination."
    })
    LinkCard("Incoming link", incoming, canHost, "Host mesh link", host, stopHost)
    LinkCard("Outgoing link", outgoing, true, "Find mesh host", find, stopFind)
}

@Composable
private fun LinkCard(label: String, link: DirectBleState, available: Boolean,
                     action: String, start: () -> Unit, stop: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            Text(if (!available && !link.active) "Advertising unavailable on this phone" else link.status,
                style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = if (link.active) stop else start, enabled = link.active || available) {
                Text(if (link.active) "Stop ${label.lowercase()}" else action)
            }
        }
    }
}
