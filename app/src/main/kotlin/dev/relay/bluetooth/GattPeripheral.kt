package dev.relay.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import dev.relay.transport.BleFrames
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The activity checks Nearby devices permission before starting a session and on resume.
@SuppressLint("MissingPermission")
internal class GattPeripheral(
    private val context: Context,
    private val manager: BluetoothManager,
    private val hostToken: ByteArray,
    private val serviceId: java.util.UUID,
) {
    private val events = Channel<() -> Unit>(64)
    private val registered = CompletableDeferred<Int>()
    private val advertised = CompletableDeferred<Unit>()
    private val subscribed = CompletableDeferred<Unit>()
    private var pendingNotification: CompletableDeferred<Int>? = null
    private var peer: BluetoothDevice? = null
    private val pendingMtus = mutableMapOf<BluetoothDevice, Int>()
    private var subscriptionDeadline: Job? = null
    private val link = GattTextLink(::notifyPeer)
    private lateinit var server: BluetoothGattServer

    private val tx = BluetoothGattCharacteristic(TX_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
    private val service = BluetoothGattService(serviceId, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        tx.addDescriptor(BluetoothGattDescriptor(CCCD_UUID, BluetoothGattDescriptor.PERMISSION_WRITE))
        addCharacteristic(tx)
        addCharacteristic(BluetoothGattCharacteristic(
            RX_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE,
        ))
        addCharacteristic(BluetoothGattCharacteristic(
            HOST_TOKEN_UUID, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ,
        ))
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertised.complete(Unit)
        }

        override fun onStartFailure(errorCode: Int) {
            advertised.completeExceptionally(BleFailure("BLE advertising failed ($errorCode)."))
        }
    }

    suspend fun run(onAdvertising: () -> Unit, exchange: suspend (GattTextLink) -> Unit): Unit = coroutineScope {
        val advertiser = manager.adapter?.bluetoothLeAdvertiser
            ?: throw BleFailure("BLE advertising is unavailable.")
        val dispatcher = launch { for (event in events) event() }
        val callback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                if (service.uuid == serviceId) registered.complete(status)
            }

            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = post {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) pendingMtus.remove(device)
                if (device == peer &&
                    (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED)
                ) {
                    subscriptionDeadline?.cancel()
                    peer = null
                    if (subscribed.isCompleted) {
                        pendingNotification?.completeExceptionally(BleFailure("Bluetooth link closed."))
                        link.close()
                    }
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = post {
                if (device == peer) link.mtu = mtu
                else if (pendingMtus.size < 8 || device in pendingMtus) pendingMtus[device] = mtu
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic,
            ) = post {
                // Android shares physical GATT links across client and server roles. Only
                // an actual request for our characteristic identifies an incoming app peer.
                if (peer == null && !subscribed.isCompleted && offset == 0 && characteristic.uuid == HOST_TOKEN_UUID) {
                    peer = device
                    link.mtu = pendingMtus.remove(device) ?: BleFrames.DEFAULT_MTU
                    subscriptionDeadline = launch {
                        delay(10_000)
                        if (!subscribed.isCompleted && peer == device) peer = null
                    }
                }
                if (device == peer && offset == 0 && characteristic.uuid == HOST_TOKEN_UUID) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, hostToken)
                } else {
                    respond(device, requestId, false)
                }
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
            ) = post {
                val valid = device == peer && descriptor.uuid == CCCD_UUID &&
                    descriptor.characteristic.uuid == TX_UUID && !preparedWrite && offset == 0
                val enable = valid && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                val disable = valid && value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
                val responded = responseNeeded && respond(device, requestId, enable || disable)
                if (responded && enable) {
                    subscriptionDeadline?.cancel()
                    subscribed.complete(Unit)
                } else if (responded && disable && subscribed.isCompleted) {
                    link.close()
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
            ) = post {
                val valid = device == peer && subscribed.isCompleted && characteristic.uuid == RX_UUID &&
                    !preparedWrite && offset == 0 && responseNeeded
                val accepted = valid && link.onFragment(value)
                val responded = responseNeeded && respond(device, requestId, accepted)
                if (valid && (!accepted || !responded)) link.close()
            }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) = post {
                if (device == peer) pendingNotification?.complete(status)
            }
        }
        try {
            server = manager.openGattServer(context, callback) ?: throw BleFailure("GATT server unavailable.")
            if (!server.addService(service)) throw BleFailure("Relay service could not register.")
            requireGattSuccess(registered.awaitBle("Service registration"), "Service registration")
            advertiser.startAdvertising(
                AdvertiseSettings.Builder().setConnectable(true)
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build(),
                AdvertiseData.Builder().addServiceUuid(ParcelUuid(serviceId)).build(),
                advertiseCallback,
            )
            advertised.awaitBle("Advertising")
            onAdvertising()
            subscribed.await()
            advertiser.stopAdvertising(advertiseCallback)
            exchange(link)
        } finally {
            subscriptionDeadline?.cancel()
            events.cancel()
            dispatcher.cancel()
            link.close()
            runCatching { advertiser.stopAdvertising(advertiseCallback) }
            if (::server.isInitialized) {
                peer?.let { runCatching { server.cancelConnection(it) } }
                server.close()
            }
        }
    }

    private fun post(event: () -> Unit) {
        val result = events.trySend(event)
        if (result.isFailure && !result.isClosed) events.close(BleFailure("Bluetooth callback queue is full."))
    }

    private fun respond(device: BluetoothDevice, requestId: Int, accepted: Boolean): Boolean =
        server.sendResponse(
            device, requestId,
            if (accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
            0, null,
        )

    private suspend fun notifyPeer(value: ByteArray) {
        val target = peer ?: throw BleFailure("Bluetooth peer disconnected.")
        val result = CompletableDeferred<Int>()
        pendingNotification = result
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                requireStarted(server.notifyCharacteristicChanged(target, tx, false, value), "GATT notification")
            } else {
                @Suppress("DEPRECATION")
                if (!tx.setValue(value) || !server.notifyCharacteristicChanged(target, tx, false)) {
                    throw BleFailure("GATT notification could not start.")
                }
            }
            requireGattSuccess(result.awaitBle("GATT notification"), "GATT notification")
        } finally {
            pendingNotification = null
        }
    }
}
