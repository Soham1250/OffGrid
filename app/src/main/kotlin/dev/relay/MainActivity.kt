package dev.relay

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.relay.bluetooth.BluetoothReadiness
import dev.relay.bluetooth.DirectBle
import dev.relay.bluetooth.DirectBleState
import dev.relay.bluetooth.checkBluetoothReadiness
import dev.relay.bluetooth.nearbyPermissions
import dev.relay.crypto.MAX_TEXT_BYTES
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

class MainActivity : ComponentActivity() {
    private val bluetoothScope = CoroutineScope(Dispatchers.Main.immediate)
    private val directBle by lazy { DirectBle(applicationContext, bluetoothScope) }
    private val notificationRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private fun meshCommand(action: String) {
        val intent = Intent(this, MeshService::class.java).setAction(action)
        try {
            if (action == MeshService.HOST || action == MeshService.FIND) startForegroundService(intent)
            else startService(intent)
        } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
            android.widget.Toast.makeText(this, "Open OffGrid to start the mesh link.", android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            refreshReadiness()
        }
    }
    private var readiness by mutableStateOf(BluetoothReadiness.CHECKING)
    private val preferences by lazy { getSharedPreferences("relay_onboarding", MODE_PRIVATE) }
    private var meshAccepted by mutableStateOf(false)
    private val permissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshReadiness() }
    private val enableRequest = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { refreshReadiness() }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) refreshReadiness()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        meshAccepted = preferences.getBoolean("accept_mesh_forwarding_v3", false)
        setContent {
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) {
                    darkColorScheme(primary = Color(0xFF80D7C1))
                } else {
                    lightColorScheme(primary = Color(0xFF11665C), surface = Color(0xFFF5F9F7))
                },
            ) {
                HomeScreen(
                    readiness = readiness,
                    ble = directBle.state.collectAsState().value,
                    meshAccepted = meshAccepted,
                    meshSession = MeshService.state.collectAsState().value,
                    stopClient = { meshCommand(MeshService.STOP_FIND) },
                    stopHost = { meshCommand(MeshService.STOP_HOST) },
                    allowNotifications = {
                        if (Build.VERSION.SDK_INT >= 33) notificationRequest.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    },
                    acceptMesh = { setMeshParticipation(true) },
                    declineMesh = { setMeshParticipation(false) },
                    host = { mesh -> if (meshAccepted && readiness == BluetoothReadiness.READY) {
                        if (mesh) meshCommand(MeshService.HOST) else directBle.host(false)
                    } },
                    find = { mesh ->
                        if (meshAccepted && readiness.canConnect()) {
                            if (mesh) meshCommand(MeshService.FIND) else directBle.find(false)
                        }
                    },
                    stop = directBle::endSession,
                    send = directBle::send,
                    confirmPeer = directBle::confirmPeer,
                    requestPermissions = ::requestNearbyPermissions,
                    openAppSettings = {
                        startActivity(Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null),
                        ))
                    },
                    enableBluetooth = ::requestEnableBluetooth,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            // Bluetooth broadcasts can come from a privileged process outside the system UID.
            registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(bluetoothStateReceiver, filter)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshReadiness()
    }

    override fun onStop() {
        directBle.stop()
        unregisterReceiver(bluetoothStateReceiver)
        super.onStop()
    }

    override fun onDestroy() {
        bluetoothScope.cancel()
        super.onDestroy()
    }

    private fun stopAll() {
        directBle.stop()
        stopService(Intent(this, MeshService::class.java))
    }

    private fun refreshReadiness() {
        readiness = checkBluetoothReadiness()
        if (!readiness.canConnect()) stopAll()
    }

    private fun setMeshParticipation(accepted: Boolean) {
        if (accepted && !readiness.canConnect()) return
        meshAccepted = accepted
        preferences.edit().putBoolean("accept_mesh_forwarding_v3", accepted).apply()
        if (!accepted) stopAll()
    }

    private fun requestEnableBluetooth() {
        if (checkBluetoothReadiness() != BluetoothReadiness.BLUETOOTH_OFF) {
            refreshReadiness()
            return
        }
        try {
            enableRequest.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (_: SecurityException) {
            refreshReadiness()
        }
    }

    private fun requestNearbyPermissions() {
        val missing = nearbyPermissions.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            refreshReadiness()
        } else {
            permissionRequest.launch(missing.toTypedArray())
        }
    }
}

internal fun BluetoothReadiness.canConnect() =
    this == BluetoothReadiness.READY || this == BluetoothReadiness.NO_ADVERTISING

