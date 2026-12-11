package dev.relay

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.relay.bluetooth.BluetoothReadiness
import dev.relay.bluetooth.MESH_SERVICE_UUID
import dev.relay.mesh.nodeLabel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.text.DateFormat
import java.util.Date

@Composable
internal fun NearbyPanel(session: MeshSession, readiness: BluetoothReadiness, allowNotifications: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var scanning by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val observations = remember { mutableStateMapOf<String, Int>() }
    LaunchedEffect(scanning, lifecycle) {
        if (scanning) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                status = "Scanning for OffGrid advertisements…"
                status = scanNearby(context) { address, signal ->
                    if (address in observations || observations.size < 32) observations[address] = signal
                } ?: "Scan finished · ${observations.size} advertisers observed"
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                status = "Scan stopped"
                throw cancelled
            } finally {
                scanning = false
            }
        }
    }
    Text("Nearby peers", style = MaterialTheme.typography.titleLarge)
    Button(onClick = { observations.clear(); scanning = true }, enabled = !scanning) { Text("Scan for nearby peers") }
    if (status.isNotEmpty()) Text(status)
    observations.toSortedMap().forEach { (address, signal) -> Text("$address · $signal dBm") }
    Text("Bluetooth diagnostics", style = MaterialTheme.typography.titleMedium)
    Text("Bluetooth on · Nearby devices granted")
    Text(if (readiness == BluetoothReadiness.READY) "BLE advertising supported" else "BLE advertising unavailable")
    Text(if (session.running) "Mesh service running" else "Mesh service stopped")
    if (Build.VERSION.SDK_INT >= 33 && !context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
        TextButton(onClick = allowNotifications) { Text("Allow mesh notification") }
    }
    for ((label, link) in listOf("Incoming" to session.incoming, "Outgoing" to session.outgoing)) {
        HorizontalDivider()
        Text(label, style = MaterialTheme.typography.labelLarge)
        Text(if (link.active) link.status else "Idle · ${link.status}")
        if (link.connected && link.peerId != null && link.lastSyncMs != null) {
            val time = DateFormat.getTimeInstance().format(Date(link.lastSyncMs))
            Text("Peer ${nodeLabel(link.peerId)} · MTU ${link.mtu} · Last sync $time")
        }
    }
}

@SuppressLint("MissingPermission")
private suspend fun scanNearby(context: Context, observe: (String, Int) -> Unit): String? {
    return try {
        val scanner = context.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner
            ?: return "Bluetooth scanner unavailable"
        val failure = CompletableDeferred<String>()
        var active = true
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                if (active) observe(result.device.address, result.rssi)
            }
            override fun onScanFailed(code: Int) { failure.complete("Bluetooth scan failed ($code)") }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(MESH_SERVICE_UUID)).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().build(), callback)
        try {
            withTimeoutOrNull(10_000) { failure.await() }
        } finally {
            active = false
            runCatching { scanner.stopScan(callback) }
        }
    } catch (_: SecurityException) { "Nearby devices permission required" }
      catch (_: IllegalStateException) { "Bluetooth scanner unavailable" }
}
