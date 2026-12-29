package com.multidock.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.multidock.app.service.MultiDockService
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainActivity : AppCompatActivity() {
    companion object {
        private const val GP_PREFS = "multidock_gamepad_prefs"
    }

    // MultiDock full obsidian dark theme (#070A13); crimson (#FF002C) ONLY on active/selected/pressed controls
    private val canvasColor = Color.parseColor("#111622")
    private val paperColor = Color.parseColor("#070A13")
    private val railColor = Color.parseColor("#070A13")
    private val railActiveColor = Color.parseColor("#FF002C")
    private val lineColor = Color.parseColor("#1C2333")
    private val inkColor = Color.parseColor("#FFFFFF")
    private val mutedColor = Color.parseColor("#9BA3B4")
    private val accentColor = Color.parseColor("#FF002C")
    private val okColor = Color.parseColor("#22C55E")

    // MultiDock typography: Barlow (display/headings/controls), IBM Plex Sans (body/labels/tabular numbers)
    private var fontDisplaySemi: Typeface? = null
    private var fontDisplayBold: Typeface? = null
    private var fontBody: Typeface? = null
    private var fontBodyMed: Typeface? = null

    private lateinit var statusLabel: TextView
    private lateinit var toggleBtn: Button
    private lateinit var codeDisplay: TextView
    private lateinit var codeHint: TextView
    private lateinit var gpDeviceStatus: TextView
    private lateinit var receiverOverlay: FrameLayout
    private lateinit var receiverDeviceHint: TextView
    private lateinit var screenStatusLabel: TextView
    private lateinit var screenOverlay: FrameLayout
    private lateinit var screenImageView: ImageView

    private lateinit var tabConn: View
    private lateinit var tabMouse: View
    private lateinit var tabKeyboard: View
    private lateinit var tabGamepad: View
    private lateinit var tabScreen: View
    private lateinit var navButtons: List<Button>

    private val screenStreaming = AtomicBoolean(false)
    private var screenThread: Thread? = null
    private var pendingScreenAutoOpen: Boolean = false
    private var pendingScreenLandscape: Boolean = true

    private val qrScannerLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        handleScannedQr(raw)
    }

    // Mouse speed multiplier
    private var mouseSpeed: Float = 1.6f

    // Gamepad settings (persisted)
    private var gpDeadzone: Float = 0.06f
    private var gpSensitivity: Float = 1.0f
    private var gpInvertRightY: Boolean = false
    private var gpSwapNintendo: Boolean = false
    private var gpHairTrigger: Boolean = false
    private var gpGyroEnabled: Boolean = false
    private var gpGyroSensitivity: Float = 0.45f
    private var gpCompatKeyboard: Boolean = false
    private var receiverModeActive: Boolean = false

    private data class GamepadSlotState(
        val deviceId: Int,
        var deviceName: String = "",
        var buttons: Int = 0,
        var lx: Float = 0f,
        var ly: Float = 0f,
        var rx: Float = 0f,
        var ry: Float = 0f,
        var lt: Float = 0f,
        var rt: Float = 0f,
        var lastSendMs: Long = 0L,
    )

    // Up to 4 simultaneous Bluetooth/USB gamepads indexed by Android InputDevice ID
    private val gpSlots = LinkedHashMap<Int, GamepadSlotState>()
    private var gpPacketSeq: Int = 0
    private var sensorManager: SensorManager? = null
    private var gyroRxOffset: Float = 0f
    private var gyroRyOffset: Float = 0f
    private var lastGyroSendMs: Long = 0L

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!gpGyroEnabled || !MultiDockService.isRunning) return
            val now = System.currentTimeMillis()
            if (now - lastGyroSendMs < 16) return
            lastGyroSendMs = now
            // Map phone/telescopic gyro angular velocity (rad/s) into right-stick micro-aim
            val gx = (-event.values[1] * gpGyroSensitivity).coerceIn(-1f, 1f)
            val gy = (-event.values[0] * gpGyroSensitivity).coerceIn(-1f, 1f)
            if (abs(gx) < 0.03f && abs(gy) < 0.03f && gyroRxOffset == 0f && gyroRyOffset == 0f) return
            gyroRxOffset = if (abs(gx) < 0.03f) 0f else gx
            gyroRyOffset = if (abs(gy) < 0.03f) 0f else gy
            val primary = gpSlots.values.firstOrNull() ?: getOrCreateSlot(0, "Gyro")
            emitGamepadState(primary, force = true)
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = railColor
        window.navigationBarColor = railColor
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        loadGamepadPrefs()
        fontDisplaySemi = ResourcesCompat.getFont(this, R.font.barlow_semibold)
        fontDisplayBold = ResourcesCompat.getFont(this, R.font.barlow_bold)
        fontBody = ResourcesCompat.getFont(this, R.font.ibm_plex_sans_regular)
        fontBodyMed = ResourcesCompat.getFont(this, R.font.ibm_plex_sans_medium)

        val outerFrame = FrameLayout(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(canvasColor)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Full obsidian header with framed MultiDock icon (crisp white hairline border separates icon from dark bg)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(railColor)
            setPadding(dp(16), dp(12), dp(18), dp(12))
        }
        val logoFrame = FrameLayout(this).apply {
            background = roundedBox(Color.parseColor("#070A13"), Color.parseColor("#E4E6EC"), 10)
            clipToOutline = true
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(12) }
        }
        val logoView = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = roundedBox(Color.TRANSPARENT, Color.TRANSPARENT, 8)
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        logoFrame.addView(logoView)
        val title = TextView(this).apply {
            text = "MultiDock"
            textSize = 20f
            typeface = fontDisplayBold
            letterSpacing = 0.01f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusLabel = TextView(this).apply {
            textSize = 11.5f
            typeface = fontDisplayBold
            letterSpacing = 0.06f
            setTextColor(mutedColor)
        }
        header.addView(logoFrame)
        header.addView(title)
        header.addView(statusLabel)

        val contentContainer = FrameLayout(this).apply {
            setBackgroundColor(paperColor)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        tabConn = buildConnectionTab()
        tabMouse = buildMouseTab()
        tabKeyboard = buildKeyboardTab()
        tabGamepad = buildGamepadTab()
        tabScreen = buildScreenTab()
        contentContainer.addView(tabConn)
        contentContainer.addView(tabMouse)
        contentContainer.addView(tabKeyboard)
        contentContainer.addView(tabGamepad)
        contentContainer.addView(tabScreen)

        // Bottom navigation bar: Conexão | Mouse | Teclado | Gamepad | Tela
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(railColor)
            setPadding(dp(4), dp(8), dp(4), dp(10))
        }
        val b1 = navButton("Conexão") { selectTab(0) }
        val b2 = navButton("Mouse") { selectTab(1) }
        val b3 = navButton("Teclado") { selectTab(2) }
        val b4 = navButton("Gamepad") { selectTab(3) }
        val b5 = navButton("Tela") { selectTab(4) }
        navButtons = listOf(b1, b2, b3, b4, b5)
        navButtons.forEach { navBar.addView(it) }

        root.addView(header)
        root.addView(hairline())
        root.addView(contentContainer)
        root.addView(hairline())
        root.addView(navBar)

        receiverOverlay = buildReceiverOverlay()
        screenOverlay = buildScreenOverlay()

        outerFrame.addView(root)
        outerFrame.addView(receiverOverlay)
        outerFrame.addView(screenOverlay)
        setContentView(outerFrame)

        selectTab(0)
        refreshStatusUi()
        requestRuntimePermissions()
    }

    private fun buildReceiverOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val centerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }

        receiverDeviceHint = TextView(this).apply {
            text = "MODO RECEPTOR ATIVO"
            textSize = 11.5f
            typeface = fontBodyMed
            setTextColor(Color.parseColor("#3E424A"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(26))
        }

        val unlockBtn = TextView(this).apply {
            text = "SEGURE PARA DESTRAVAR"
            textSize = 12f
            typeface = fontDisplayBold
            letterSpacing = 0.05f
            setTextColor(Color.parseColor("#5C626E"))
            gravity = Gravity.CENTER
            background = roundedBox(Color.parseColor("#0B0C0E"), Color.parseColor("#242830"), 6)
            setPadding(dp(22), dp(14), dp(22), dp(14))
            setOnClickListener {
                Toast.makeText(this@MainActivity, "Mantenha pressionado para destravar.", Toast.LENGTH_SHORT).show()
            }
            setOnLongClickListener {
                setReceiverMode(false)
                true
            }
        }

        centerCol.addView(receiverDeviceHint)
        centerCol.addView(unlockBtn)
        overlay.addView(centerCol)
        return overlay
    }

    private fun setReceiverMode(enable: Boolean) {
        receiverModeActive = enable
        receiverOverlay.visibility = if (enable) View.VISIBLE else View.GONE
        val lp = window.attributes
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        if (enable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            lp.screenBrightness = 0.01f
            window.attributes = lp
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            runCatching { startLockTask() }
            if (!MultiDockService.isRunning) {
                ContextCompat.startForegroundService(this, Intent(this, MultiDockService::class.java))
                refreshStatusUi()
            }
        } else {
            runCatching { stopLockTask() }
            insetsController.show(WindowInsetsCompat.Type.systemBars())
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        }
    }

    private fun buildConnectionTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }

        col.addView(sectionLabel("SERVIÇO LOCAL"))
        col.addView(itemTitle("Central MultiDock"))
        col.addView(itemSub("Mantém o celular disponível para o computador na rede local ou cabo USB."))
        toggleBtn = primaryButton("Ativar serviço") {
            if (MultiDockService.isRunning) {
                stopService(Intent(this, MultiDockService::class.java))
            } else {
                ContextCompat.startForegroundService(this, Intent(this, MultiDockService::class.java))
            }
            toggleBtn.postDelayed({ refreshStatusUi() }, 250)
        }
        col.addView(toggleBtn)

        col.addView(spacer(22))
        col.addView(hairline())
        col.addView(spacer(18))

        col.addView(sectionLabel("PAREAMENTO"))
        col.addView(itemTitle("Conectar ao computador"))
        codeHint = itemSub("Escaneie o QR Code exibido no PC ou use o código de 6 dígitos.")
        col.addView(codeHint)

        col.addView(primaryButton("Escanear QR Code do PC") {
            val opts = ScanOptions().apply {
                setCaptureActivity(PortraitCaptureActivity::class.java)
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Aponte para o QR Code na tela do MultiDock no PC")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            qrScannerLauncher.launch(opts)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        })

        codeDisplay = TextView(this).apply {
            text = "— — —  — — —"
            textSize = 30f
            typeface = fontDisplayBold
            fontFeatureSettings = "tnum"
            letterSpacing = 0.08f
            setTextColor(inkColor)
            gravity = Gravity.CENTER
            background = roundedBox(canvasColor, lineColor, 6)
            setPadding(dp(16), dp(18), dp(16), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        col.addView(codeDisplay)

        col.addView(secondaryButton("Gerar código de pareamento") {
            if (!MultiDockService.isRunning) {
                ContextCompat.startForegroundService(this, Intent(this, MultiDockService::class.java))
            }
            codeDisplay.postDelayed({
                refreshStatusUi()
                val auth = MultiDockService.authManager ?: return@postDelayed
                val code = auth.startPairingWindow()
                codeDisplay.text = "${code.substring(0, 3)}  ${code.substring(3)}"
                codeHint.text = "Válido por 2 minutos. Confirme na janela que aparecer."
            }, 250)
        })

        col.addView(spacer(22))
        col.addView(hairline())
        col.addView(spacer(16))

        col.addView(sectionLabel("CABO USB"))
        col.addView(itemTitle("Conexão com fio"))
        col.addView(itemSub("Plugue um cabo de dados no PC, ative o Vínculo USB abaixo e clique em Conectar via USB no computador."))
        col.addView(secondaryButton("Ativar Vínculo USB") {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)) }
        })

        scroll.addView(col)
        return scroll
    }

    private fun handleScannedQr(raw: String) {
        val uri = runCatching { Uri.parse(raw) }.getOrNull()
        if (uri == null || uri.scheme != "multidock" || uri.host != "pair") {
            Toast.makeText(this, "QR Code inválido para o MultiDock.", Toast.LENGTH_SHORT).show()
            return
        }
        val pcIp = uri.getQueryParameter("pc_ip").orEmpty()
        val pairPort = uri.getQueryParameter("pair_port")?.toIntOrNull() ?: 8769
        val secret = uri.getQueryParameter("secret").orEmpty()
        if (pcIp.isBlank() || secret.isBlank()) {
            Toast.makeText(this, "QR Code incompleto.", Toast.LENGTH_SHORT).show()
            return
        }

        if (!MultiDockService.isRunning) {
            ContextCompat.startForegroundService(this, Intent(this, MultiDockService::class.java))
        }
        codeHint.text = "Conectando ao PC ($pcIp)..."
        codeDisplay.postDelayed({
            refreshStatusUi()
            val token = MultiDockService.authManager?.pairingToken
            if (token.isNullOrBlank()) {
                Toast.makeText(this, "Serviço iniciando, tente escanear novamente.", Toast.LENGTH_SHORT).show()
                return@postDelayed
            }
            Thread({
                var conn: HttpURLConnection? = null
                try {
                    val url = URL("http://$pcIp:$pairPort/complete")
                    conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5000
                        readTimeout = 8000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                    val body = JSONObject()
                        .put("secret", secret)
                        .put("token", token)
                        .put("phone_port", MultiDockService.CONTROL_PORT)
                        .toString()
                        .toByteArray(StandardCharsets.UTF_8)
                    conn.outputStream.use { it.write(body) }
                    val ok = conn.responseCode in 200..299
                    runOnUiThread {
                        if (ok) {
                            codeDisplay.text = "CONECTADO"
                            codeHint.text = "Pareado automaticamente com $pcIp."
                            Toast.makeText(this, "Pareado com o PC!", Toast.LENGTH_SHORT).show()
                        } else {
                            codeHint.text = "QR expirado ou rejeitado (HTTP ${conn.responseCode})."
                            Toast.makeText(this, "QR Code expirado. Atualize no PC.", Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        codeHint.text = "Não foi possível alcançar $pcIp (verifique o Wi-Fi/Firewall)."
                        Toast.makeText(this, "Falha ao conectar ao PC.", Toast.LENGTH_SHORT).show()
                    }
                } finally {
                    runCatching { conn?.disconnect() }
                }
            }, "MultiDock-QrPair").start()
        }, 300)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildMouseTab(): View {
        // NOT wrapped in ScrollView so vertical drags never get intercepted!
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Top speed selector bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        val speedLabel = TextView(this).apply {
            text = "Velocidade"
            textSize = 12.5f
            typeface = fontBodyMed
            setTextColor(mutedColor)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(speedLabel)
        val speeds = listOf("1.0x" to 1.0f, "1.6x" to 1.6f, "2.4x" to 2.4f)
        val speedBtns = mutableListOf<Button>()
        speeds.forEach { (lbl, mult) ->
            val b = secondaryButton(lbl) {
                mouseSpeed = mult
                speedBtns.forEachIndexed { idx, btn ->
                    val active = speeds[idx].second == mouseSpeed
                    btn.background = roundedBox(if (active) accentColor else canvasColor, lineColor, 5)
                    btn.setTextColor(Color.WHITE)
                }
            }.apply {
                textSize = 12f
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(6) }
            }
            if (mult == mouseSpeed) {
                b.background = roundedBox(accentColor, Color.TRANSPARENT, 5)
                b.setTextColor(Color.WHITE)
            }
            speedBtns.add(b)
            topBar.addView(b)
        }
        col.addView(topBar)

        // Full-height precision Touchpad surface
        val pad = TextView(this).apply {
            text = "1 dedo: mover e tocar para clicar\n2 dedos: rolar página ou tocar para botão direito"
            textSize = 12.5f
            typeface = fontBody
            setTextColor(mutedColor)
            gravity = Gravity.CENTER
            background = roundedBox(canvasColor, lineColor, 6)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = dp(10)
            }
        }

        var lastX = 0f
        var lastY = 0f
        var remX = 0f
        var remY = 0f
        var downTime = 0L
        var maxPointers = 0
        var totalMove = 0f

        pad.setOnTouchListener { v, ev ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = ev.x; lastY = ev.y
                    remX = 0f; remY = 0f
                    downTime = System.currentTimeMillis()
                    maxPointers = 1
                    totalMove = 0f
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    maxPointers = maxOf(maxPointers, ev.pointerCount)
                    lastX = ev.x; lastY = ev.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dxRaw = ev.x - lastX
                    val dyRaw = ev.y - lastY
                    lastX = ev.x; lastY = ev.y
                    totalMove += abs(dxRaw) + abs(dyRaw)

                    if (ev.pointerCount >= 2) {
                        val wheel = (-dyRaw * 3.0f).toInt()
                        if (abs(wheel) >= 4) {
                            MultiDockService.sendEventToPc("input", "mouse.scroll", JSONObject().put("delta", wheel))
                        }
                    } else {
                        remX += dxRaw * mouseSpeed
                        remY += dyRaw * mouseSpeed
                        val sendX = remX.toInt()
                        val sendY = remY.toInt()
                        if (sendX != 0 || sendY != 0) {
                            remX -= sendX
                            remY -= sendY
                            MultiDockService.sendEventToPc(
                                "input",
                                "mouse.move",
                                JSONObject().put("dx", sendX).put("dy", sendY),
                            )
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val elapsed = System.currentTimeMillis() - downTime
                    if (totalMove < dp(12) && elapsed < 260) {
                        val btn = if (maxPointers >= 2) "right" else "left"
                        MultiDockService.sendEventToPc("input", "mouse.click", JSONObject().put("button", btn))
                    }
                    true
                }
                else -> true
            }
        }
        col.addView(pad)

        // Tactile hardware-style Left / Right click bar
        val clickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        clickRow.addView(secondaryButton("Botão esquerdo") {
            MultiDockService.sendEventToPc("input", "mouse.click", JSONObject().put("button", "left"))
        }.apply {
            setPadding(dp(12), dp(14), dp(12), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) }
        })
        clickRow.addView(secondaryButton("Botão direito") {
            MultiDockService.sendEventToPc("input", "mouse.click", JSONObject().put("button", "right"))
        }.apply {
            setPadding(dp(12), dp(14), dp(12), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(5) }
        })
        col.addView(clickRow)

        return col
    }

    private fun buildKeyboardTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }

        col.addView(sectionLabel("DIGITAÇÃO"))
        val input = EditText(this).apply {
            hint = "Digite aqui para enviar ao computador..."
            setHintTextColor(mutedColor)
            setTextColor(inkColor)
            typeface = fontBody
            textSize = 14.5f
            background = roundedBox(canvasColor, lineColor, 6)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        col.addView(input)

        val sendRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sendRow.addView(primaryButton("Enviar texto") {
            val txt = input.text.toString()
            if (txt.isNotEmpty()) {
                MultiDockService.sendEventToPc("input", "keyboard.text", JSONObject().put("text", txt))
                input.setText("")
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        })
        sendRow.addView(secondaryButton("Enter") {
            MultiDockService.sendEventToPc("input", "keyboard.key", JSONObject().put("key", "enter"))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
        })
        sendRow.addView(secondaryButton("Apagar") {
            MultiDockService.sendEventToPc("input", "keyboard.key", JSONObject().put("key", "backspace"))
        })
        col.addView(sendRow)

        col.addView(spacer(20))
        col.addView(hairline())
        col.addView(spacer(16))

        col.addView(sectionLabel("TECLAS ESPECIAIS"))
        col.addView(keyRow(listOf("Esc" to "escape", "Tab" to "tab", "Ctrl" to "ctrl", "Alt" to "alt", "Win" to "win", "Del" to "delete")))
        col.addView(spacer(8))
        col.addView(keyRow(listOf("←" to "left", "↑" to "up", "↓" to "down", "→" to "right", "Espaço" to "space")))

        col.addView(spacer(20))
        col.addView(hairline())
        col.addView(spacer(16))

        col.addView(sectionLabel("MÍDIA E VOLUME"))
        col.addView(mediaRow(listOf("Vol -" to "vol_down", "Mudo" to "vol_mute", "Vol +" to "vol_up", "Play/Pause" to "play_pause")))

        scroll.addView(col)
        return scroll
    }



    private fun keyRow(keys: List<Pair<String, String>>): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            keys.forEachIndexed { i, (label, keyName) ->
                addView(secondaryButton(label) {
                    MultiDockService.sendEventToPc("input", "keyboard.key", JSONObject().put("key", keyName))
                }.apply {
                    textSize = 12.5f
                    setPadding(dp(4), dp(11), dp(4), dp(11))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > 0) marginStart = dp(5)
                    }
                })
            }
        }

    private fun mediaRow(cmds: List<Pair<String, String>>): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            cmds.forEachIndexed { i, (label, cmd) ->
                addView(secondaryButton(label) {
                    MultiDockService.sendEventToPc("input", "media", JSONObject().put("command", cmd))
                }.apply {
                    textSize = 12f
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > 0) marginStart = dp(5)
                    }
                })
            }
        }

    private fun buildGamepadTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }

        col.addView(sectionLabel("RECEPTOR DEDICADO"))
        col.addView(itemTitle("Modo tela preta bloqueada"))
        gpDeviceStatus = itemSub("Aguardando controle Bluetooth pareado...")
        col.addView(gpDeviceStatus)
        col.addView(primaryButton("Ativar Modo Receptor") {
            setReceiverMode(true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        })
        col.addView(secondaryButton("Ativar Controle USB-C (Vibração Direta)") {
            if (!MultiDockService.isRunning) {
                ContextCompat.startForegroundService(this, Intent(this, MultiDockService::class.java))
            }
            val drv = MultiDockService.usbXInputDriver
            if (drv != null) {
                val ok = drv.scanAndConnect(requestPermission = true)
                Toast.makeText(
                    this,
                    if (ok) "Controle USB-C conectado (${drv.activeDeviceName})!" else "Aceite a permissão USB ou plugue o controle no USB-C.",
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                Toast.makeText(this, "Serviço iniciando, tente novamente.", Toast.LENGTH_SHORT).show()
            }
        })

        col.addView(spacer(22))
        col.addView(hairline())
        col.addView(spacer(16))

        col.addView(sectionLabel("CALIBRAÇÃO"))
        val dzLabel = TextView(this).apply {
            text = "Zona morta (anti-drift): ${(gpDeadzone * 100).toInt()}%"
            textSize = 13f
            typeface = fontBodyMed
            setTextColor(inkColor)
            setPadding(0, dp(4), 0, dp(4))
        }
        val dzBar = SeekBar(this).apply {
            max = 25
            progress = (gpDeadzone * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    gpDeadzone = value / 100f
                    dzLabel.text = "Zona morta (anti-drift): $value%"
                    saveGamepadPrefs()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val sensLabel = TextView(this).apply {
            text = "Sensibilidade dos analógicos: ${"%.2f".format(gpSensitivity)}x"
            textSize = 13f
            typeface = fontBodyMed
            setTextColor(inkColor)
            setPadding(0, dp(12), 0, dp(4))
        }
        val sensBar = SeekBar(this).apply {
            max = 100
            progress = ((gpSensitivity - 0.5f) * 100).toInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    gpSensitivity = 0.5f + (value / 100f)
                    sensLabel.text = "Sensibilidade dos analógicos: ${"%.2f".format(gpSensitivity)}x"
                    saveGamepadPrefs()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        col.addView(dzLabel)
        col.addView(dzBar)
        col.addView(sensLabel)
        col.addView(sensBar)
        col.addView(spacer(10))
        col.addView(settingSwitch("Inverter eixo Y (analógico direito)", gpInvertRightY) {
            gpInvertRightY = it
            saveGamepadPrefs()
        })
        col.addView(settingSwitch("Layout Nintendo (A↔B / X↔Y)", gpSwapNintendo) {
            gpSwapNintendo = it
            saveGamepadPrefs()
        })
        col.addView(settingSwitch("Gatilho rápido (Hair-Trigger LT/RT)", gpHairTrigger) {
            gpHairTrigger = it
            saveGamepadPrefs()
        })
        col.addView(settingSwitch("Mira por Giroscópio (Gyro → Analógico Dir.)", gpGyroEnabled) {
            gpGyroEnabled = it
            saveGamepadPrefs()
            updateGyroRegistration()
        })
        val gyroSensLabel = TextView(this).apply {
            text = "Sensibilidade do giroscópio: ${"%.2f".format(gpGyroSensitivity)}x"
            textSize = 13f
            typeface = fontBodyMed
            setTextColor(inkColor)
            setPadding(0, dp(8), 0, dp(4))
        }
        val gyroSensBar = SeekBar(this).apply {
            max = 100
            progress = ((gpGyroSensitivity - 0.1f) * 100).toInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    gpGyroSensitivity = 0.1f + (value / 100f)
                    gyroSensLabel.text = "Sensibilidade do giroscópio: ${"%.2f".format(gpGyroSensitivity)}x"
                    saveGamepadPrefs()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        col.addView(gyroSensLabel)
        col.addView(gyroSensBar)
        col.addView(settingSwitch("Modo compatibilidade (Teclado/iCade → Gamepad)", gpCompatKeyboard) {
            gpCompatKeyboard = it
            saveGamepadPrefs()
        })

        scroll.addView(col)
        return scroll
    }

    private fun buildScreenTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }

        col.addView(sectionLabel("SEGUNDA TELA"))
        col.addView(itemTitle("Monitor estendido do PC"))
        screenStatusLabel = itemSub("Toque abaixo para conectar o celular como tela do computador.")
        col.addView(screenStatusLabel)

        col.addView(primaryButton("Iniciar 2ª Tela (Horizontal)") {
            requestStartScreen(landscape = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        })

        col.addView(secondaryButton("Iniciar 2ª Tela (Vertical)") {
            requestStartScreen(landscape = false)
        })

        scroll.addView(col)
        return scroll
    }

    private fun requestStartScreen(landscape: Boolean) {
        if (!MultiDockService.isRunning) {
            Toast.makeText(this, "Ative o serviço na aba Conexão primeiro.", Toast.LENGTH_SHORT).show()
            return
        }
        val existingUrl = MultiDockService.activeScreenUrl
        if (!existingUrl.isNullOrBlank()) {
            openScreenViewer(existingUrl, landscape = landscape)
            return
        }
        pendingScreenAutoOpen = true
        pendingScreenLandscape = landscape
        screenStatusLabel.text = "Conectando ao monitor do PC..."
        val dm = resources.displayMetrics
        val longSide = maxOf(dm.widthPixels, dm.heightPixels)
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        val reqW = if (landscape) longSide else shortSide
        val reqH = if (landscape) shortSide else longSide
        MultiDockService.sendEventToPc(
            "screen",
            "connect",
            JSONObject().put("phone_w", reqW).put("phone_h", reqH).put("fps", 30),
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildScreenOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        screenImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setOnTouchListener { v, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_UP && v.width > 0 && v.height > 0) {
                    val nx = (ev.x / v.width).coerceIn(0f, 1f)
                    val ny = (ev.y / v.height).coerceIn(0f, 1f)
                    MultiDockService.sendEventToPc(
                        "screen",
                        "touch",
                        JSONObject().put("nx", nx.toDouble()).put("ny", ny.toDouble()).put("click", true),
                    )
                }
                true
            }
        }

        val closeBtn = TextView(this).apply {
            text = "SAIR"
            textSize = 12f
            typeface = fontDisplayBold
            letterSpacing = 0.06f
            setTextColor(Color.WHITE)
            background = roundedBox(Color.argb(170, 24, 24, 27), Color.argb(180, 255, 255, 255), 5)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply { setMargins(0, dp(12), dp(12), 0) }
            setOnClickListener {
                closeScreenViewer()
                MultiDockService.sendEventToPc("screen", "disconnect", JSONObject())
            }
        }

        overlay.addView(screenImageView)
        overlay.addView(closeBtn)
        return overlay
    }

    private fun openScreenViewer(url: String, landscape: Boolean) {
        closeScreenViewer()
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val insets = WindowCompat.getInsetsController(window, window.decorView)
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets.hide(WindowInsetsCompat.Type.systemBars())
        screenOverlay.visibility = View.VISIBLE

        screenStreaming.set(true)
        screenThread = Thread({
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    connect()
                }
                val input = BufferedInputStream(conn.inputStream, 32_768)
                val frameBuf = ByteArrayOutputStream(65_536)
                val decodeOpts = BitmapFactory.Options().apply { inMutable = true }
                var reusableBmp: android.graphics.Bitmap? = null
                var prev = -1
                var inFrame = false
                while (screenStreaming.get()) {
                    val b = input.read()
                    if (b == -1) break
                    if (!inFrame) {
                        if (prev == 0xFF && b == 0xD8) {
                            frameBuf.reset()
                            frameBuf.write(0xFF)
                            frameBuf.write(0xD8)
                            inFrame = true
                        }
                    } else {
                        frameBuf.write(b)
                        if (prev == 0xFF && b == 0xD9) {
                            val bytes = frameBuf.toByteArray()
                            decodeOpts.inBitmap = reusableBmp
                            val bmp = try {
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                            } catch (_: IllegalArgumentException) {
                                decodeOpts.inBitmap = null
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                            }
                            if (bmp != null) {
                                reusableBmp = bmp
                                runOnUiThread {
                                    if (screenStreaming.get()) screenImageView.setImageBitmap(bmp)
                                }
                            }
                            inFrame = false
                        }
                    }
                    prev = b
                }
            } catch (_: Exception) {
                runOnUiThread {
                    if (screenStreaming.get()) {
                        Toast.makeText(this, "Transmissão de tela encerrada.", Toast.LENGTH_SHORT).show()
                        closeScreenViewer()
                    }
                }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }, "MultiDock-Screen").apply { start() }
    }

    private fun closeScreenViewer() {
        screenStreaming.set(false)
        screenThread?.interrupt()
        screenThread = null
        screenOverlay.visibility = View.GONE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (!receiverModeActive) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        }
    }

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun settingSwitch(label: String, initial: Boolean, onChange: (Boolean) -> Unit): Switch =
        Switch(this).apply {
            text = label
            isChecked = initial
            typeface = fontBody
            setTextColor(inkColor)
            textSize = 13.5f
            setPadding(0, dp(10), 0, dp(6))
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }

    override fun onStart() {
        super.onStart()
        refreshStatusUi()
        updateGyroRegistration()

        MultiDockService.pairConfirmListener = { clientName, code, callback ->
            runOnUiThread {
                val formatted = "${code.substring(0, 3)} ${code.substring(3)}"
                AlertDialog.Builder(this)
                    .setTitle("Confirmar pareamento")
                    .setMessage("Permitir que \"$clientName\" se conecte com o código $formatted?")
                    .setCancelable(false)
                    .setPositiveButton("Permitir") { _, _ ->
                        codeDisplay.text = "PAREADO"
                        codeHint.text = "Conectado com $clientName."
                        callback(true)
                    }
                    .setNegativeButton("Recusar") { _, _ ->
                        codeDisplay.text = "— — —  — — —"
                        codeHint.text = "Pareamento recusado."
                        callback(false)
                    }
                    .show()
            }
        }

        MultiDockService.screenStateListener = { url, mon ->
            runOnUiThread {
                screenStatusLabel.text = if (!url.isNullOrBlank()) {
                    "Conectado: $mon"
                } else {
                    "Toque abaixo para conectar o celular como tela do computador."
                }
                if (!url.isNullOrBlank() && pendingScreenAutoOpen) {
                    pendingScreenAutoOpen = false
                    openScreenViewer(url, landscape = pendingScreenLandscape)
                } else if (url.isNullOrBlank() && screenStreaming.get()) {
                    closeScreenViewer()
                }
            }
        }
        val activeUrl = MultiDockService.activeScreenUrl
        if (!activeUrl.isNullOrBlank()) {
            screenStatusLabel.text = "Pronto para exibir: ${MultiDockService.activeScreenMonitor}"
        }
    }

    override fun onStop() {
        MultiDockService.pairConfirmListener = null
        MultiDockService.screenStateListener = null
        sensorManager?.unregisterListener(gyroListener)
        closeScreenViewer()
        super.onStop()
    }

    private fun updateGyroRegistration() {
        val sm = sensorManager ?: (getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.also {
            sensorManager = it
        } ?: return
        sm.unregisterListener(gyroListener)
        gyroRxOffset = 0f
        gyroRyOffset = 0f
        if (gpGyroEnabled) {
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            if (gyro != null) {
                sm.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_GAME)
            }
        }
    }

    private fun getOrCreateSlot(deviceId: Int, devName: String): GamepadSlotState {
        val existing = gpSlots[deviceId]
        if (existing != null) {
            if (devName.isNotBlank()) existing.deviceName = devName
            return existing
        }
        if (gpSlots.size >= 4) {
            return gpSlots.values.first()
        }
        val slot = GamepadSlotState(deviceId = deviceId, deviceName = devName)
        gpSlots[deviceId] = slot
        updateDetectedGamepadLabel()
        if (devName.isNotBlank()) {
            MultiDockService.sendEventToPc(
                "gamepad",
                "hello",
                JSONObject().put("device_id", deviceId).put("device", devName),
            )
        }
        return slot
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isGamepad = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (event.source and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
        val isCompatKey = gpCompatKeyboard && event.deviceId > 0 && currentFocus !is EditText
        if ((isGamepad || isCompatKey) && MultiDockService.isRunning) {
            if (event.repeatCount > 0) return true
            val devName = event.device?.name.orEmpty().ifBlank { "Controle ${event.deviceId}" }
            val slot = getOrCreateSlot(event.deviceId, devName)
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_L2) {
                slot.lt = if (event.action == KeyEvent.ACTION_DOWN) 1f else 0f
                emitGamepadState(slot, force = true)
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_R2) {
                slot.rt = if (event.action == KeyEvent.ACTION_DOWN) 1f else 0f
                emitGamepadState(slot, force = true)
                return true
            }
            val bit = mapKeyCodeToBit(event.keyCode)
                .takeIf { it != 0 }
                ?: if (isCompatKey) mapCompatKeyToBit(event.keyCode) else 0
            if (bit != 0) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    slot.buttons = slot.buttons or bit
                    emitGamepadState(slot, force = true)
                    return true
                } else if (event.action == KeyEvent.ACTION_UP) {
                    slot.buttons = slot.buttons and bit.inv()
                    emitGamepadState(slot, force = true)
                    return true
                }
            }
        }
        if (receiverModeActive && event.keyCode == KeyEvent.KEYCODE_BACK) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val isJoystick = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (isJoystick && event.action == MotionEvent.ACTION_MOVE && MultiDockService.isRunning) {
            val dev = event.device
            val devName = dev?.name.orEmpty().ifBlank { "Controle ${event.deviceId}" }
            val slot = getOrCreateSlot(event.deviceId, devName)

            slot.lx = processAxis(event.getAxisValue(MotionEvent.AXIS_X))
            slot.ly = processAxis(event.getAxisValue(MotionEvent.AXIS_Y))

            // Automatic fallback: AXIS_Z/AXIS_RZ (standard) or AXIS_RX/AXIS_RY (generic/Ipega/USB pads)
            val useAltRight = dev?.getMotionRange(MotionEvent.AXIS_Z, event.source) == null &&
                dev?.getMotionRange(MotionEvent.AXIS_RX, event.source) != null
            val rawRx = if (useAltRight) event.getAxisValue(MotionEvent.AXIS_RX) else event.getAxisValue(MotionEvent.AXIS_Z)
            val rawRyVal = if (useAltRight) event.getAxisValue(MotionEvent.AXIS_RY) else event.getAxisValue(MotionEvent.AXIS_RZ)
            slot.rx = processAxis(rawRx)
            val rawRy = processAxis(rawRyVal)
            slot.ry = if (gpInvertRightY) -rawRy else rawRy

            val rawLt = maxOf(
                event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_BRAKE),
                event.getAxisValue(MotionEvent.AXIS_THROTTLE),
            ).coerceIn(0f, 1f)
            val rawRt = maxOf(
                event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_GAS),
            ).coerceIn(0f, 1f)
            slot.lt = if (gpHairTrigger && rawLt > 0.15f) 1f else rawLt
            slot.rt = if (gpHairTrigger && rawRt > 0.15f) 1f else rawRt

            val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            slot.buttons = slot.buttons and ((1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13)).inv()
            if (hatY < -0.5f) slot.buttons = slot.buttons or (1 shl 10)
            if (hatY > 0.5f) slot.buttons = slot.buttons or (1 shl 11)
            if (hatX < -0.5f) slot.buttons = slot.buttons or (1 shl 12)
            if (hatX > 0.5f) slot.buttons = slot.buttons or (1 shl 13)

            emitGamepadState(slot, force = false)
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun updateDetectedGamepadLabel() {
        if (gpSlots.isEmpty()) return
        val summary = gpSlots.values.mapIndexed { idx, s ->
            "P${idx + 1}: ${s.deviceName.ifBlank { "Controle ${idx + 1}" }}"
        }.joinToString(" · ")
        val label = "Controles ativos (${gpSlots.size}/4): $summary"
        if (gpDeviceStatus.text != label) {
            gpDeviceStatus.text = label
            receiverDeviceHint.text = "${summary.uppercase()} -> PC"
        }
    }

    private fun processAxis(v: Float): Float {
        if (abs(v) < gpDeadzone) return 0f
        return (v * gpSensitivity).coerceIn(-1f, 1f)
    }

    private fun mapKeyCodeToBit(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> if (gpSwapNintendo) 1 shl 1 else 1 shl 0
        KeyEvent.KEYCODE_BUTTON_B -> if (gpSwapNintendo) 1 shl 0 else 1 shl 1
        KeyEvent.KEYCODE_BUTTON_X -> if (gpSwapNintendo) 1 shl 3 else 1 shl 2
        KeyEvent.KEYCODE_BUTTON_Y -> if (gpSwapNintendo) 1 shl 2 else 1 shl 3
        KeyEvent.KEYCODE_BUTTON_L1 -> 1 shl 4
        KeyEvent.KEYCODE_BUTTON_R1 -> 1 shl 5
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK -> 1 shl 6
        KeyEvent.KEYCODE_BUTTON_START -> 1 shl 7
        KeyEvent.KEYCODE_BUTTON_THUMBL -> 1 shl 8
        KeyEvent.KEYCODE_BUTTON_THUMBR -> 1 shl 9
        KeyEvent.KEYCODE_DPAD_UP -> 1 shl 10
        KeyEvent.KEYCODE_DPAD_DOWN -> 1 shl 11
        KeyEvent.KEYCODE_DPAD_LEFT -> 1 shl 12
        KeyEvent.KEYCODE_DPAD_RIGHT -> 1 shl 13
        KeyEvent.KEYCODE_BUTTON_MODE -> 1 shl 14
        else -> 0
    }

    private fun mapCompatKeyToBit(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_W -> 1 shl 10
        KeyEvent.KEYCODE_S -> 1 shl 11
        KeyEvent.KEYCODE_A -> 1 shl 12
        KeyEvent.KEYCODE_D -> 1 shl 13
        KeyEvent.KEYCODE_J, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER -> 1 shl 0
        KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_ESCAPE -> 1 shl 1
        KeyEvent.KEYCODE_U -> 1 shl 2
        KeyEvent.KEYCODE_I -> 1 shl 3
        KeyEvent.KEYCODE_Q -> 1 shl 4
        KeyEvent.KEYCODE_E -> 1 shl 5
        KeyEvent.KEYCODE_TAB -> 1 shl 6
        KeyEvent.KEYCODE_P -> 1 shl 7
        else -> 0
    }

    private fun emitGamepadState(slot: GamepadSlotState, force: Boolean) {
        val now = System.currentTimeMillis()
        // 0ms delay on every button press/release (force=true); 250Hz (4ms) for analog motion
        if (!force && now - slot.lastSendMs < 4) return
        slot.lastSendMs = now
        val isPrimary = gpSlots.values.firstOrNull()?.deviceId == slot.deviceId
        val effRx = (slot.rx + if (isPrimary && gpGyroEnabled) gyroRxOffset else 0f).coerceIn(-1f, 1f)
        val effRy = (slot.ry + if (isPrimary && gpGyroEnabled) gyroRyOffset else 0f).coerceIn(-1f, 1f)
        val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('G'.code.toByte())
        buf.put('P'.code.toByte())
        buf.putInt(++gpPacketSeq)
        buf.putInt(slot.deviceId)
        buf.putShort(slot.buttons.toShort())
        buf.putShort((slot.lx * 32767f).toInt().coerceIn(-32767, 32767).toShort())
        buf.putShort((slot.ly * 32767f).toInt().coerceIn(-32767, 32767).toShort())
        buf.putShort((effRx * 32767f).toInt().coerceIn(-32767, 32767).toShort())
        buf.putShort((effRy * 32767f).toInt().coerceIn(-32767, 32767).toShort())
        buf.putShort((slot.lt * 32767f).toInt().coerceIn(0, 32767).toShort())
        buf.putShort((slot.rt * 32767f).toInt().coerceIn(0, 32767).toShort())
        MultiDockService.sendBinaryToPc(buf.array())
    }

    private fun loadGamepadPrefs() {
        val p = getSharedPreferences(GP_PREFS, Context.MODE_PRIVATE)
        gpDeadzone = p.getFloat("deadzone", 0.06f)
        gpSensitivity = p.getFloat("sensitivity", 1.0f)
        gpInvertRightY = p.getBoolean("invert_ry", false)
        gpSwapNintendo = p.getBoolean("swap_nintendo", false)
        gpHairTrigger = p.getBoolean("hair_trigger", false)
        gpGyroEnabled = p.getBoolean("gyro_enabled", false)
        gpGyroSensitivity = p.getFloat("gyro_sens", 0.45f)
        gpCompatKeyboard = p.getBoolean("compat_keyboard", false)
    }

    private fun saveGamepadPrefs() {
        getSharedPreferences(GP_PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("deadzone", gpDeadzone)
            .putFloat("sensitivity", gpSensitivity)
            .putBoolean("invert_ry", gpInvertRightY)
            .putBoolean("swap_nintendo", gpSwapNintendo)
            .putBoolean("hair_trigger", gpHairTrigger)
            .putBoolean("gyro_enabled", gpGyroEnabled)
            .putFloat("gyro_sens", gpGyroSensitivity)
            .putBoolean("compat_keyboard", gpCompatKeyboard)
            .apply()
    }

    private fun refreshStatusUi() {
        val active = MultiDockService.isRunning
        statusLabel.text = if (active) "ONLINE" else "OFF"
        statusLabel.setTextColor(if (active) okColor else mutedColor)
        toggleBtn.text = if (active) "Desativar serviço" else "Ativar serviço"
        toggleBtn.background = if (active) {
            roundedBox(accentColor, Color.TRANSPARENT, 6)
        } else {
            pressableButtonBg(canvasColor, lineColor, 6)
        }
    }

    private fun selectTab(idx: Int) {
        val tabs = listOf(tabConn, tabMouse, tabKeyboard, tabGamepad, tabScreen)
        tabs.forEachIndexed { i, v -> v.visibility = if (i == idx) View.VISIBLE else View.GONE }
        navButtons.forEachIndexed { i, b ->
            val selected = i == idx
            b.setTextColor(if (selected) Color.WHITE else mutedColor)
            b.typeface = if (selected) fontDisplayBold else fontDisplaySemi
            b.background = if (selected) roundedBox(railActiveColor, Color.TRANSPARENT, 6) else null
        }
    }

    private fun sectionLabel(text: String) = TextView(this).apply {
        this.text = text
        textSize = 11f
        typeface = fontBodyMed
        letterSpacing = 0.08f
        setTextColor(mutedColor)
        setPadding(0, 0, 0, dp(8))
    }

    private fun itemTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 17f
        typeface = fontDisplayBold
        setTextColor(inkColor)
        setPadding(0, 0, 0, dp(4))
    }

    private fun itemSub(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        typeface = fontBody
        setTextColor(mutedColor)
        setPadding(0, 0, 0, dp(12))
    }

    private fun hairline() = View(this).apply {
        setBackgroundColor(lineColor)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun spacer(heightDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    private fun primaryButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14.5f
        typeface = fontDisplaySemi
        letterSpacing = 0.01f
        setTextColor(Color.WHITE)
        background = pressableButtonBg(canvasColor, Color.parseColor("#2B354A"), 6)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        setOnClickListener { onClick() }
    }

    private fun secondaryButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13.5f
        typeface = fontDisplaySemi
        setTextColor(inkColor)
        background = pressableButtonBg(canvasColor, lineColor, 6)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setOnClickListener { onClick() }
    }

    private fun pressableButtonBg(idleFill: Int, stroke: Int, radiusDp: Int): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), roundedBox(accentColor, accentColor, radiusDp))
            addState(intArrayOf(), roundedBox(idleFill, stroke, radiusDp))
        }

    private fun navButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        typeface = fontDisplaySemi
        setBackgroundColor(Color.TRANSPARENT)
        setPadding(dp(4), dp(8), dp(4), dp(8))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(3), 0, dp(3), 0)
        }
        setOnClickListener { onClick() }
    }

    private fun roundedBox(fill: Int, stroke: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        }
    }
}
