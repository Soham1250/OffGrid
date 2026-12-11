package dev.relay

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.relay.database.MeshRepository
import dev.relay.mesh.Entry
import dev.relay.mesh.Kind
import dev.relay.mesh.MeshNode
import dev.relay.mesh.nodeLabel
import dev.relay.mesh.validNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MeshLab() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var node by remember { mutableStateOf<MeshNode?>(null) }
    var entries by remember { mutableStateOf(emptyList<Entry>()) }
    var destination by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle, context) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    val current = withContext(Dispatchers.IO) { MeshRepository.node(context) }
                    entries = withContext(Dispatchers.IO) { current.entries() }
                    node = current
                } catch (_: SQLiteException) {
                    node = null
                    notice = "Mesh storage unavailable."
                }
                delay(2_000)
            }
        }
    }
    Text("Use the destination phone’s routing ID. Each probe contains a generated test token.")
    val current = node ?: run { Text(notice.ifEmpty { "Opening mesh storage…" }); return }
    SelectionContainer { Text("My routing ID: " + nodeLabel(current.id)) }
    OutlinedTextField(destination, { if (it.length <= 8 && it.all { ch -> ch in "0123456789abcdefABCDEF" }) destination = it },
        label = { Text("Destination routing ID") }, singleLine = true)
    val identity = current.security as? dev.relay.database.MeshIdentity
    var contact by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf("") }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    if (identity != null) {
        Text("My fingerprint: " + identity.fingerprint(identity.card))
        Button(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(identity.card)) }) { Text("Copy public contact card") }
        OutlinedTextField(contact, { if (it.length <= 1500) contact = it.trim() }, label = { Text("Paste peer public card") })
        if (contact.isNotEmpty()) {
            Text("Compare with the fingerprint on the peer·s phone: " + identity.fingerprint(contact))
            Button(onClick = {
                notice = try { identity.trust(contact); destination = contact.substringBefore(':'); contact = ""; "Contact verified" }
                    catch (_: Exception) { "Invalid or conflicting contact card" }
            }) { Text("Verify matching fingerprint") }
        }
    }
    val target = destination.toLongOrNull(16) ?: 0
    Button(enabled = !busy && destination.length == 8 && validNode(target) && target != current.id, onClick = {
        busy = true
        scope.launch {
            try {
                val packet = withContext(Dispatchers.IO) { current.enqueue(target) }
                notice = if (packet == null) "Test queue full." else "Queued probe " + packet.toString().take(8)
                entries = withContext(Dispatchers.IO) { current.entries() }
            } catch (_: SQLiteException) {
                notice = "Mesh storage unavailable."
            } finally {
                busy = false
            }
        }
    }) { Text("Queue test probe") }
    if (identity?.known(target) == true) {
        OutlinedTextField(draft, { if (it.encodeToByteArray().size <= 1024) draft = it }, label = { Text("Private mesh message") })
        Button(enabled = !busy && draft.isNotEmpty(), onClick = {
            busy = true
            val message = draft
            scope.launch {
                try {
                    val queued = withContext(Dispatchers.IO) { current.enqueue(target, message) }
                    notice = if (queued == null) "Queue full" else "Encrypted message queued"
                    if (queued != null) draft = ""
                } catch (_: Exception) { notice = "Could not queue message" }
                finally { busy = false }
            }
        }) { Text("Send encrypted mesh message") }
    }
    for (entry in entries.filter { it.packet.kind == Kind.MESSAGE }.takeLast(5)) {
        val packet = entry.packet
        var received by remember(packet.id) { mutableStateOf<String?>(null) }
        LaunchedEffect(packet.id) {
            if (packet.destination == current.id) received = withContext(Dispatchers.IO) { identity?.open(packet) }
        }
        Text(when {
            entry.receipt -> "Delivered · verified recipient signature"
            received != null -> "Received: " + received
            packet.source == current.id -> "Awaiting signed receipt"
            else -> "Encrypted packet stored for relay"
        })
    }
    if (notice.isNotEmpty()) Text(notice)
    val probes = entries.filter { it.packet.kind == Kind.PROBE }.sortedByDescending { it.packet.created }
    Text("Stored probes: " + probes.size + " · Receipts: " + entries.count { it.packet.kind == Kind.ACK })
    Column {
        for (entry in probes.take(5)) {
            val p = entry.packet
            val state = when {
                entry.receipt -> "Test receipt returned (unverified)"
                p.destination == current.id -> "Received test probe"
                p.source == current.id -> "Awaiting test receipt"
                else -> "Stored for relay"
            }
            Text(p.id.toString().take(8) + " · " + state + " · " + nodeLabel(p.source) + " → " +
                nodeLabel(p.destination) + " · Hops: " + p.hops)
        }
    }
}
