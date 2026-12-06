package dev.relay

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.relay.bluetooth.BluetoothReadiness
import dev.relay.bluetooth.DirectBle
import dev.relay.bluetooth.DirectBleState
import dev.relay.bluetooth.MAX_TEST_TEXT_BYTES
import dev.relay.bluetooth.checkBluetoothReadiness
import dev.relay.bluetooth.nearbyPermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

class MainActivity : ComponentActivity() {
    private val bluetoothScope = CoroutineScope(Dispatchers.Main.immediate)
    private val directBle by lazy { DirectBle(applicationContext, bluetoothScope) }
    private var readiness by mutableStateOf(BluetoothReadiness.CHECKING)
    private val permissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshReadiness() }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) refreshReadiness()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                StatusScreen(
                    readiness = readiness,
                    ble = directBle.state.collectAsState().value,
                    host = directBle::host,
                    find = directBle::find,
                    stop = directBle::endSession,
                    send = directBle::send,
                    requestPermissions = ::requestNearbyPermissions,
                    openAppSettings = {
                        startActivity(Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null),
                        ))
                    },
                    openBluetoothSettings = {
                        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    },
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

    private fun refreshReadiness() {
        readiness = checkBluetoothReadiness()
        if (readiness != BluetoothReadiness.READY && readiness != BluetoothReadiness.NO_ADVERTISING) {
            directBle.stop()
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

@Composable
private fun StatusScreen(
    readiness: BluetoothReadiness,
    ble: DirectBleState,
    host: () -> Unit,
    find: () -> Unit,
    stop: () -> Unit,
    send: (String) -> Unit,
    requestPermissions: () -> Unit,
    openAppSettings: () -> Unit,
    openBluetoothSettings: () -> Unit,
) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Relay", style = MaterialTheme.typography.headlineLarge)
            Text("Direct Bluetooth test", style = MaterialTheme.typography.titleLarge)
            Text(
                "Developer prototype. Test text is sent as plaintext. Use test data only.",
                color = MaterialTheme.colorScheme.error,
            )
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
                    Button(onClick = openBluetoothSettings) { Text("Open Bluetooth settings") }
                }
                BluetoothReadiness.READY, BluetoothReadiness.NO_ADVERTISING -> {
                    Text(ble.status)
                    if (ble.active) {
                        Button(onClick = stop) { Text("Stop session") }
                    } else {
                        if (readiness == BluetoothReadiness.READY) {
                            Button(onClick = host) { Text("Host connection") }
                        }
                        Button(onClick = find) { Text("Find host") }
                    }
                    if (ble.connected) TestMessageInput(ble.sendStatus, send)
                    ble.received?.let {
                        Text("Last received", style = MaterialTheme.typography.titleMedium)
                        Text(it)
                    }
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun TestMessageInput(status: String?, send: (String) -> Unit) {
    var draft by remember { mutableStateOf("") }
    val bytes = draft.encodeToByteArray().size
    OutlinedTextField(
        value = draft,
        onValueChange = { if (it.length <= MAX_TEST_TEXT_BYTES) draft = it },
        label = { Text("Test message") },
        supportingText = { Text("$bytes / $MAX_TEST_TEXT_BYTES UTF-8 bytes") },
        isError = bytes > MAX_TEST_TEXT_BYTES,
        maxLines = 3,
    )
    Button(
        onClick = { send(draft) },
        enabled = bytes in 1..MAX_TEST_TEXT_BYTES,
    ) { Text("Send test message") }
    TextButton(onClick = { draft = "Long test café 🌍 ".repeat(85).trimEnd() }) {
        Text("Use long sample")
    }
    status?.let { Text(it) }
}
