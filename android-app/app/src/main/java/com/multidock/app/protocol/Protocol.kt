package com.multidock.app.protocol

import org.json.JSONObject
import java.nio.charset.StandardCharsets

data class Envelope(
    val id: String,
    val module: String,
    val action: String,
    val payload: JSONObject = JSONObject(),
    val ok: Boolean? = null,
    val error: String? = null,
    val v: Int = PROTOCOL_VERSION,
) {
    fun toJson(): String {
        val obj = JSONObject()
        obj.put("v", v)
        obj.put("id", id)
        obj.put("module", module)
        obj.put("action", action)
        obj.put("payload", payload)
        if (ok != null) obj.put("ok", ok)
        if (error != null) obj.put("error", error)
        return obj.toString()
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        const val MAX_MESSAGE_BYTES = 262_144
        private val ALLOWED_MODULES = setOf(
            "auth", "core", "network", "bluetooth",
            "input", "audio", "gamepad", "screen",
        )
        private val ACTION_REGEX = Regex("^[a-z0-9_.-]{1,64}$")
        private val ID_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")

        fun parse(raw: String): Envelope {
            val bytes = raw.toByteArray(StandardCharsets.UTF_8)
            require(bytes.size <= MAX_MESSAGE_BYTES) { "Message exceeds $MAX_MESSAGE_BYTES bytes" }
            val obj = JSONObject(raw)
            val v = obj.optInt("v", -1)
            require(v == PROTOCOL_VERSION) { "Unsupported protocol version: $v" }
            val id = obj.optString("id", "")
            require(ID_REGEX.matches(id)) { "Invalid message id" }
            val module = obj.optString("module", "")
            require(module in ALLOWED_MODULES) { "Unknown or disallowed module: $module" }
            val action = obj.optString("action", "")
            require(ACTION_REGEX.matches(action)) { "Invalid action name: $action" }
            val payload = obj.optJSONObject("payload") ?: JSONObject()
            return Envelope(id = id, module = module, action = action, payload = payload, v = v)
        }
    }
}
