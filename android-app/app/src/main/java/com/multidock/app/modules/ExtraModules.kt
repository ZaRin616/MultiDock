package com.multidock.app.modules

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.CombinedVibration
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
import android.view.InputDevice
import com.multidock.app.server.AudioSinkServer
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class AudioModule(
    private val context: Context,
    private val sinkServer: AudioSinkServer,
) : HubModule {
    override val name: String = "audio"

    override fun handle(
        action: String,
        payload: JSONObject,
        emitEvent: (String, JSONObject) -> Unit,
    ): JSONObject = when (action) {
        "sink.start" -> {
            val sampleRate = payload.optInt("sample_rate", 48_000)
            val channels = payload.optInt("channels", 2)
            val codec = payload.optString("codec", "ulaw")
            val bufferMs = payload.optInt("buffer_ms", 50)
            val streamId = sinkServer.start(sampleRate, channels, codec, bufferMs)
            statusJson().put("stream_id", streamId)
        }
        "sink.stop" -> {
            sinkServer.stop()
            statusJson()
        }
        "status" -> statusJson()
        else -> throw IllegalArgumentException("Unknown audio action: $action")
    }

    override fun stop() {
        sinkServer.stop()
    }

    @Suppress("DEPRECATION")
    private fun statusJson(): JSONObject {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val route = if (am.isBluetoothA2dpOn || am.isBluetoothScoOn) "bluetooth" else "speaker"
        return JSONObject()
            .put("running", sinkServer.isRunning)
            .put("port", sinkServer.port)
            .put("route", route)
    }
}

class ScreenModule(
    private val onStreamState: (url: String?, monitor: String) -> Unit,
    private val onMirrorReady: (pcIp: String, audioPort: Int, audioToken: String, maxLongSide: Int, bitrateBps: Int) -> Unit = { _, _, _, _, _ -> },
    private val onMirrorStop: () -> Unit = {},
    private val onMirrorWake: () -> Unit = {},
) : HubModule {
    override val name: String = "screen"

    @Volatile
    var currentUrl: String? = null
        private set

    @Volatile
    var currentMonitor: String = ""
        private set

    override fun handle(
        action: String,
        payload: JSONObject,
        emitEvent: (String, JSONObject) -> Unit,
    ): JSONObject = when (action) {
        "stream.ready" -> {
            val url = payload.optString("url", "")
            val mon = payload.optString("monitor", "Monitor 1")
            currentUrl = url.ifBlank { null }
            currentMonitor = mon
            onStreamState(currentUrl, mon)
            JSONObject().put("received", true)
        }
        "stream.stop" -> {
            currentUrl = null
            currentMonitor = ""
            onStreamState(null, "")
            JSONObject().put("stopped", true)
        }
        "mirror.ready" -> {
            val pcIp = payload.optString("pc_ip", "")
            val audioPort = payload.optInt("audio_port", 8771)
            val audioToken = payload.optString("audio_token", "")
            val maxLongSide = payload.optInt("max_long_side", 1280)
            val bitrateBps = payload.optInt("bitrate_bps", 6_000_000)
            onMirrorReady(pcIp, audioPort, audioToken, maxLongSide, bitrateBps)
            JSONObject().put("ready", true)
        }
        "mirror.wake" -> {
            onMirrorWake()
            JSONObject().put("woke", true)
        }
        "mirror.stop" -> {
            onMirrorStop()
            JSONObject().put("stopped", true)
        }
        else -> throw IllegalArgumentException("Unknown screen action: $action")
    }

    override fun stop() {
        currentUrl = null
        onStreamState(null, "")
        onMirrorStop()
    }
}

class GamepadModule(private val usbDriver: UsbXInputDriver? = null) : HubModule {
    override val name: String = "gamepad"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var stopRumbleTask: Runnable? = null

    // Android 12+ ties InputDeviceVibratorManager.cancel() to the EXACT VibratorManager Binder token
    // that started vibrate(); recreating it via InputDevice.getDevice() causes cancel() to be ignored!
    private val cachedManagers = ConcurrentHashMap<Int, Any>()

