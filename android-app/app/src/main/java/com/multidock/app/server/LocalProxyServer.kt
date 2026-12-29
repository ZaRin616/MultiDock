package com.multidock.app.server

import com.multidock.app.security.AuthManager
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Authenticated HTTP CONNECT proxy running on Android so the PC can route traffic
 * through the phone's Wi-Fi or 4G/5G connection over USB (adb forward) or LAN.
 *
 * Security:
 * - Requires Proxy-Authorization: Basic validated in constant time.
 * - Blocks loopback and link-local destinations to prevent SSRF against the phone itself.
 */
class LocalProxyServer(
    val port: Int,
    private val authManager: AuthManager,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var pool: ExecutorService? = null

    val isRunning: Boolean
        get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val executor = Executors.newCachedThreadPool()
        pool = executor
        val socket = ServerSocket(port)
        serverSocket = socket
        executor.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    executor.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        pool?.shutdownNow()
        pool = null
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII))
            val out = sock.getOutputStream()

            val requestLine = reader.readLine() ?: return
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            if (!authManager.verifyProxyAuthorization(headers["proxy-authorization"])) {
                writeResponse(out, "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"MultiDock\"\r\n\r\n")
                return
            }

            val parts = requestLine.split(" ")
            if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) {
                writeResponse(out, "HTTP/1.1 405 Method Not Allowed\r\n\r\n")
                return
            }

            val hostPort = parts[1].split(":")
            val targetHost = hostPort.getOrNull(0)?.trim().orEmpty()
            val targetPort = hostPort.getOrNull(1)?.toIntOrNull() ?: 443
            if (targetHost.isEmpty() || targetPort !in 1..65535) {
                writeResponse(out, "HTTP/1.1 400 Bad Request\r\n\r\n")
                return
            }

            val resolved = runCatching { InetAddress.getByName(targetHost) }.getOrNull()
            if (resolved == null || isBlockedAddress(resolved)) {
                writeResponse(out, "HTTP/1.1 403 Forbidden\r\n\r\n")
                return
            }

            Socket(resolved, targetPort).use { upstream ->
                writeResponse(out, "HTTP/1.1 200 Connection Established\r\n\r\n")
                sock.soTimeout = 0
                val t1 = Thread { pipe(sock.getInputStream(), upstream.getOutputStream()) }
                val t2 = Thread { pipe(upstream.getInputStream(), out) }
                t1.start(); t2.start()
                t1.join(); t2.join()
            }
        }
    }

    private fun isBlockedAddress(addr: InetAddress): Boolean =
        addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress || addr.isMulticastAddress

    private fun pipe(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16_384)
        runCatching {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        }
    }

    private fun writeResponse(out: OutputStream, text: String) {
        out.write(text.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }
}
