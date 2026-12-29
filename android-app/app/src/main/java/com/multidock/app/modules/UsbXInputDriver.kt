package com.multidock.app.modules

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Process
import com.multidock.app.service.MultiDockService
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct Android USB Host (UsbManager) driver for wired Xbox 360 / XInput controllers (e.g. EasySMX M15 USB-C).
 * Bypasses Android's xpad kernel driver (which lacks CONFIG_JOYSTICK_XPAD_FF) to provide:
 *  - Independent dual-motor rumble (Left large + Right small) with instant stop
 *  - Ultra-low-latency 20-byte USB input polling -> 24-byte binary "GP" frames even in background
 */
class UsbXInputDriver(private val context: Context) {
    companion object {
        const val ACTION_USB_PERMISSION = "com.multidock.app.USB_XINPUT_PERMISSION"
        private const val USB_DEVICE_ID = 9001
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val running = AtomicBoolean(false)
    private var connection: UsbDeviceConnection? = null
    private var claimedInterface: UsbInterface? = null
    private var inEndpoint: UsbEndpoint? = null
    private var outEndpoint: UsbEndpoint? = null
    private var readerThread: Thread? = null
    private var receiverRegistered = false
    private var packetSeq = 0

    @Volatile
    var activeDeviceName: String = ""
        private set

    val isActive: Boolean
        get() = running.get() && connection != null && outEndpoint != null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    @Suppress("DEPRECATION")
                    val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (granted && dev != null) {
                        openDevice(dev)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    scanAndConnect(requestPermission = true)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    closeConnection()
                }
            }
        }
    }

    fun start() {
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_USB_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(usbReceiver, filter)
            }
            receiverRegistered = true
        }
        scanAndConnect(requestPermission = true)
    }

    fun scanAndConnect(requestPermission: Boolean = true): Boolean {
        if (isActive) return true
        val device = findXInputDevice() ?: return false
        if (usbManager.hasPermission(device)) {
            return openDevice(device)
        }
        if (requestPermission) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_USB_PERMISSION).setPackage(context.packageName), flags)
            usbManager.requestPermission(device, pi)
        }
        return false
    }

    private fun findXInputDevice(): UsbDevice? {
        for (dev in usbManager.deviceList.values) {
            if (findXInputInterface(dev) != null) return dev
        }
        return null
    }

    private fun findXInputInterface(dev: UsbDevice): UsbInterface? {
        for (i in 0 until dev.interfaceCount) {
            val intf = dev.getInterface(i)
            val isXInputClass = intf.interfaceClass == 255 && intf.interfaceSubclass == 93 && intf.interfaceProtocol == 1
            val isXbox360Id = dev.vendorId == 0x045E && (dev.productId == 0x028E || dev.productId == 0x02A1)
            if (isXInputClass || (isXbox360Id && i == 0)) {
                return intf
            }
        }
        return null
    }

    @Synchronized
    private fun openDevice(dev: UsbDevice): Boolean {
        closeConnection()
        val intf = findXInputInterface(dev) ?: return false
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.direction == UsbConstants.USB_DIR_IN && epIn == null) epIn = ep
            if (ep.direction == UsbConstants.USB_DIR_OUT && epOut == null) epOut = ep
        }
        if (epIn == null || epOut == null) return false

        val conn = usbManager.openDevice(dev) ?: return false
        if (!conn.claimInterface(intf, true)) {
            conn.close()
            return false
        }

        connection = conn
        claimedInterface = intf
        inEndpoint = epIn
        outEndpoint = epOut
        activeDeviceName = (dev.productName ?: "Xbox 360 USB").take(64)
        running.set(true)

        // Set Player 1 LED solid on Xbox 360 controller
        runCatching {
            val led = byteArrayOf(0x01, 0x03, 0x06)
            conn.bulkTransfer(epOut, led, led.size, 100)
        }

        MultiDockService.sendEventToPc(
            "gamepad",
            "hello",
            JSONObject().put("device_id", USB_DEVICE_ID).put("device", "$activeDeviceName (USB)"),
        )

        readerThread = Thread({ readLoop(conn, epIn) }, "MultiDock-UsbXInput").apply { start() }
        return true
    }

    private fun readLoop(conn: UsbDeviceConnection, epIn: UsbEndpoint) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val raw = ByteArray(epIn.maxPacketSize.coerceAtLeast(32))
        val outBuf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        var lastButtons = -1
        var lastSendMs = 0L

        while (running.get()) {
            val n = try {
                conn.bulkTransfer(epIn, raw, raw.size, 50)
            } catch (_: Exception) {
                break
            }
            if (n < 14) continue
            // Standard 20-byte Xbox 360 USB input report: [0x00, 0x14, ...]
            if (raw[0].toInt() != 0x00 || (raw[1].toInt() and 0xFF) < 0x14) continue

            val b2 = raw[2].toInt() and 0xFF
            val b3 = raw[3].toInt() and 0xFF
            var mask = 0
            if ((b2 and 0x01) != 0) mask = mask or (1 shl 10) // UP
            if ((b2 and 0x02) != 0) mask = mask or (1 shl 11) // DOWN
            if ((b2 and 0x04) != 0) mask = mask or (1 shl 12) // LEFT
            if ((b2 and 0x08) != 0) mask = mask or (1 shl 13) // RIGHT
            if ((b2 and 0x10) != 0) mask = mask or (1 shl 7)  // START
            if ((b2 and 0x20) != 0) mask = mask or (1 shl 6)  // BACK
            if ((b2 and 0x40) != 0) mask = mask or (1 shl 8)  // L3
            if ((b2 and 0x80) != 0) mask = mask or (1 shl 9)  // R3

            if ((b3 and 0x01) != 0) mask = mask or (1 shl 4)  // LB
            if ((b3 and 0x02) != 0) mask = mask or (1 shl 5)  // RB
            if ((b3 and 0x04) != 0) mask = mask or (1 shl 14) // GUIDE
            if ((b3 and 0x10) != 0) mask = mask or (1 shl 0)  // A
            if ((b3 and 0x20) != 0) mask = mask or (1 shl 1)  // B
            if ((b3 and 0x40) != 0) mask = mask or (1 shl 2)  // X
            if ((b3 and 0x80) != 0) mask = mask or (1 shl 3)  // Y

            val now = System.currentTimeMillis()
            val buttonChanged = mask != lastButtons
            if (!buttonChanged && now - lastSendMs < 4) continue
            lastButtons = mask
            lastSendMs = now

            val lt = ((raw[4].toInt() and 0xFF) * 32767) / 255
            val rt = ((raw[5].toInt() and 0xFF) * 32767) / 255

            val lx = ((raw[7].toInt() shl 8) or (raw[6].toInt() and 0xFF)).coerceIn(-32767, 32767)
            // Xbox USB Y is +up/-down; negate so PC's Android-convention inverter yields +up/-down
            val ly = (-((raw[9].toInt() shl 8) or (raw[8].toInt() and 0xFF))).coerceIn(-32767, 32767)
            val rx = ((raw[11].toInt() shl 8) or (raw[10].toInt() and 0xFF)).coerceIn(-32767, 32767)
            val ry = (-((raw[13].toInt() shl 8) or (raw[12].toInt() and 0xFF))).coerceIn(-32767, 32767)

            outBuf.clear()
            outBuf.put('G'.code.toByte())
            outBuf.put('P'.code.toByte())
            outBuf.putInt(++packetSeq)
            outBuf.putInt(USB_DEVICE_ID)
            outBuf.putShort(mask.toShort())
            outBuf.putShort(lx.toShort())
            outBuf.putShort(ly.toShort())
            outBuf.putShort(rx.toShort())
            outBuf.putShort(ry.toShort())
            outBuf.putShort(lt.toShort())
            outBuf.putShort(rt.toShort())
            MultiDockService.sendBinaryToPc(outBuf.array().copyOf())
        }
    }

    /** Sends the exact 8-byte Xbox 360 USB rumble report directly to the Left (large) and Right (small) motors. */
    fun rumble(large: Int, small: Int): Boolean {
        val conn = connection ?: return false
        val epOut = outEndpoint ?: return false
        if (!running.get()) return false
        val pkt = byteArrayOf(
            0x00,
            0x08,
            0x00,
            large.coerceIn(0, 255).toByte(),
            small.coerceIn(0, 255).toByte(),
            0x00,
            0x00,
            0x00,
        )
        return try {
            conn.bulkTransfer(epOut, pkt, pkt.size, 100) >= 0
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    private fun closeConnection() {
        if (running.getAndSet(false)) {
            runCatching {
                val conn = connection
                val epOut = outEndpoint
                if (conn != null && epOut != null) {
                    val stopPkt = byteArrayOf(0x00, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
                    conn.bulkTransfer(epOut, stopPkt, stopPkt.size, 100)
                }
            }
        }
        readerThread?.interrupt()
        readerThread = null
        runCatching {
            val intf = claimedInterface
            if (intf != null) connection?.releaseInterface(intf)
        }
        runCatching { connection?.close() }
        connection = null
        claimedInterface = null
        inEndpoint = null
        outEndpoint = null
        activeDeviceName = ""
    }

    fun stop() {
        closeConnection()
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
    }
}