    @Suppress("DEPRECATION")
    private fun getCachedManager(device: InputDevice): Any {
        return cachedManagers.computeIfAbsent(device.id) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                device.vibratorManager
            } else {
                device.vibrator
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun cancelVibration(deviceId: Int, device: InputDevice?) {
        runCatching {
            val cached = cachedManagers[deviceId] ?: device?.let { getCachedManager(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cached is VibratorManager) {
                cached.cancel()
                for (id in cached.vibratorIds) {
                    runCatching { cached.getVibrator(id).cancel() }
                }
            } else if (cached is android.os.Vibrator) {
                cached.cancel()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun handle(
        action: String,
        payload: JSONObject,
        emitEvent: (String, JSONObject) -> Unit,
    ): JSONObject {
        return when (action) {
            "rumble" -> {
                val deviceId = payload.optInt("device_id", 0)
                val large = payload.optInt("large", 0).coerceIn(0, 255)
                val small = payload.optInt("small", 0).coerceIn(0, 255)
                val amp = maxOf(large, small)
                stopRumbleTask?.let { mainHandler.removeCallbacks(it) }
                stopRumbleTask = null

                // 1. Direct USB Host XInput rumble (100% independent left/right motors, instant stop)
                if (usbDriver != null && usbDriver.isActive) {
                    val ok = usbDriver.rumble(large, small)
                    if (ok && amp > 0) {
                        val stopper = Runnable { usbDriver.rumble(0, 0) }
                        stopRumbleTask = stopper
                        mainHandler.postDelayed(stopper, 420L)
                    }
                    return JSONObject().put("vibrated", ok).put("transport", "usb_host").put("device_id", deviceId)
                }

                // 2. Fallback: Android InputDevice VibratorManager (Bluetooth controllers)
                val targetDevice = resolveGamepadDevice(deviceId)
                val resolvedId = targetDevice?.id ?: deviceId
                var vibrated = false

                if (targetDevice != null) {
                    runCatching {
                        val mgr = getCachedManager(targetDevice)
                        if (amp <= 0) {
                            cancelVibration(resolvedId, targetDevice)
                        } else {
                            // Self-terminating waveform: [amp for 300ms, then explicit 0 for 50ms]
                            val wave = VibrationEffect.createWaveform(
                                longArrayOf(300L, 50L),
                                intArrayOf(amp.coerceIn(1, 255), 0),
                                -1,
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && mgr is VibratorManager) {
                                val ids = mgr.vibratorIds
                                if (ids.size >= 2) {
                                    val a0 = large.coerceIn(0, 255)
                                    val a1 = small.coerceIn(0, 255)
                                    if (a0 > 0 && a1 == 0) {
                                        mgr.getVibrator(ids[0]).vibrate(
                                            VibrationEffect.createOneShot(300L, a0)
                                        )
                                    } else if (a1 > 0 && a0 == 0) {
                                        mgr.getVibrator(ids[1]).vibrate(
                                            VibrationEffect.createOneShot(300L, a1)
                                        )
                                    } else {
                                        val par = CombinedVibration.startParallel()
                                        par.addVibrator(ids[0], VibrationEffect.createOneShot(300L, a0.coerceIn(1, 255)))
                                        par.addVibrator(ids[1], VibrationEffect.createOneShot(300L, a1.coerceIn(1, 255)))
                                        mgr.vibrate(par.combine())
                                    }
                                    vibrated = true
                                } else {
                                    mgr.vibrate(CombinedVibration.createParallel(wave))
                                    vibrated = true
                                }
                            } else if (mgr is android.os.Vibrator && mgr.hasVibrator()) {
                                mgr.vibrate(wave)
                                vibrated = true
                            }
                            val stopper = Runnable { cancelVibration(resolvedId, targetDevice) }
                            stopRumbleTask = stopper
                            mainHandler.postDelayed(stopper, 380L)
                        }
                    }
                }
                JSONObject().put("vibrated", vibrated).put("device_id", resolvedId)
            }
            else -> throw IllegalArgumentException("Unknown gamepad action: $action")
        }
    }

    override fun stop() {
        stopRumbleTask?.let { mainHandler.removeCallbacks(it) }
        stopRumbleTask = null
        usbDriver?.rumble(0, 0)
        for (id in cachedManagers.keys.toList()) {
            cancelVibration(id, null)
        }
        cachedManagers.clear()
    }

    private fun resolveGamepadDevice(deviceId: Int): InputDevice? {
        if (deviceId > 0) {
            InputDevice.getDevice(deviceId)?.let { return it }
        }
        for (id in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(id) ?: continue
            val src = dev.sources
            val isPad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (isPad) return dev
        }
        return null
    }
}
