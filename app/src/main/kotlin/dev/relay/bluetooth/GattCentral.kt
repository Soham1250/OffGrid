package dev.relay.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred

// The activity checks Nearby devices permission before starting a session and on resume.
@SuppressLint("MissingPermission")
internal class GattCentral(private val context: Context, private val serviceId: java.util.UUID) {
    private enum class Operation { DISCOVER, MTU, READ_HOST, SUBSCRIBE, WRITE }

    private val connection = CompletableDeferred<Unit>()
    private var disconnected = false
    private var pending: Pair<Operation, CompletableDeferred<Int>>? = null
    private lateinit var gatt: BluetoothGatt
    private lateinit var rx: BluetoothGattCharacteristic
    private val link = GattTextLink(::write)
    private var hostToken: ByteArray? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                connection.complete(Unit)
            } else if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                disconnected = true
                val failure = BleFailure("Bluetooth link closed ($status).")
                connection.completeExceptionally(failure)
                pending?.second?.completeExceptionally(failure)
                link.close()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            complete(Operation.DISCOVER, status)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) link.mtu = mtu
            complete(Operation.MTU, status)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == CCCD_UUID && descriptor.characteristic.uuid == TX_UUID) {
                complete(Operation.SUBSCRIBE, status)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int,
        ) {
            if (characteristic.uuid != HOST_TOKEN_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS && value.size == HOST_TOKEN_BYTES) hostToken = value.copyOf()
            complete(Operation.READ_HOST, status)
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int,
        ) {
            if (Build.VERSION.SDK_INT < 33) {
                onCharacteristicRead(gatt, characteristic, characteristic.value ?: byteArrayOf(), status)
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (characteristic.uuid == RX_UUID) complete(Operation.WRITE, status)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray,
        ) {
            if (characteristic.uuid == TX_UUID && !link.onFragment(value)) link.close()
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                onCharacteristicChanged(gatt, characteristic, characteristic.value ?: return)
            }
        }
    }

    suspend fun run(
        device: BluetoothDevice,
        expectedHost: ByteArray?,
        exchange: suspend (GattTextLink, ByteArray) -> Unit,
    ) {
        gatt = device.connectGatt(
            context, false, callback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK,
            Handler(Looper.getMainLooper()),
        ) ?: throw BleFailure("Bluetooth could not open a GATT connection.")
        try {
            connection.awaitBle("Connection")
            requireGattSuccess(operation(Operation.DISCOVER) {
                if (!gatt.discoverServices()) throw BleFailure("Service discovery could not start.")
            }, "Service discovery")

            val service = gatt.getService(serviceId) ?: throw BleFailure("Relay service is missing.")
            val host = service.getCharacteristic(HOST_TOKEN_UUID) ?: throw BleFailure("Relay host token is missing.")
            val tx = service.getCharacteristic(TX_UUID) ?: throw BleFailure("Relay TX is missing.")
            rx = service.getCharacteristic(RX_UUID) ?: throw BleFailure("Relay RX is missing.")
            val descriptor = tx.getDescriptor(CCCD_UUID) ?: throw BleFailure("Relay subscription is missing.")

            // A rejected MTU request leaves the link on the standard ATT MTU.
            operation(Operation.MTU) {
                if (!gatt.requestMtu(247)) complete(Operation.MTU, BluetoothGatt.GATT_FAILURE)
            }
            requireGattSuccess(operation(Operation.READ_HOST) {
                if (!gatt.readCharacteristic(host)) throw BleFailure("Host token read could not start.")
            }, "Host token read")
            val token = hostToken ?: throw BleFailure("Relay host token is invalid.")
            if (expectedHost != null && !expectedHost.contentEquals(token)) throw UnexpectedBleHost()
            if (!gatt.setCharacteristicNotification(tx, true)) {
                throw BleFailure("Local notification subscription failed.")
            }
            requireGattSuccess(operation(Operation.SUBSCRIBE) {
                subscribe(descriptor)
            }, "Notification subscription")
            if (disconnected) throw BleFailure("Bluetooth link closed during setup.")
            exchange(link, token)
        } finally {
            link.close()
            runCatching { gatt.disconnect() }
            gatt.close()
        }
    }

    private fun subscribe(descriptor: BluetoothGattDescriptor) {
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) {
            requireStarted(gatt.writeDescriptor(descriptor, value), "Notification subscription")
        } else {
            @Suppress("DEPRECATION")
            if (!descriptor.setValue(value) || !gatt.writeDescriptor(descriptor)) {
                throw BleFailure("Notification subscription could not start.")
            }
        }
    }

    private suspend fun write(value: ByteArray) {
        requireGattSuccess(operation(Operation.WRITE) {
            if (Build.VERSION.SDK_INT >= 33) {
                requireStarted(
                    gatt.writeCharacteristic(rx, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT),
                    "GATT write",
                )
            } else {
                @Suppress("DEPRECATION")
                if (!rx.setValue(value) || !gatt.writeCharacteristic(rx)) {
                    throw BleFailure("GATT write could not start.")
                }
            }
        }, "GATT write")
    }

    private suspend fun operation(kind: Operation, start: () -> Unit): Int {
        if (disconnected) throw BleFailure("Bluetooth link closed.")
        val result = CompletableDeferred<Int>()
        pending = kind to result
        try {
            start()
            return result.awaitBle(kind.name.lowercase())
        } finally {
            pending = null
        }
    }

    private fun complete(kind: Operation, status: Int) {
        val request = pending ?: return
        if (request.first == kind) request.second.complete(status)
    }
}
