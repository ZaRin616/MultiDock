package com.multidock.app.server

import android.os.Build
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Announces MultiDock presence on the local Wi-Fi network (UDP 8764) so the PC
 * can discover the phone automatically without typing IP addresses.
 */
class LanBeacon(private val controlPort: Int = 8765) {
    private var scheduler: ScheduledExecutorService? = null

    fun start() {
        if (scheduler != null) return
        val exec = Executors.newSingleThreadScheduledExecutor()
        scheduler = exec
        val payload = JSONObject()
            .put("service", "multidock")
            .put("port", controlPort)
            .put("device", Build.MODEL)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        exec.scheduleWithFixedDelay({
            runCatching {
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    val packet = DatagramPacket(
                        payload,
                        payload.size,
                        InetAddress.getByName("255.255.255.255"),
                        8764,
                    )
                    sock.send(packet)
                }
            }
        }, 0, 4, TimeUnit.SECONDS)
    }

    fun stop() {
        scheduler?.shutdownNow()
        scheduler = null
    }
}
