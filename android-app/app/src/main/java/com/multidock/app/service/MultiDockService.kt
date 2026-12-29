package com.multidock.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.multidock.app.modules.AudioModule
import com.multidock.app.modules.BluetoothModule
import com.multidock.app.modules.GamepadModule
import com.multidock.app.modules.ModuleRegistry
import com.multidock.app.modules.NetworkModule
import com.multidock.app.modules.ScreenModule
import com.multidock.app.modules.UsbXInputDriver
import com.multidock.app.security.AuthManager
import com.multidock.app.server.AudioSinkServer
import com.multidock.app.server.ControlWebSocketServer
import com.multidock.app.server.LanBeacon
import com.multidock.app.server.LocalProxyServer
import org.json.JSONObject

class MultiDockService : Service() {
    companion object {
        const val CHANNEL_ID = "multidock_service_channel"
        const val NOTIFICATION_ID = 1001
        const val CONTROL_PORT = 8765
        const val PROXY_PORT = 8766
        const val AUDIO_PORT = 8767

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var authManager: AuthManager? = null
            private set

        @Volatile
        var activeScreenUrl: String? = null
            private set

        @Volatile
        var activeScreenMonitor: String = ""
            private set

        @Volatile
        private var activeWsServer: ControlWebSocketServer? = null

        @Volatile
        var pairConfirmListener: ((clientName: String, code: String, callback: (Boolean) -> Unit) -> Unit)? = null

        @Volatile
        var screenStateListener: ((url: String?, monitor: String) -> Unit)? = null

        @Volatile
        var usbXInputDriver: UsbXInputDriver? = null
            private set

        fun sendEventToPc(module: String, action: String, payload: JSONObject = JSONObject()) {
            activeWsServer?.broadcastEvent(module, action, payload)
        }

        fun sendBinaryToPc(data: ByteArray) {
            activeWsServer?.broadcastBinary(data)
        }
    }

    private var registry: ModuleRegistry? = null
    private var wsServer: ControlWebSocketServer? = null
    private var beacon: LanBeacon? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgsType)

        if (isRunning) return START_STICKY

        val auth = AuthManager(applicationContext)
        authManager = auth
        val proxy = LocalProxyServer(PROXY_PORT, auth)
        val audioSink = AudioSinkServer(AUDIO_PORT)
        val usbPad = UsbXInputDriver(applicationContext).apply { start() }
        usbXInputDriver = usbPad

        val reg = ModuleRegistry().apply {
            register(NetworkModule(applicationContext, proxy))
            register(BluetoothModule(applicationContext))
            register(AudioModule(applicationContext, audioSink))
            register(GamepadModule(usbPad))
            register(
                ScreenModule { url, mon ->
                    activeScreenUrl = url
                    activeScreenMonitor = mon
                    screenStateListener?.invoke(url, mon)
                }
            )
        }
        registry = reg

        val server = ControlWebSocketServer(CONTROL_PORT, auth, reg) { clientName, code, callback ->
            val listener = pairConfirmListener
            if (listener != null) listener(clientName, code, callback) else callback(false)
        }.apply {
            isReuseAddr = true
            start()
        }
        wsServer = server
        activeWsServer = server

        beacon = LanBeacon(CONTROL_PORT).apply { start() }
        isRunning = true
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        activeScreenUrl = null
        activeScreenMonitor = ""
        beacon?.stop()
        beacon = null
        usbXInputDriver?.stop()
        usbXInputDriver = null
        activeWsServer = null
        runCatching { wsServer?.stop(1000) }
        registry?.stopAll()
        wsServer = null
        registry = null
        authManager = null
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MultiDock",
                NotificationManager.IMPORTANCE_LOW,
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MultiDock ativo")
            .setContentText("Pronto para conexão com o computador")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
}
