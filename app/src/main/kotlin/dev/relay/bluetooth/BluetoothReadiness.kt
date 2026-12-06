package dev.relay.bluetooth

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager

internal val nearbyPermissions = arrayOf(
    Manifest.permission.BLUETOOTH_SCAN,
    Manifest.permission.BLUETOOTH_ADVERTISE,
    Manifest.permission.BLUETOOTH_CONNECT,
)

internal enum class BluetoothReadiness {
    CHECKING,
    NO_BLE,
    NO_ADAPTER,
    NEEDS_PERMISSIONS,
    BLUETOOTH_OFF,
    NO_ADVERTISING,
    READY,
}

internal fun Context.checkBluetoothReadiness(): BluetoothReadiness {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
        return BluetoothReadiness.NO_BLE
    }
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        ?: return BluetoothReadiness.NO_ADAPTER

    if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED
    ) {
        return BluetoothReadiness.NEEDS_PERMISSIONS
    }

    return try {
        when {
            !adapter.isEnabled -> BluetoothReadiness.BLUETOOTH_OFF
            !adapter.isMultipleAdvertisementSupported -> BluetoothReadiness.NO_ADVERTISING
            else -> BluetoothReadiness.READY
        }
    } catch (_: SecurityException) {
        // Permission can be revoked between the check and the adapter call.
        BluetoothReadiness.NEEDS_PERMISSIONS
    }
}
