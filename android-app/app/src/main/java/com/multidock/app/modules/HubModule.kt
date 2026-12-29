package com.multidock.app.modules

import org.json.JSONObject

/**
 * Contract for every pluggable peripheral module on Android (network, bluetooth, sensors, etc.).
 */
interface HubModule {
    val name: String
    fun handle(action: String, payload: JSONObject, emitEvent: (String, JSONObject) -> Unit): JSONObject
    fun stop() {}
}

class ModuleRegistry {
    private val modules = LinkedHashMap<String, HubModule>()

    fun register(module: HubModule) {
        require(!modules.containsKey(module.name)) { "Module already registered: ${module.name}" }
        modules[module.name] = module
    }

    fun get(name: String): HubModule? = modules[name]

    fun names(): List<String> = modules.keys.toList()

    fun stopAll() {
        modules.values.forEach { runCatching { it.stop() } }
    }
}