@Composable
private fun HomeScreen(
    readiness: BluetoothReadiness,
    ble: DirectBleState,
    meshSession: MeshSession,
    stopHost: () -> Unit,
    allowNotifications: () -> Unit,
    stopClient: () -> Unit,
    meshAccepted: Boolean,
    acceptMesh: () -> Unit,
    declineMesh: () -> Unit,
    host: (Boolean) -> Unit,
    find: (Boolean) -> Unit,
    stop: () -> Unit,
    send: (String) -> Unit,
    confirmPeer: () -> Unit,
    requestPermissions: () -> Unit,
    openAppSettings: () -> Unit,
    enableBluetooth: () -> Unit,
) {
    var meshSelected by rememberSaveable { mutableStateOf(false) }
    val meshMode = meshSelected || meshSession.running
    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("OffGrid", style = MaterialTheme.typography.headlineLarge)
            if (!meshMode) Text("Offline messaging for nearby devices", style = MaterialTheme.typography.titleLarge)
            if (!meshMode) Text("Talk directly over Bluetooth without Wi-Fi, mobile data, or an account.")
            Text(
                when (readiness) {
                    BluetoothReadiness.CHECKING -> "Checking Bluetooth…"
                    BluetoothReadiness.NO_BLE -> "This device reports no Bluetooth Low Energy support."
                    BluetoothReadiness.NO_ADAPTER -> "Bluetooth adapter unavailable."
                    BluetoothReadiness.NEEDS_PERMISSIONS ->
                        "Allow Nearby devices access to check Bluetooth readiness."
                    BluetoothReadiness.BLUETOOTH_OFF -> "Bluetooth is off."
                    BluetoothReadiness.NO_ADVERTISING -> "This device can look for a host. BLE advertising is unavailable."
                    BluetoothReadiness.READY -> "Bluetooth is ready."
                },
            )
            when (readiness) {
                BluetoothReadiness.NEEDS_PERMISSIONS -> {
                    Button(onClick = requestPermissions) { Text("Allow Nearby devices") }
                    TextButton(onClick = openAppSettings) { Text("Open app settings") }
                }
                BluetoothReadiness.BLUETOOTH_OFF -> {
                    Button(onClick = enableBluetooth) { Text("Turn on Bluetooth") }
                }
                BluetoothReadiness.READY, BluetoothReadiness.NO_ADVERTISING -> {
                    if (!meshAccepted) {
                        MeshConsent(acceptMesh, declineMesh)
                    } else {
                        TextButton(onClick = { meshSelected = !meshMode }, enabled = !ble.active && !meshSession.running) {
                            Text(if (meshMode) "Switch to direct connection" else "Open mesh")
                        }
                        if (meshMode) {
                            MeshLab(meshSession, readiness, allowNotifications) {
                                FieldLinks(meshSession.incoming, meshSession.outgoing, readiness == BluetoothReadiness.READY,
                                    { host(true) }, { find(true) }, stopHost, stopClient)
                            }
                        } else {
                            Text("Direct connection", style = MaterialTheme.typography.titleMedium)
                            Text(ble.status)
                            if (ble.active) {
                                TextButton(onClick = stop) { Text("Stop session") }
                            } else {
                                if (readiness == BluetoothReadiness.READY) {
                                    Button(onClick = { host(false) }) { Text("Host connection") }
                                }
                                Button(onClick = { find(false) }) { Text("Find host") }
                            }
                        }
                        if (!meshMode && ble.verified) {
                            TestMessageInput(ble.sendStatus, ble.sending, send)
                            ble.received?.let {
                                Text("Last received", style = MaterialTheme.typography.titleMedium)
                                Text(it)
                            }
                        } else if (!meshMode && ble.connected) {
                            ble.fingerprint?.let { fingerprint ->
                                Text("Compare the entire fingerprint on both screens. Confirm only if they match.")
                                SelectionContainer {
                                    Text(fingerprint, fontFamily = FontFamily.Monospace)
                                }
                                if (!ble.confirmedHere) {
                                    Button(onClick = confirmPeer, enabled = !ble.sending) {
                                        Text("Fingerprints match")
                                    }
                                }
                                ble.sendStatus?.let { Text(it) }
                            }
                        }
                    }
                }
                else -> Unit
            }
            if (meshAccepted) TextButton(onClick = declineMesh) { Text("Withdraw mesh participation") }
        }
    }
}

@Composable
private fun MeshConsent(accept: () -> Unit, decline: () -> Unit) {
    var declined by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Participate in the mesh", style = MaterialTheme.typography.titleMedium)
            Text("In mesh test mode your phone stores and forwards encrypted messages, receipts and public test probes over Bluetooth while a link is open. Routing IDs are visible to nearby peers.")
            Text("Accept to use OffGrid. Withdrawing stops connections and forwarding. Test records expire after 24 hours.")
            Button(onClick = accept) { Text("Accept and continue") }
            TextButton(onClick = { decline(); declined = true }) { Text("Not now") }
            if (declined) Text("Accept mesh participation to use OffGrid.")
        }
    }
}

@Composable
private fun TestMessageInput(status: String?, sending: Boolean, send: (String) -> Unit) {
    var draft by remember { mutableStateOf("") }
    val bytes = draft.encodeToByteArray().size
    OutlinedTextField(
        value = draft,
        onValueChange = { if (it.length <= MAX_TEXT_BYTES) draft = it },
        label = { Text("Test message") },
        supportingText = { Text("$bytes / $MAX_TEXT_BYTES UTF-8 bytes") },
        isError = bytes > MAX_TEXT_BYTES,
        maxLines = 3,
    )
    Button(
        onClick = { send(draft) },
        enabled = !sending && bytes in 1..MAX_TEXT_BYTES,
    ) { Text("Send test message") }
    TextButton(onClick = { draft = "Long test café 🌍 ".repeat(85).trimEnd() }) {
        Text("Use long sample")
    }
    status?.let { Text(it) }
}
