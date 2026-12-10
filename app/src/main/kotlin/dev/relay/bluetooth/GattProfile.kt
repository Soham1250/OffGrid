package dev.relay.bluetooth

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothStatusCodes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal val SERVICE_UUID: UUID = UUID.fromString("76ab4e92-6de7-4a28-9a65-70172ed85277")
internal val MESH_SERVICE_UUID: UUID = UUID.fromString("76ab4e92-6de7-4a28-9a65-70172ed8527b")
internal val RX_UUID: UUID = UUID.fromString("76ab4e92-6de7-4a28-9a65-70172ed85278")
internal val TX_UUID: UUID = UUID.fromString("76ab4e92-6de7-4a28-9a65-70172ed85279")
internal val HOST_TOKEN_UUID: UUID = UUID.fromString("76ab4e92-6de7-4a28-9a65-70172ed8527a")
internal val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
internal const val HOST_TOKEN_BYTES = 16

internal class UnexpectedBleHost : Exception()

internal suspend fun <T> CompletableDeferred<T>.awaitBle(
    operation: String,
    timeoutMs: Long = 8_000,
): T = withTimeoutOrNull(timeoutMs) { await() } ?: throw BleFailure("$operation timed out.")

internal fun requireGattSuccess(status: Int, operation: String) {
    if (status != BluetoothGatt.GATT_SUCCESS) throw BleFailure("$operation failed ($status).")
}

internal fun requireStarted(status: Int, operation: String) {
    if (status != BluetoothStatusCodes.SUCCESS) throw BleFailure("$operation could not start ($status).")
}
