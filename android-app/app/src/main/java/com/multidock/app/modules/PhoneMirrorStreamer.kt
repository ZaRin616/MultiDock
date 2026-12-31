package com.multidock.app.modules

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.multidock.app.R
import com.multidock.app.service.MultiDockService
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Hardware-accelerated H.264 60 FPS screen + internal game audio streamer (Android -> PC).
 * - Auto-reconfigures encoder + VirtualDisplay on portrait <-> landscape rotation.
 * - Uses an invisible 1x1 transparent system overlay with screenBrightness=0.0001f to drop the
 *   phone's physical backlight to its absolute minimum globally without drawing anything over the game.
 */
class PhoneMirrorStreamer(private val context: Context) {
    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var audioSock: DatagramSocket? = null

    private var curMaxLongSide: Int = 1280
    private var curBitrateBps: Int = 6_000_000
    private var curEncW: Int = 0
    private var curEncH: Int = 0
    private var displayListenerRegistered = false
    private var webCastServer: WebCastServer? = null
    var isWebCastActive: Boolean = false
        private set

    // Floating MultiDock circular bubble (half-tucked on right edge) -> unfolds like a pocketknife into Modo Dock menu
    private var economyModeActive: Boolean = false
    private var ultraEconomySelected: Boolean = false
    private var showingEconomyChoice: Boolean = false
    private var showingUltraGuide: Boolean = false
    private var menuExpanded: Boolean = false
    private var brightnessOverlay: View? = null
    private var overlayRoot: LinearLayout? = null
    private var overlayLp: WindowManager.LayoutParams? = null
    private var overlayAnchorY: Int = 220
    private var savedBrightnessMode: Int? = null
    private var savedBrightnessValue: Int? = null
    private var wakeReceiverRegistered: Boolean = false
    private var lastWakeMs: Long = 0L

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (!running.get() || !economyModeActive) return
            val act = intent?.action ?: return
            if (act == Intent.ACTION_SCREEN_ON || act == "android.media.VOLUME_CHANGED_ACTION") {
                val now = System.currentTimeMillis()
                if (now - lastWakeMs < 500L) return
                lastWakeMs = now
                exitEconomyMode(openMenu = true)
            }
        }
    }

    fun exitEconomyMode(openMenu: Boolean = true) {
        mainHandler.post {
            if (!running.get()) return@post
            val wasUltra = economyModeActive && ultraEconomySelected
            economyModeActive = false
            ultraEconomySelected = false
            showingEconomyChoice = false
            showingUltraGuide = false
            menuExpanded = openMenu
            applySystemMinBrightness(false)
            if (wasUltra) {
                notifyEconomyModeToPc(false)
            }
            renderFloatingOverlay()
        }
    }

    val isRunning: Boolean
        get() = running.get()

    val isEconomyMode: Boolean
        get() = economyModeActive

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !running.get()) return
            val (newW, newH) = computeTargetSize(curMaxLongSide)
            if (newW != curEncW || newH != curEncH) {
                mainHandler.post { reconfigureVideoForRotation(newW, newH) }
            }
        }
    }

    private fun computeTargetSize(maxLongSide: Int): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val rawW = dm.widthPixels.coerceAtLeast(320)
        val rawH = dm.heightPixels.coerceAtLeast(320)
        val scale = if (maxOf(rawW, rawH) > maxLongSide) {
            maxLongSide.toFloat() / maxOf(rawW, rawH).toFloat()
        } else {
            1f
        }
        val w = ((rawW * scale).toInt() / 16).coerceAtLeast(20) * 16
        val h = ((rawH * scale).toInt() / 16).coerceAtLeast(20) * 16
        return w to h
    }

    @Synchronized
    fun start(
        resultCode: Int,
        data: Intent,
        pcIp: String,
        audioPort: Int,
        audioTokenHex: String,
        withAudio: Boolean,
        maxLongSide: Int = 1280,
        bitrateBps: Int = 6_000_000,
        webCastMode: Boolean = false,
    ): Boolean {
        stop()
        // Release any exclusive USB-C gamepad claim so Android games (e.g. GTA) receive controller input
        MultiDockService.usbXInputDriver?.releaseForAndroidGames()
        curMaxLongSide = maxLongSide
        curBitrateBps = bitrateBps

        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data) ?: return false
        projection = mp

        mp.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    stop()
                }
            },
            mainHandler,
        )

        if (webCastMode) {
            val srv = WebCastServer(context)
            if (!srv.start()) {
                stop()
                return false
            }
            webCastServer = srv
            isWebCastActive = true
        } else {
            isWebCastActive = false
        }

        running.set(true)
        economyModeActive = false
        menuExpanded = false
        val (encW, encH) = computeTargetSize(maxLongSide)
        if (!startVideoPipeline(mp, encW, encH)) {
            stop()
            return false
        }

        if (!displayListenerRegistered) {
            displayManager.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
        }

        if (!wakeReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction("android.media.VOLUME_CHANGED_ACTION")
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(wakeReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    context.registerReceiver(wakeReceiver, filter)
                }
                wakeReceiverRegistered = true
            }
        }

        val canSendPcAudio = pcIp.isNotBlank() && audioTokenHex.length == 16
        if (withAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && (canSendPcAudio || webCastMode)) {
            val tok = if (canSendPcAudio) hexToBytes(audioTokenHex) else ByteArray(8)
            startGameAudioCapture(mp, pcIp, audioPort, tok, sendUdp = canSendPcAudio)
        }

        mainHandler.post { renderFloatingOverlay() }
        return true
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
    }

    private fun applySystemMinBrightness(enable: Boolean) {
        if (!Settings.System.canWrite(context)) return
        val cr = context.contentResolver
        if (enable) {
            if (savedBrightnessMode == null) {
                savedBrightnessMode = runCatching {
                    Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE)
                }.getOrNull()
                savedBrightnessValue = runCatching {
                    Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
                }.getOrNull()
            }
            runCatching {
                Settings.System.putInt(
                    cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                )
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, 0)
            }
        } else {
            val prevMode = savedBrightnessMode
            val prevVal = savedBrightnessValue
            savedBrightnessMode = null
            savedBrightnessValue = null
            if (prevVal != null) {
                runCatching { Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, prevVal) }
            }
            if (prevMode != null) {
                runCatching { Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, prevMode) }
            }
        }
    }

    private fun isDeveloperAdbEnabled(): Boolean {
        val cr = context.contentResolver
        val devEnabled = runCatching {
            Settings.Global.getInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        if (!devEnabled) return false
        val usbAdb = runCatching {
            Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)
        val wifiAdb = runCatching {
            Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 1
        }.getOrDefault(false)
        return usbAdb || wifiAdb
    }

    private fun notifyEconomyModeToPc(enabled: Boolean) {
        val devAdb = isDeveloperAdbEnabled()
        MultiDockService.sendEventToPc(
            "screen",
            "economy_mode",
            JSONObject()
                .put("enabled", enabled)
                .put("dev_mode", devAdb),
        )
        // On-device Wireless ADB fallback (works even without PC connected!)
        if (LocalAdbClient.isPaired(context) && (devAdb || !enabled)) {
            if (MultiDockService.connectedClients == 0 || !enabled) {
                LocalAdbClient.setScreenPower(context, enabled)
            }
        }
    }

    private fun removeFloatingOverlay() {
        brightnessOverlay?.let { runCatching { windowManager.removeView(it) } }
        brightnessOverlay = null
        overlayRoot?.let { runCatching { windowManager.removeView(it) } }
        overlayRoot = null
        overlayLp = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun renderFloatingOverlay() {
        removeFloatingOverlay()
        if (!running.get() || !Settings.canDrawOverlays(context)) return

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Fullscreen transparent non-touchable window so Android's DisplayPowerController honors
        // BRIGHTNESS_OVERRIDE_OFF (0.0f) over ANY fullscreen game while MediaProjection stays 100% bright!
        if (economyModeActive && !menuExpanded) {
            val dimLp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT,
            ).apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
            }
            val dimView = View(context).apply { setBackgroundColor(Color.TRANSPARENT) }
            runCatching {
                windowManager.addView(dimView, dimLp)
                brightnessOverlay = dimView
            }
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (economyModeActive) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = if (menuExpanded) dp(10) else 0
            y = overlayAnchorY
            screenBrightness = when {
                economyModeActive && !menuExpanded -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                economyModeActive && menuExpanded -> 0.05f
                else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        if (menuExpanded) {
            val panel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(Color.argb(242, 7, 10, 19), Color.parseColor("#2B354A"), 10)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            if (showingUltraGuide) {
                val guideTitle = TextView(context).apply {
                    text = "ULTRA ECONOMIA"
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    letterSpacing = 0.06f
                    setTextColor(Color.WHITE)
                    setPadding(0, 0, 0, dp(6))
                }
                val guideBody = TextView(context).apply {
                    text = "Apaga 100% a tela mantendo a transmissão.\n\nRequer:\n1. Opções do desenvolvedor ativas\n2. Depuração por Wi-Fi → Parear dispositivo com código de pareamento\n3. Digitar os 6 dígitos na notificação do MultiDock"
                    textSize = 12f
                    setTextColor(Color.parseColor("#D1D5DB"))
                    maxWidth = dp(240)
                    setPadding(0, 0, 0, dp(10))
                }
                val okBtn = TextView(context).apply {
                    text = "OK, aguardar código"
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = roundedBg(Color.parseColor("#FF002C"), Color.TRANSPARENT, 6)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    setOnClickListener {
                        LocalAdbClient.startPairingWatch(context)
                        showingUltraGuide = false
                        showingEconomyChoice = false
                        menuExpanded = false
                        renderFloatingOverlay()
                    }
                }
                val backBtn = TextView(context).apply {
                    text = "Voltar"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#9BA3B4"))
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(2))
                    setOnClickListener {
                        showingUltraGuide = false
                        renderFloatingOverlay()
                    }
                }
                panel.addView(guideTitle)
                panel.addView(guideBody)
                panel.addView(okBtn)
                panel.addView(backBtn)
            } else if (showingEconomyChoice) {
                val choiceTitle = TextView(context).apply {
                    text = "ESCOLHER ECONOMIA"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    letterSpacing = 0.06f
                    setTextColor(Color.parseColor("#9BA3B4"))
                    setPadding(0, 0, 0, dp(8))
                }
                val normalBtn = TextView(context).apply {
                    text = "Economia"
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = roundedBg(Color.parseColor("#111622"), Color.parseColor("#2B354A"), 6)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    setOnClickListener {
                        economyModeActive = true
                        ultraEconomySelected = false
                        showingEconomyChoice = false
                        menuExpanded = false
                        applySystemMinBrightness(true)
                        renderFloatingOverlay()
                    }
                }
                val ultraBtn = TextView(context).apply {
                    text = "Ultra Economia"
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = roundedBg(Color.parseColor("#FF002C"), Color.TRANSPARENT, 6)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8) }
                    setOnClickListener {
                        val readyLocal = LocalAdbClient.isPaired(context)
                        val readyPc = MultiDockService.connectedClients > 0 && isDeveloperAdbEnabled()
                        if (readyLocal || readyPc) {
                            economyModeActive = true
                            ultraEconomySelected = true
                            showingEconomyChoice = false
                            menuExpanded = false
                            applySystemMinBrightness(true)
                            notifyEconomyModeToPc(true)
                            renderFloatingOverlay()
                        } else {
                            showingUltraGuide = true
                            renderFloatingOverlay()
                        }
                    }
                }
                val backBtn = TextView(context).apply {
                    text = "Voltar"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#9BA3B4"))
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(2))
                    setOnClickListener {
                        showingEconomyChoice = false
                        renderFloatingOverlay()
                    }
                }
                panel.addView(choiceTitle)
                panel.addView(normalBtn)
                panel.addView(ultraBtn)
                panel.addView(backBtn)
            } else {
                val title = TextView(context).apply {
                    text = "MODO DOCK"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    letterSpacing = 0.06f
                    setTextColor(Color.parseColor("#9BA3B4"))
                    setPadding(0, 0, 0, dp(8))
                }
                val toggleBtn = TextView(context).apply {
                    text = if (economyModeActive) "Desativar economia" else "Ativar economia"
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = roundedBg(Color.parseColor("#FF002C"), Color.TRANSPARENT, 6)
                    setPadding(dp(22), dp(10), dp(22), dp(10))
                    setOnClickListener {
                        if (economyModeActive) {
                            exitEconomyMode(openMenu = false)
                        } else {
                            showingEconomyChoice = true
                            renderFloatingOverlay()
                        }
                    }
                }
                val stopAction = TextView(context).apply {
                    text = "Parar Modo Dock"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#E4E6EC"))
                    gravity = Gravity.CENTER
                    background = roundedBg(Color.parseColor("#111622"), Color.parseColor("#2B354A"), 6)
                    setPadding(dp(14), dp(9), dp(14), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8) }
                    setOnClickListener { stop() }
                }
                val closeAction = TextView(context).apply {
                    text = if (economyModeActive) "Recolher" else "Fechar"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#9BA3B4"))
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(2))
                    setOnClickListener {
                        menuExpanded = false
                        showingEconomyChoice = false
                        showingUltraGuide = false
                        renderFloatingOverlay()
                    }
                }
                panel.addView(title)
                panel.addView(toggleBtn)
                panel.addView(stopAction)
                panel.addView(closeAction)
            }
            // Swiss-army-knife hinge unfold animation from the right edge
            panel.alpha = 0f
            panel.scaleX = 0.35f
            panel.scaleY = 0.85f
            panel.rotation = -16f
            panel.post {
                panel.pivotX = panel.width.toFloat()
                panel.pivotY = panel.height * 0.5f
                panel.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .rotation(0f)
                    .setDuration(220L)
                    .setInterpolator(OvershootInterpolator(1.05f))
                    .start()
            }
            root.addView(panel)
        } else if (economyModeActive) {
            // Ultra-slim signal-red edge line (3dp visible bar inside 20dp swipe-in touch area)
            val hitArea = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(80))
                setBackgroundColor(Color.TRANSPARENT)
            }
            val redBar = View(context).apply {
                background = roundedBg(Color.argb(220, 255, 0, 44), Color.TRANSPARENT, 2)
                layoutParams = FrameLayout.LayoutParams(dp(3), dp(68), Gravity.END or Gravity.CENTER_VERTICAL)
            }
            hitArea.addView(redBar)

            var downRawX = 0f
            var downRawY = 0f
            var startY = 0
            var swipedIn = false
            var draggedY = false
            hitArea.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startY = lp.y
                        swipedIn = false
                        draggedY = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (!swipedIn && dx < -dp(18) && abs(dx) > abs(dy)) {
                            swipedIn = true
                            menuExpanded = true
                            renderFloatingOverlay()
                            return@setOnTouchListener true
                        }
                        if (abs(dy) > dp(14) && abs(dy) > abs(dx)) {
                            draggedY = true
                            lp.y = (startY + dy.toInt()).coerceAtLeast(dp(40))
                            overlayAnchorY = lp.y
                            runCatching { windowManager.updateViewLayout(root, lp) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!swipedIn && !draggedY) {
                            menuExpanded = true
                            renderFloatingOverlay()
                        }
                        true
                    }
                    else -> false
                }
            }
            root.addView(hitArea)
        } else {
            // Circular MultiDock bubble tucked halfway off the right edge (24dp visible half-moon)
            val bubbleSize = dp(48)
            val peekSlot = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(bubbleSize, bubbleSize)
                clipChildren = false
                clipToPadding = false
            }
            val iconFrame = FrameLayout(context).apply {
                background = roundedBg(Color.argb(215, 7, 10, 19), Color.argb(200, 228, 230, 236), 24)
                clipToOutline = true
                alpha = 0.82f
                translationX = (bubbleSize / 2f)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = FrameLayout.LayoutParams(bubbleSize, bubbleSize)
            }
            val iconView = ImageView(context).apply {
                setImageResource(R.mipmap.ic_launcher)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = roundedBg(Color.TRANSPARENT, Color.TRANSPARENT, 20)
                clipToOutline = true
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
            }
            iconFrame.addView(iconView)
            peekSlot.addView(iconFrame)

            var downRawX = 0f
            var downRawY = 0f
            var startY = 0
            var moved = false
            peekSlot.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startY = lp.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (dx < -dp(16) && abs(dx) > abs(dy)) {
                            moved = true
                            showingEconomyChoice = false
                            showingUltraGuide = false
                            menuExpanded = true
                            renderFloatingOverlay()
                            return@setOnTouchListener true
                        }
                        if (abs(dy) > dp(10)) {
                            moved = true
                            lp.y = (startY + dy.toInt()).coerceAtLeast(dp(24))
                            overlayAnchorY = lp.y
                            runCatching { windowManager.updateViewLayout(root, lp) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            showingEconomyChoice = false
                            showingUltraGuide = false
                            menuExpanded = true
                            renderFloatingOverlay()
                        }
                        true
                    }
                    else -> false
                }
            }
            root.addView(peekSlot)
        }

        runCatching {
            windowManager.addView(root, lp)
            overlayRoot = root
            overlayLp = lp
        }
    }

    @Synchronized
    private fun startVideoPipeline(mp: MediaProjection, encW: Int, encH: Int): Boolean {
        curEncW = encW
        curEncH = encH
        val dm = context.resources.displayMetrics

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, curBitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setInteger(MediaFormat.KEY_LATENCY, 0)
            }
        }

        return try {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            encoder = codec

            val vd = virtualDisplay
            if (vd == null) {
                virtualDisplay = mp.createVirtualDisplay(
                    "MultiDock-Mirror",
                    encW,
                    encH,
                    dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    null,
                )
            } else {
                vd.resize(encW, encH, dm.densityDpi)
                vd.surface = surface
            }

            videoThread = Thread({ drainVideoLoop(codec, encW, encH) }, "MultiDock-MirrorVideo").apply { start() }
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    private fun reconfigureVideoForRotation(newW: Int, newH: Int) {
        val mp = projection ?: return
        if (!running.get()) return
        val oldCodec = encoder
        encoder = null
        val oldThread = videoThread
        videoThread = null
        runCatching { oldCodec?.stop() }
        runCatching { oldCodec?.release() }
        oldThread?.interrupt()
        startVideoPipeline(mp, newW, newH)
    }

    private fun drainVideoLoop(codec: MediaCodec, width: Int, height: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val info = MediaCodec.BufferInfo()
        while (running.get() && encoder === codec) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 25_000)
            } catch (_: Exception) {
                break
            }
            if (outIdx < 0) continue
            try {
                if (info.size > 0) {
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val nal = ByteArray(info.size)
                        buf.get(nal)

                        var flags = 0
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) flags = flags or 1
                        if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) flags = flags or 2

                        val pkt = ByteBuffer.allocate(18 + nal.size).order(ByteOrder.LITTLE_ENDIAN)
                        pkt.put('M'.code.toByte())
                        pkt.put('D'.code.toByte())
                        pkt.put('V'.code.toByte())
                        pkt.put('1'.code.toByte())
                        pkt.put(flags.toByte())
                        pkt.put(0.toByte())
                        pkt.putShort(width.toShort())
                        pkt.putShort(height.toShort())
                        pkt.putLong(info.presentationTimeUs)
                        pkt.put(nal)
                        val bytes = pkt.array()
                        val wc = webCastServer
                        if (wc != null && wc.isRunning) {
                            wc.broadcastVideo(bytes)
                        } else {
                            MultiDockService.sendBinaryToPc(bytes)
                        }
                    }
                }
            } finally {
                runCatching { codec.releaseOutputBuffer(outIdx, false) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGameAudioCapture(
        mp: MediaProjection,
        pcIp: String,
        port: Int,
        tokenBytes: ByteArray,
        sendUdp: Boolean = true,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val config = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .build()
            val sampleRate = 48_000
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf, 1920 * 4))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            audioRecord = rec
            val sock = if (sendUdp) DatagramSocket().also { audioSock = it } else null
            val addr = if (sendUdp && pcIp.isNotBlank()) InetAddress.getByName(pcIp) else null
            rec.startRecording()

            audioThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val frameBytes = 1920 // 10ms @ 48kHz stereo 16-bit
                val packetBuf = ByteArray(12 + frameBytes)
                packetBuf[0] = 'M'.code.toByte()
                packetBuf[1] = 'D'.code.toByte()
                packetBuf[2] = 'A'.code.toByte()
                packetBuf[3] = '1'.code.toByte()
                System.arraycopy(tokenBytes, 0, packetBuf, 4, 8)
                val pcmOnly = ByteArray(frameBytes)

                while (running.get()) {
                    val read = try {
                        if (sendUdp) rec.read(packetBuf, 12, frameBytes) else rec.read(pcmOnly, 0, frameBytes)
                    } catch (_: Exception) {
                        break
                    }
                    if (read > 0) {
                        if (sendUdp && sock != null && addr != null) {
                            runCatching {
                                sock.send(DatagramPacket(packetBuf, 12 + read, addr, port))
                            }
                        } else {
                            webCastServer?.broadcastAudio(pcmOnly, read)
                        }
                    }
                }
            }, "MultiDock-MirrorAudio").apply { start() }
        }
    }

    @Synchronized
    fun stop() {
        val wasRunning = running.getAndSet(false)
        if (displayListenerRegistered) {
            runCatching { displayManager.unregisterDisplayListener(displayListener) }
            displayListenerRegistered = false
        }
        if (wakeReceiverRegistered) {
            runCatching { context.unregisterReceiver(wakeReceiver) }
            wakeReceiverRegistered = false
        }
        val wasWebCast = isWebCastActive
        isWebCastActive = false
        webCastServer?.stop()
        webCastServer = null

        val wasUltra = economyModeActive && ultraEconomySelected
        economyModeActive = false
        ultraEconomySelected = false
        showingUltraGuide = false
        menuExpanded = false
        if (wasUltra) {
            notifyEconomyModeToPc(false)
        }
        mainHandler.post {
            applySystemMinBrightness(false)
            removeFloatingOverlay()
        }

        audioThread?.interrupt()
        audioThread = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioSock?.close() }
        audioSock = null

        videoThread?.interrupt()
        videoThread = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { projection?.stop() }
        projection = null

        if (wasRunning) {
            if (!wasWebCast) {
                MultiDockService.sendEventToPc("screen", "mirror_stopped", JSONObject())
            }
            MultiDockService.mirrorStoppedListener?.invoke()
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
