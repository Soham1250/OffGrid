package dev.relay

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontFamily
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
internal fun MeshLab(session: MeshSession, readiness: dev.relay.bluetooth.BluetoothReadiness, allowNotifications: () -> Unit, fieldLinks: @Composable () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var node by remember { mutableStateOf<MeshNode?>(null) }
    var section by rememberSaveable { mutableStateOf("Chat") }
    var sampledAt by remember { mutableStateOf(0L) }
    var sampledTarget by remember { mutableStateOf<Long?>(null) }
    var route by remember { mutableStateOf<dev.relay.mesh.Route?>(null) }
    var entries by remember { mutableStateOf(emptyList<Entry>()) }
    var destination by rememberSaveable { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle, context) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    val current = withContext(Dispatchers.IO) { MeshRepository.node(context) }
                    entries = withContext(Dispatchers.IO) { current.entries() }
                    sampledAt = System.currentTimeMillis()
                    sampledTarget = destination.toLongOrNull(16)
                    route = sampledTarget?.let { current.routes.route(current.id, it) }
                    node = current
                } catch (_: SQLiteException) {
                    node = null
                    notice = "Mesh storage unavailable."
                }
                delay(2_000)
            }
        }
    }
    val current = node ?: run { Text(notice.ifEmpty { "Opening mesh storage…" }); return }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val myId = nodeLabel(current.id)
    val sections = listOf("Chat", "Nearby", "Test", "Contacts", "Activity")
    ScrollableTabRow(edgePadding = 0.dp, selectedTabIndex = sections.indexOf(section)) {
        sections.forEach { name -> Tab(section == name, onClick = { section = name }, text = { Text(name) }) }
    }
    val fieldState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    if (section == "Test") fieldState.SaveableStateProvider("links") { fieldLinks() }
    if (section == "Contacts" || section == "Test") {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("This phone’s routing ID", style = MaterialTheme.typography.labelLarge)
                SelectionContainer { Text(myId, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleLarge) }
                TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(myId)) }) { Text("Copy ID") }
            }
        }
    }
    val identity = current.security as? dev.relay.database.MeshIdentity
    var contact by remember { mutableStateOf("") }
    var draft by remember(destination) { mutableStateOf("") }
    if (identity != null && section == "Contacts") {
        Text("Pair the sender and recipient", style = MaterialTheme.typography.titleMedium)
        Text("Exchange public cards offline. Compare the full fingerprint on the other phone before verifying.")
        Text("My fingerprint: " + identity.fingerprint(identity.card))
        Button(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(identity.card)) }) { Text("Copy public contact card") }
        OutlinedTextField(contact, { if (it.length <= 1500) contact = it.trim() }, label = { Text("Paste peer public card") })
        if (contact.isNotEmpty()) {
            Text("Compare with the fingerprint on the peer’s phone: " + identity.fingerprint(contact))
            Button(onClick = {
                notice = try { identity.trust(contact); destination = contact.substringBefore(':'); contact = ""; section = "Chat"; "Contact verified" }
                    catch (_: Exception) { "Invalid or conflicting contact card" }
            }) { Text("Verify matching fingerprint") }
        }
    }
    val target = destination.toLongOrNull(16) ?: 0
    if (section == "Nearby") NearbyPanel(session, readiness, allowNotifications)
    if (section == "Chat" && identity != null) {
        val contacts = identity.contacts()
        var picker by remember { mutableStateOf(false) }
        Text("Conversation", style = MaterialTheme.typography.titleLarge)
        if (contacts.isEmpty()) {
            Text("Verify a contact to start a conversation.")
            TextButton(onClick = { section = "Contacts" }) { Text("Add a contact") }
        } else Box {
            OutlinedButton(onClick = { picker = true }) { Text(if (target in contacts) nodeLabel(target) else "Choose a contact") }
            DropdownMenu(expanded = picker, onDismissRequest = { picker = false }) {
                contacts.forEach { id -> DropdownMenuItem(text = { Text(nodeLabel(id)) }, onClick = {
                    destination = nodeLabel(id)
                    notice = ""
                    picker = false
                }) }
            }
        }
        if (target in contacts) Conversation(entries, current.id, target, identity)
    }
    if (section == "Test" || section == "Chat") {
        if (section == "Test") {
            OutlinedTextField(destination, { if (it.length <= 16 && it.all { ch -> ch in "0123456789abcdefABCDEF" }) destination = it },
                modifier = Modifier.fillMaxWidth(), label = { Text("Destination routing ID") }, singleLine = true)
            if (identity?.known(target) != true) Text("Verify the destination in Contacts to check reachability and send private text.")
        }
        if (identity?.known(target) == true) {
            val check = entries.firstOrNull { it.packet.kind == Kind.SYN && it.packet.source == current.id &&
                it.packet.destination == target && it.packet.expires > System.currentTimeMillis() }
            val confirmed = check?.receipt == true
            Text("Route to destination", style = MaterialTheme.typography.titleMedium)
            Text(route?.takeIf { sampledTarget == target }?.let { "Reported route: ${it.hops} hops via ${nodeLabel(it.next)}" } ?: "No current route report")
            Text(when {
                confirmed -> "Recipient replied to the recent check"
                check != null -> "Waiting for signed reachability reply"
                else -> "Check reachability before sending"
            })
            if (check != null) Text("Check expires in ${((check.packet.expires - sampledAt).coerceAtLeast(0) + 999) / 1000}s", style = MaterialTheme.typography.labelLarge)
            Button(enabled = !busy && check == null, onClick = {
                busy = true
                scope.launch {
                    try {
                        val queued = withContext(Dispatchers.IO) { current.checkReachability(target) }
                        notice = if (queued == null) "Queue full" else "Reachability check queued"
                        entries = withContext(Dispatchers.IO) { current.entries() }
                    } catch (_: Exception) { notice = "Could not queue reachability check" }
                    finally { busy = false }
                }
            }) { Text("Check reachability") }

            OutlinedTextField(draft, { if (it.encodeToByteArray().size <= 1024) draft = it }, enabled = confirmed, label = { Text("Private mesh message") })
            Button(enabled = confirmed && !busy && draft.isNotEmpty(), onClick = {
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
        var probesOpen by rememberSaveable { mutableStateOf(false) }
        if (section == "Test") TextButton(onClick = { probesOpen = !probesOpen }) { Text(if (probesOpen) "Hide public probe" else "Public probe test") }
        if (section == "Test" && probesOpen) {
            Text("Send a generated token with an unverified return receipt.")
            Button(enabled = !busy && destination.equals(nodeLabel(target), ignoreCase = true) && validNode(target) && target != current.id, onClick = {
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
        }
    }
    if (notice.isNotEmpty()) Text(notice)
    if (section != "Activity") return
    Text("Recent private traffic", style = MaterialTheme.typography.titleMedium)
    if (entries.none { it.packet.kind == Kind.MESSAGE }) Text("No private messages stored on this phone.")
    for (entry in entries.filter { it.packet.kind == Kind.MESSAGE }.sortedByDescending { it.packet.created }.take(5)) {
        val packet = entry.packet
        var received by remember(packet.id) { mutableStateOf<String?>(null) }
        LaunchedEffect(packet.id) {
            if (packet.destination == current.id) received = withContext(Dispatchers.IO) { identity?.open(packet) }
        }
        HorizontalDivider()
        Text("Packet " + packet.id.toString().take(8) + " · " + packet.hops + " hops at this phone",
            style = MaterialTheme.typography.labelLarge)
        Text(nodeLabel(packet.source) + " → " + nodeLabel(packet.destination), fontFamily = FontFamily.Monospace)
        Text(when {
            entry.receipt -> "Delivered · verified recipient signature"
            received != null -> "Received: " + received
            packet.source == current.id -> "Awaiting signed receipt"
            else -> "Encrypted packet stored for relay"
        })
    }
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
