package com.multidock.app.modules

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import com.multidock.app.server.LocalProxyServer
import org.json.JSONObject

/**
 * Network / Wi-Fi adapter replacement module:
 * - Reports active phone connectivity (Wi-Fi / Cellular / None).
 * - Controls the authenticated HTTP CONNECT proxy (port 8766).
 * - Opens native Android USB Tethering settings for 1-tap RNDIS network adapter mode.
 */
class NetworkModule(
    private val context: Context,
    private val proxyServer: LocalProxyServer,
) : HubModule {
    override val name: String = "network"

    override fun handle(
        action: String,
        payload: JSONObject,
        emitEvent: (String, JSONObject) -> Unit,
    ): JSONObject = when (action) {
        "status" -> currentStatus()
        "proxy.start" -> {
            proxyServer.start()
            currentStatus()
        }
        "proxy.stop" -> {
            proxyServer.stop()
            currentStatus()
        }
        "tethering.open_settings" -> {
            val intent = Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            JSONObject().put("opened", true)
        }
        else -> throw IllegalArgumentException("Unknown network action: $action")
    }

    override fun stop() {
        proxyServer.stop()
    }

    private fun currentStatus(): JSONObject {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val transport = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        return JSONObject()
            .put("transport", transport)
            .put("proxy_running", proxyServer.isRunning)
            .put("proxy_port", proxyServer.port)
    }
}
