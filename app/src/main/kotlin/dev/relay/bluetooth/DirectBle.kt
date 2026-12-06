package dev.relay.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import dev.relay.transport.Transport.SendResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.UUID

internal data class DirectBleState(
    val status: String = "Choose a role to start.",
    val active: Boolean = false,
    val connected: Boolean = false,
    val received: String? = null,
    val sendStatus: String? = null,
)

// One user-selected role and one peer for the duration of the visible activity.
@SuppressLint("MissingPermission")
internal class DirectBle(private val context: Context, private val scope: CoroutineScope) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val hostToken = UUID.randomUUID().let {
        ByteBuffer.allocate(HOST_TOKEN_BYTES).putLong(it.mostSignificantBits).putLong(it.leastSignificantBits).array()
    }
    private val mutableState = MutableStateFlow(DirectBleState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var link: GattTextLink? = null

    fun host() = start("Starting BLE host…") { manager ->
        while (true) {
            var wasConnected = false
            try {
                GattPeripheral(context, manager, hostToken).run(
                    onAdvertising = { status("Advertising Relay over BLE…") },
                    exchange = {
                        wasConnected = true
                        exchange(it)
                    },
                )
            } catch (failure: BleFailure) {
                if (!wasConnected) throw failure
            }
            status("BLE link closed. Restarting BLE host…")
            delay(750)
        }
    }

    fun find() = start("Scanning for a Relay host…") { manager ->
        var expectedHost: ByteArray? = null
        val rejectedHosts = mutableSetOf<BluetoothDevice>()
        var failures = 0
        while (true) {
            try {
                val device = scan(manager, rejectedHosts)
                status("Connecting to Relay host…")
                try {
                    GattCentral(context).run(device, expectedHost) { connected, token ->
                        expectedHost = token
                        rejectedHosts.clear()
                        failures = 0
                        exchange(connected)
                    }
                } catch (_: UnexpectedBleHost) {
                    rejectedHosts.add(device)
                    throw BleFailure("Discovered a different Relay host.")
                }
            } catch (failure: BleFailure) {
                if (failures == 3 || (failures == 0 && expectedHost == null)) throw failure
            }
            failures++
            status("BLE link unavailable. Reconnecting (attempt $failures of 3)…")
            delay(750L shl (failures - 1))
        }
    }

    fun stop() {
        job?.cancel()
        link?.close()
    }

    fun endSession() {
        val running = job ?: return
        val connected = link
        if (connected == null) {
            stop()
        } else if (mutableState.value.connected) {
            mutableState.update { it.copy(status = "Ending BLE session…", connected = false) }
            scope.launch {
                try {
                    connected.endSession()
                } finally {
                    running.cancel()
                }
            }
        }
    }

    fun send(text: String) {
        val bytes = text.encodeToByteArray()
        val result = link?.send(bytes) ?: SendResult.CLOSED
        mutableState.update { current ->
            current.copy(sendStatus = when (result) {
                SendResult.ACCEPTED -> "Queued for Bluetooth."
                SendResult.INVALID_SIZE -> "Enter 1–$MAX_TEST_TEXT_BYTES UTF-8 bytes."
                SendResult.QUEUE_FULL -> "Send queue is full."
                SendResult.CLOSED -> "Bluetooth link is closed."
            })
        }
    }

    private fun start(initialStatus: String, run: suspend (BluetoothManager) -> Unit) {
        if (job != null) return
        mutableState.value = DirectBleState(initialStatus, active = true)
        job = scope.launch(start = CoroutineStart.LAZY) {
            var finalStatus = "Session stopped."
            try {
                run(manager ?: throw BleFailure("Bluetooth adapter is unavailable."))
            } catch (failure: BleFailure) {
                finalStatus = failure.message ?: "Bluetooth session failed."
            } catch (_: SecurityException) {
                finalStatus = "Bluetooth permission is unavailable."
            } finally {
                link = null
                mutableState.update {
                    it.copy(status = finalStatus, active = false, connected = false, sendStatus = null)
                }
                job = null
            }
        }
        job?.start()
    }

    private suspend fun exchange(connected: GattTextLink) {
        link = connected
        mutableState.update { it.copy(status = "Connected over BLE", connected = true, sendStatus = null) }
        try {
            connected.exchange { text -> mutableState.update { it.copy(received = text) } }
        } finally {
            link = null
            mutableState.update { it.copy(connected = false, sendStatus = null) }
        }
    }

    private fun status(text: String) {
        mutableState.update { it.copy(status = text) }
    }

    private suspend fun scan(manager: BluetoothManager, rejectedHosts: Set<BluetoothDevice>): BluetoothDevice {
        val scanner = manager.adapter?.bluetoothLeScanner ?: throw BleFailure("BLE scanning is unavailable.")
        val found = CompletableDeferred<BluetoothDevice>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.isConnectable && result.device !in rejectedHosts) {
                    found.complete(result.device)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                found.completeExceptionally(BleFailure("BLE scan failed ($errorCode)."))
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        try {
            return found.awaitBle("Relay discovery", timeoutMs = 12_000)
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }
}
