package com.multidock.app.modules

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class CastDevice(
    val id: String,
    val name: String,
    val host: String,
    val kind: String, // "roku", "android_tv", "dlna", "airplay"
    val subtitle: String,
)

/**
 * Discovers Smart TVs, Roku TVs, Android TV / Chromecast, TV Boxes, and Projectors on the local Wi-Fi
 * using parallel SSDP (UPnP/DLNA/Roku ECP) and Android NsdManager (mDNS) probes.
 */
class CastDiscovery(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val found = ConcurrentHashMap<String, CastDevice>()
    private val scanning = AtomicBoolean(false)
    private var nsdManager: NsdManager? = null
    private val activeListeners = mutableListOf<NsdManager.DiscoveryListener>()
    private var ssdpThread: Thread? = null

    fun getLocalWifiIp(): String {
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return ip
                        }
                    }
                }
            }
        }
        return "127.0.0.1"
    }

    fun startScan(
        durationMs: Long = 4500L,
        onUpdate: (List<CastDevice>) -> Unit,
        onDone: (List<CastDevice>) -> Unit,
    ) {
        stopScan()
        found.clear()
        scanning.set(true)

        val notify: () -> Unit = {
            val list = found.values.sortedWith(compareBy<CastDevice> { it.name.lowercase() })
            mainHandler.post { onUpdate(list) }
        }

        // 1) SSDP / UPnP discovery (Roku TV, Samsung/LG/TCL Smart TVs, DLNA TV Boxes & Projectors)
        ssdpThread = Thread({
            val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val multicastLock = runCatching {
                wifiMgr?.createMulticastLock("MultiDock-SSDP")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                sock.soTimeout = 400
                val group = InetAddress.getByName("239.255.255.250")
                val targets = listOf(
                    "roku:ecp",
                    "urn:schemas-upnp-org:device:MediaRenderer:1",
                    "urn:dial-multiscreen-org:service:dial:1",
                    "ssdp:all",
                )
                for (st in targets) {
                    val query = (
                        "M-SEARCH * HTTP/1.1\r\n" +
                            "HOST: 239.255.255.250:1900\r\n" +
                            "MAN: \"ssdp:discover\"\r\n" +
                            "MX: 2\r\n" +
                            "ST: $st\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                    runCatching { sock.send(DatagramPacket(query, query.size, group, 1900)) }
                }

                val buf = ByteArray(4096)
                val deadline = System.currentTimeMillis() + durationMs
                val seenLocations = HashSet<String>()
                while (scanning.get() && System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                    } catch (_: Exception) {
                        continue
                    }
                    val resp = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val ip = pkt.address?.hostAddress ?: continue
                    val location = parseHeader(resp, "LOCATION")
                    val stHeader = (parseHeader(resp, "ST") + " " + parseHeader(resp, "USN") + " " + parseHeader(resp, "SERVER")).lowercase()
                    val isRoku = stHeader.contains("roku")
                    val isRenderer = stHeader.contains("mediarenderer") || stHeader.contains("dial") || stHeader.contains("upnp")
                    if (!isRoku && !isRenderer) continue

                    val key = if (location.isNotBlank()) location else ip
                    if (!seenLocations.add(key)) continue

                    // Fetch friendlyName asynchronously from device XML so we show "43" AOC Roku TV" etc.
                    Thread({
                        val friendly = fetchFriendlyName(location, isRoku, ip)
                        val kind = if (isRoku) "roku" else "dlna"
                        val sub = if (isRoku) "Roku TV · $ip" else "Smart TV / DLNA · $ip"
                        val id = "ssdp:$ip:$kind"
                        found[id] = CastDevice(id, friendly, ip, kind, sub)
                        notify()
                    }, "MultiDock-SsdpMeta").start()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { sock?.close() }
                runCatching { multicastLock?.release() }
            }
        }, "MultiDock-SSDP").apply { start() }

        // 2) Android NsdManager mDNS discovery (Chromecast / Android TV / Google TV / AirPlay)
        runCatching {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            nsdManager = mgr
            if (mgr != null) {
                registerMdnsType(mgr, "_googlecast._tcp.", "android_tv", "Android TV / Cast", notify)
                registerMdnsType(mgr, "_airplay._tcp.", "airplay", "AirPlay", notify)
            }
        }

        mainHandler.postDelayed({
            stopScan()
            val finalList = found.values.sortedWith(compareBy<CastDevice> { it.name.lowercase() })
            onDone(finalList)
        }, durationMs + 250L)
    }

    @Suppress("DEPRECATION")
    private fun registerMdnsType(
        mgr: NsdManager,
        serviceType: String,
        kind: String,
        label: String,
        onFound: () -> Unit,
    ) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (!scanning.get()) return
                runCatching {
                    mgr.resolveService(
                        service,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                val ip = si.host?.hostAddress ?: return
                                val fnBytes = si.attributes["fn"]
                                val rawName = if (fnBytes != null && fnBytes.isNotEmpty()) {
                                    String(fnBytes, Charsets.UTF_8)
                                } else {
                                    si.serviceName
                                }
                                val cleanName = rawName.trim().ifBlank { label }
                                val id = "mdns:$ip:$kind"
                                found[id] = CastDevice(id, cleanName, ip, kind, "$label · $ip")
                                onFound()
                            }
                        },
                    )
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        activeListeners.add(listener)
        runCatching { mgr.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopScan() {
        scanning.set(false)
        ssdpThread?.interrupt()
        ssdpThread = null
        val mgr = nsdManager
        if (mgr != null) {
            for (l in activeListeners) {
                runCatching { mgr.stopServiceDiscovery(l) }
            }
        }
        activeListeners.clear()
    }

    private fun parseHeader(resp: String, name: String): String {
        val prefix = "$name:"
        for (line in resp.lineSequence()) {
            if (line.startsWith(prefix, ignoreCase = true)) {
                return line.substring(prefix.length).trim()
            }
        }
        return ""
    }

    private fun fetchFriendlyName(locationUrl: String, isRoku: Boolean, fallbackIp: String): String {
        val urlToRead = when {
            isRoku -> "http://$fallbackIp:8060/query/device-info"
            locationUrl.startsWith("http://") || locationUrl.startsWith("https://") -> locationUrl
            else -> return if (isRoku) "Roku TV ($fallbackIp)" else "Smart TV ($fallbackIp)"
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlToRead).openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 1500
            }
            val xml = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            val userDevName = extractXmlTag(xml, "user-device-name")
            val friendlyName = extractXmlTag(xml, "friendlyName")
            val modelName = extractXmlTag(xml, "model-name").ifBlank { extractXmlTag(xml, "modelName") }
            return when {
                userDevName.isNotBlank() -> userDevName
                friendlyName.isNotBlank() -> friendlyName
                modelName.isNotBlank() -> modelName
                isRoku -> "Roku TV ($fallbackIp)"
                else -> "Smart TV ($fallbackIp)"
            }
        } catch (_: Exception) {
            return if (isRoku) "Roku TV ($fallbackIp)" else "Smart TV ($fallbackIp)"
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun extractXmlTag(xml: String, tag: String): String {
        val open = "<$tag>"
        val close = "</$tag>"
        val start = xml.indexOf(open, ignoreCase = true)
        if (start < 0) return ""
        val end = xml.indexOf(close, start + open.length, ignoreCase = true)
        if (end < 0) return ""
        return xml.substring(start + open.length, end).trim()
    }
}
