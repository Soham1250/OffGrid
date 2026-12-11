package dev.relay

import android.app.*
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.relay.bluetooth.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class MeshSession(
    val incoming: DirectBleState = DirectBleState(),
    val outgoing: DirectBleState = DirectBleState(),
    val running: Boolean = false,
)

class MeshService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val incoming by lazy { DirectBle(this, scope) }
    private val outgoing by lazy { DirectBle(this, scope) }
    private var promoted = false
    private val radio = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!checkBluetoothReadiness().canConnect()) shutdown()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(radio, filter, RECEIVER_EXPORTED)
        else registerReceiver(radio, filter)
        scope.launch {
            combine(incoming.state, outgoing.state) { host, client -> MeshSession(host, client, promoted) }
                .collect { snapshot ->
                    state.value = snapshot
                    if (promoted && !incoming.state.value.active && !outgoing.state.value.active) shutdown()
                }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ready = checkBluetoothReadiness()
        val consent = getSharedPreferences("relay_onboarding", MODE_PRIVATE).getBoolean("accept_mesh_forwarding_v3", false)
        when {
            !ready.canConnect() || !consent || intent?.action == STOP -> shutdown()
            intent?.action == HOST || intent?.action == FIND -> {
                try {
                    startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                    promoted = true
                    if (intent.action == FIND) outgoing.find(true)
                    else if (ready == BluetoothReadiness.READY) incoming.host(true)
                    if (!incoming.state.value.active && !outgoing.state.value.active) shutdown()
                } catch (_: SecurityException) { shutdown() }
                  catch (_: ForegroundServiceStartNotAllowedException) { shutdown() }
            }
            intent?.action == STOP_HOST -> incoming.endSession()
            intent?.action == STOP_FIND -> outgoing.endSession()
            else -> shutdown()
        }
        if (!promoted) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("mesh", "Bluetooth mesh", NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val stop = PendingIntent.getService(this, 1, Intent(this, MeshService::class.java).setAction(STOP), flags)
        return Notification.Builder(this, "mesh")
            .setSmallIcon(R.drawable.ic_mesh_notification)
            .setContentTitle("OffGrid mesh is active")
            .setContentText("Bluetooth forwarding continues with the screen off.")
            .setContentIntent(PendingIntent.getActivity(this, 0, open, flags))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop mesh", stop).build())
            .build()
    }

    private fun shutdown() {
        promoted = false
        incoming.stop()
        outgoing.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        unregisterReceiver(radio)
        scope.cancel()
        state.value = MeshSession(incoming.state.value.copy(active = false, connected = false, peerId = null),
            outgoing.state.value.copy(active = false, connected = false, peerId = null))
        super.onDestroy()
    }

    internal companion object {
        const val HOST = "host"
        const val FIND = "find"
        const val STOP_HOST = "stop-host"
        const val STOP_FIND = "stop-find"
        const val STOP = "stop"
        val state = MutableStateFlow(MeshSession())
    }
}
