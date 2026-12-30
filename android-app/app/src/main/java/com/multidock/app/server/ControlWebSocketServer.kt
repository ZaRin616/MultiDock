package com.multidock.app.server

import android.os.Build
import com.multidock.app.modules.ModuleRegistry
import com.multidock.app.protocol.Envelope
import com.multidock.app.security.AuthManager
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Authenticated WebSocket control server (port 8765).
 * Supports both HMAC-SHA256 challenge-response (paired PCs) and interactive
 * 6-digit code pairing with explicit user confirmation on the phone.
 */
class ControlWebSocketServer(
    port: Int,
    private val authManager: AuthManager,
    private val registry: ModuleRegistry,
    private val onPairConfirm: (clientName: String, code: String, callback: (Boolean) -> Unit) -> Unit,
    private val onConnectionCountChanged: (Int) -> Unit = {},
) : WebSocketServer(InetSocketAddress(port)) {

    private val pendingNonces = ConcurrentHashMap<WebSocket, String>()
    private val authenticated = ConcurrentHashMap.newKeySet<WebSocket>()

    override fun onStart() {
        isTcpNoDelay = true
        connectionLostTimeout = 30
    }

    fun broadcastBinary(data: ByteArray) {
        for (conn in authenticated) {
            if (conn.isOpen) {
                runCatching { conn.send(data) }
            }
        }
    }

    fun broadcastEvent(module: String, action: String, payload: JSONObject = JSONObject()) {
        val push = Envelope(
            id = UUID.randomUUID().toString().take(16),
            module = module,
            action = action,
            payload = payload,
        ).toJson()
        for (conn in authenticated) {
            if (conn.isOpen) {
                runCatching { conn.send(push) }
            }
        }
    }

    fun connectedClientCount(): Int = authenticated.count { it.isOpen }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val nonce = authManager.generateNonce()
        pendingNonces[conn] = nonce
        val challenge = Envelope(
            id = "auth-1",
            module = "auth",
            action = "challenge",
            payload = JSONObject().put("nonce", nonce),
        )
        conn.send(challenge.toJson())
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val env = try {
            Envelope.parse(message)
        } catch (e: Exception) {
            conn.close(4000, "Invalid protocol envelope")
            return
        }

        if (!authenticated.contains(conn)) {
            handleAuth(conn, env)
            return
        }

        if (env.module == "core") {
            handleCore(conn, env)
            return
        }

        val module = registry.get(env.module)
        if (module == null) {
            sendReply(conn, env, ok = false, error = "Module not available: ${env.module}")
            return
        }

        try {
            val result = module.handle(env.action, env.payload) { eventAction, eventPayload ->
                if (conn.isOpen && authenticated.contains(conn)) {
                    val push = Envelope(
                        id = UUID.randomUUID().toString().take(16),
                        module = env.module,
                        action = eventAction,
                        payload = eventPayload,
                    )
                    conn.send(push.toJson())
                }
            }
            sendReply(conn, env, ok = true, payload = result)
        } catch (e: Exception) {
            sendReply(conn, env, ok = false, error = e.message ?: "Module execution failed")
        }
    }

    private fun handleAuth(conn: WebSocket, env: Envelope) {
        val nonce = pendingNonces.remove(conn)
        if (nonce == null || env.module != "auth") {
            conn.close(4001, "Unauthorized")
            return
        }

        when (env.action) {
            "response" -> {
                val proof = env.payload.optString("proof", "")
                if (!authManager.verifyProof(nonce, proof)) {
                    conn.close(4001, "Invalid pairing token")
                    return
                }
                authenticated.add(conn)
                onConnectionCountChanged(connectedClientCount())
                val info = JSONObject()
                    .put("device", Build.MODEL)
                    .put("modules", JSONArray(registry.names()))
                conn.send(
                    Envelope(
                        id = env.id,
                        module = "auth",
                        action = "ok",
                        ok = true,
                        payload = info,
                    ).toJson()
                )
            }

            "pair_request" -> {
                val code = env.payload.optString("code", "").trim()
                val clientName = env.payload.optString("client_name", "PC").take(64)
                if (!authManager.verifyPairingCode(code)) {
                    conn.send(
                        Envelope(
                            id = env.id,
                            module = "auth",
                            action = "pair_error",
                            ok = false,
                            error = "Código inválido ou expirado. Toque em 'Parear PC' no celular.",
                        ).toJson()
                    )
                    conn.close(4001, "Invalid pairing code")
                    return
                }
                onPairConfirm(clientName, code) { approved ->
                    if (!conn.isOpen) return@onPairConfirm
                    if (!approved) {
                        conn.send(
                            Envelope(
                                id = env.id,
                                module = "auth",
                                action = "pair_error",
                                ok = false,
                                error = "Pareamento recusado no celular.",
                            ).toJson()
                        )
                        conn.close(4001, "Pairing rejected")
                        return@onPairConfirm
                    }
                    authenticated.add(conn)
                onConnectionCountChanged(connectedClientCount())
                    val info = JSONObject()
                        .put("device", Build.MODEL)
                        .put("token", authManager.pairingToken)
                        .put("modules", JSONArray(registry.names()))
                    conn.send(
                        Envelope(
                            id = env.id,
                            module = "auth",
                            action = "pair_ok",
                            ok = true,
                            payload = info,
                        ).toJson()
                    )
                }
            }

            else -> conn.close(4001, "Unauthorized")
        }
    }

    private fun handleCore(conn: WebSocket, env: Envelope) {
        when (env.action) {
            "ping" -> sendReply(conn, env, ok = true, payload = JSONObject().put("pong", true))
            "capabilities" -> sendReply(
                conn,
                env,
                ok = true,
                payload = JSONObject().put("modules", JSONArray(registry.names())),
            )
            else -> sendReply(conn, env, ok = false, error = "Unknown core action: ${env.action}")
        }
    }

    private fun sendReply(
        conn: WebSocket,
        req: Envelope,
        ok: Boolean,
        payload: JSONObject = JSONObject(),
        error: String? = null,
    ) {
        val reply = Envelope(
            id = req.id,
            module = req.module,
            action = "${req.action}.result",
            payload = payload,
            ok = ok,
            error = error,
        )
        conn.send(reply.toJson())
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        pendingNonces.remove(conn)
        if (authenticated.remove(conn)) {
            onConnectionCountChanged(connectedClientCount())
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        if (conn != null) {
            pendingNonces.remove(conn)
            if (authenticated.remove(conn)) {
                onConnectionCountChanged(connectedClientCount())
            }
        }
    }
}
