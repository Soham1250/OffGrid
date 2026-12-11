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
import dev.relay.crypto.DirectEncryption
import dev.relay.crypto.DirectKeys
import dev.relay.crypto.MAX_TEXT_BYTES
import dev.relay.crypto.SecureProtocolException
import dev.relay.database.MeshRepository
import dev.relay.mesh.MeshProtocolException
import dev.relay.mesh.MeshSync
import dev.relay.mesh.nodeLabel
import dev.relay.transport.Transport.SendResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.UUID

internal data class DirectBleState(
    val status: String = "Choose a role to start.",
    val active: Boolean = false,
    val connected: Boolean = false,
    val peerId: Long? = null,
    val mtu: Int? = null,
    val lastSyncMs: Long? = null,
    val fingerprint: String? = null,
    val confirmedHere: Boolean = false,
    val verified: Boolean = false,
    val sending: Boolean = false,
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
    private var session: SecureConnection? = null

    private class SecureConnection(val link: GattTextLink, val encryption: DirectEncryption) {
        var nextSent = 0L
        var nextReceived = 0L
    }

    fun host(mesh: Boolean) = start("Starting BLE host…") { manager ->
        while (true) {
            var wasConnected = false
            try {
                GattPeripheral(context, manager, hostToken, if (mesh) MESH_SERVICE_UUID else SERVICE_UUID).run(
                    onAdvertising = { status(if (mesh) "Advertising mesh test over BLE…" else "Advertising OffGrid over BLE…") },
                    exchange = {
                        wasConnected = true
                        if (mesh) meshExchange(it, false) else exchange(it)
                    },
                )
            } catch (failure: BleFailure) {
                if (!wasConnected) throw failure
            }
            status("BLE link closed. Restarting BLE host…")
            delay(750)
        }
    }

    fun find(mesh: Boolean) = start("Scanning for a OffGrid host…") { manager ->
        val serviceId = if (mesh) MESH_SERVICE_UUID else SERVICE_UUID
        var expectedHost: ByteArray? = null
        val rejectedHosts = mutableSetOf<BluetoothDevice>()
        var failures = 0
        while (true) {
            try {
                val device = scan(manager, rejectedHosts, serviceId)
                status("Connecting to OffGrid host…")
                try {
                    GattCentral(context, serviceId).run(device, expectedHost) { connected, token ->
                        expectedHost = token
                        rejectedHosts.clear()
                        failures = 0
                        if (mesh) meshExchange(connected, true) else exchange(connected)
                    }
                } catch (_: UnexpectedBleHost) {
                    rejectedHosts.add(device)
                    throw BleFailure("Discovered a different OffGrid host.")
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
        mutableState.update { it.copy(received = null) }
    }

    fun endSession() {
        val running = job ?: return
        val connected = link
        if (connected == null) {
            stop()
        } else if (mutableState.value.connected) {
            mutableState.update { it.copy(status = "Ending BLE session…", connected = false, verified = false) }
            scope.launch {
                try {
                    connected.endSession()
                } finally {
                    running.cancel()
                }
            }
        }
    }

    fun confirmPeer() {
        if (!state.value.confirmedHere) submit(byteArrayOf())
    }

    fun send(text: String) {
        if (!state.value.verified) return
        val bytes = text.encodeToByteArray()
        if (bytes.size in 1..MAX_TEXT_BYTES) submit(bytes)
    }

    private fun submit(bytes: ByteArray) {
        val running = job ?: return
        val current = session ?: return
        if (!state.value.connected || state.value.sending) return
        mutableState.update { it.copy(sending = true, sendStatus = null) }
        scope.launch(running) {
            try {
                val sequence = current.nextSent
                val encrypted = withContext(Dispatchers.Default) { current.encryption.seal(sequence, bytes) }
                if (session !== current || !state.value.connected) return@launch
                when (current.link.send(encrypted)) {
                    SendResult.ACCEPTED -> {
                        current.nextSent++
                        if (sequence == 0L) publishVerification(current)
                        else mutableState.update { it.copy(sendStatus = "Encrypted message queued for Bluetooth.") }
                    }
                    SendResult.QUEUE_FULL ->
                        mutableState.update { it.copy(sendStatus = "Send queue is full. Try again shortly.") }
                    else -> mutableState.update { it.copy(sendStatus = "Unable to queue encrypted data.") }
                }
            } catch (_: SecureProtocolException) {
                mutableState.update { it.copy(sendStatus = "Unable to encrypt this message.") }
            } finally {
                if (session === current) mutableState.update { it.copy(sending = false) }
            }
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
            } catch (_: SecureProtocolException) {
                finalStatus = "Encrypted session verification failed. Start a new connection."
            } catch (_: SecurityException) {
                finalStatus = "Bluetooth permission is unavailable."
            } catch (_: android.database.sqlite.SQLiteException) {
                finalStatus = "Mesh storage unavailable. Session stopped."
            } finally {
                link = null
                mutableState.update {
                    DirectBleState(status = finalStatus)
                }
                job = null
            }
        }
        job?.start()
    }

    private suspend fun meshExchange(connected: GattTextLink, initiator: Boolean) {
        link = connected
        mutableState.update { it.copy(status = "Synchronizing test inventory…", connected = true) }
        try {
            val node = withContext(Dispatchers.IO) { MeshRepository.node(context) }
            MeshSync(node, connected).use { sync ->
                connected.exchange {
                    var previous: Long? = null
                    while (true) {
                        val peer = sync.round(initiator, previous)
                        previous = peer
                        mutableState.update { it.copy(
                            status = "Mesh inventory synchronized with " + nodeLabel(peer),
                            peerId = peer, mtu = connected.mtu, lastSyncMs = System.currentTimeMillis(),
                        ) }
                        delay(4_000)
                    }
                }
            }
        } catch (_: MeshProtocolException) {
            throw BleFailure("Mesh exchange ended or the peer sent invalid test data.")
        } finally {
            link = null
            mutableState.update { it.copy(connected = false, peerId = null, mtu = null, lastSyncMs = null) }
        }
    }

    private suspend fun exchange(connected: GattTextLink) {
        link = connected
        mutableState.update { it.copy(status = "Preparing encryption keys…", connected = true) }
        try {
            connected.exchange runSession@{
                val keys = withContext(Dispatchers.Default) { DirectKeys.generate() }
                if (connected.send(keys.offer()) != SendResult.ACCEPTED) return@runSession
                val offer = withTimeoutOrNull(90_000) { connected.receive() ?: byteArrayOf() }
                    ?: throw SecureProtocolException()
                if (offer.isEmpty()) return@runSession
                val encryption = withContext(Dispatchers.Default) { keys.pairWith(offer) }
                val current = SecureConnection(connected, encryption)
                session = current
                mutableState.update { it.copy(status = "Verify this connection", fingerprint = encryption.fingerprint) }
                val confirmation = withTimeoutOrNull(180_000) { connected.receive() ?: byteArrayOf() }
                    ?: throw SecureProtocolException()
                if (confirmation.isEmpty()) return@runSession
                withContext(Dispatchers.Default) { encryption.open(confirmation, 0) }
                current.nextReceived = 1
                publishVerification(current)
                while (true) {
                    val frame = connected.receive() ?: break
                    if (!state.value.verified) throw SecureProtocolException()
                    val sequence = current.nextReceived
                    val text = withContext(Dispatchers.Default) {
                        encryption.open(frame, sequence).decodeToString()
                    }
                    current.nextReceived++
                    mutableState.update { it.copy(received = text) }
                }
            }
        } finally {
            session = null
            link = null
            mutableState.update { DirectBleState(status = it.status, active = it.active) }
        }
    }

    private fun publishVerification(current: SecureConnection) {
        val local = current.nextSent > 0
        val verified = local && current.nextReceived > 0
        mutableState.update {
            it.copy(
                confirmedHere = local,
                verified = verified,
                status = when {
                    verified -> "Encrypted connection ready"
                    local -> "Waiting for the other device to confirm…"
                    else -> "Verify this connection"
                },
            )
        }
    }

    private fun status(text: String) {
        mutableState.update { it.copy(status = text) }
    }

    private suspend fun scan(manager: BluetoothManager, rejectedHosts: Set<BluetoothDevice>, serviceId: UUID): BluetoothDevice {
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
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceId)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        try {
            return found.awaitBle("Relay discovery", timeoutMs = 12_000)
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }
}
