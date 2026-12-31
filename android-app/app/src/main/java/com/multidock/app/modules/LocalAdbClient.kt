package com.multidock.app.modules

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Embedded on-device Wireless ADB client (Android 11+) using libadb-android.
 * Allows MultiDock to execute ScreenPowerHelper (POWER_MODE_OFF / NORMAL) directly on localhost
 * without needing a PC connected — just a one-time 6-digit Wireless Debugging pairing via notification.
 */
object LocalAdbClient {
    const val ACTION_PAIR_SUBMIT = "com.multidock.app.LOCAL_ADB_PAIR_SUBMIT"
    const val EXTRA_PAIR_CODE = "pair_code"
    private const val PREFS = "multidock_local_adb"
    private const val KEY_PAIRED = "paired"
    private const val CHANNEL_ID = "multidock_local_adb_pair"
    private const val NOTIF_ID = 2042

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var manager: MultiDockAdbManager? = null

    @Volatile
    private var discoveredPairHost: String = "127.0.0.1"

    @Volatile
    private var discoveredPairPort: Int = -1

    @Volatile
    private var pairingListener: NsdManager.DiscoveryListener? = null

    @Volatile
    private var localScreenOffActive: Boolean = false

    @Volatile
    private var lastConnectHost: String? = null

    @Volatile
    private var lastConnectPort: Int = -1

    @Volatile
    private var lastPowerCmdMs: Long = 0L

    @Volatile
    private var lastPowerCmdState: Boolean? = null

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun isPaired(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false)

    fun isLocalScreenOff(): Boolean = localScreenOffActive

    private fun getManager(context: Context): MultiDockAdbManager {
        return manager ?: synchronized(this) {
            runCatching {
                if (java.security.Security.getProvider("Conscrypt") == null) {
                    java.security.Security.insertProviderAt(org.conscrypt.Conscrypt.newProvider(), 1)
                }
            }
            manager ?: MultiDockAdbManager(context.applicationContext).also { manager = it }
        }
    }

    /**
     * Starts mDNS discovery for Android's Wireless Debugging pairing service (_adb-tls-pairing._tcp.)
     * and posts a notification with an inline 6-digit code input once the user opens "Pair with pairing code".
     */
    @Suppress("DEPRECATION")
    fun startPairingWatch(context: Context) {
        if (!isSupported()) return
        val appCtx = context.applicationContext
        stopPairingWatch(appCtx)
        discoveredPairHost = "127.0.0.1"
        discoveredPairPort = -1
        ensureChannel(appCtx)
        postStatusNotification(
            appCtx,
            "MultiDock — Ultra Economia",
            "Vá em Configurações → Opções do desenvolvedor → Depuração por Wi-Fi → Parear dispositivo com código de pareamento.",
            withCodeInput = false,
        )

        val nsd = appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                runCatching {
                    nsd.resolveService(
                        service,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                if (si.port > 0) {
                                    discoveredPairPort = si.port
                                    discoveredPairHost = si.host?.hostAddress?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
                                    postStatusNotification(
                                        appCtx,
                                        "Pronto para parear (porta ${si.port})",
                                        "Toque em 'Inserir código' e digite os 6 dígitos exibidos na tela.",
                                        withCodeInput = true,
                                    )
                                }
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
        pairingListener = listener
        runCatching { nsd.discoverServices("_adb-tls-pairing._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopPairingWatch(context: Context) {
        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        pairingListener?.let { l -> runCatching { nsd?.stopServiceDiscovery(l) } }
        pairingListener = null
    }

    fun completePairing(context: Context, rawCode: String) {
        val appCtx = context.applicationContext
        val code = rawCode.filter { it.isDigit() }
        val port = discoveredPairPort
        if (code.length != 6 || port <= 0) {
            postStatusNotification(
                appCtx,
                "Código inválido ou porta não detectada",
                "Abra 'Parear com código de pareamento' novamente e digite os 6 dígitos.",
                withCodeInput = port > 0,
            )
            return
        }
        executor.execute {
            val hostsToTry = linkedSetOf(discoveredPairHost, "127.0.0.1")
            var ok = false
            var lastErr = ""
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val mgr = getManager(appCtx)
                for (h in hostsToTry) {
                    try {
                        if (mgr.pair(h, port, code)) {
                            ok = true
                            break
                        }
                    } catch (e: Throwable) {
                        lastErr = "${e.javaClass.simpleName}: ${e.message.orEmpty()}".take(90)
                    }
                }
            }

            if (ok) {
                stopPairingWatch(appCtx)
                appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PAIRED, true).apply()
                postStatusNotification(
                    appCtx,
                    "Ultra Economia ativado!",
                    "Agora a tela pode apagar 100% no Modo Dock e no Modo Receptor.",
                    withCodeInput = false,
                )
            } else {
                val detail = if (lastErr.isNotBlank()) " ($lastErr)" else ""
                postStatusNotification(
                    appCtx,
                    "Falha no pareamento",
                    "Confira os 6 dígitos e tente novamente.$detail",
                    withCodeInput = true,
                )
            }
        }
    }

    fun setScreenPower(context: Context, turnOff: Boolean, onResult: ((Boolean) -> Unit)? = null) {
        if (!isSupported() || !isPaired(context)) {
            onResult?.invoke(false)
            return
        }
        val now = System.currentTimeMillis()
        if (lastPowerCmdState == turnOff && now - lastPowerCmdMs < 600L) {
            onResult?.invoke(true)
            return
        }
        lastPowerCmdState = turnOff
        lastPowerCmdMs = now

        val appCtx = context.applicationContext
        executor.execute {
            val ok = runCatching {
                val mgr = getManager(appCtx)
                val connected = if (mgr.isConnected) {
                    true
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    mgr.autoConnect(appCtx, 2000)
                } else {
                    false
                }
                if (!connected) return@runCatching false

                val mode = if (turnOff) "off" else "on"
                val cmd = "APK=\$(pm path com.multidock.app | head -n1 | cut -d: -f2); " +
                    "CLASSPATH=\"\$APK\" app_process / com.multidock.app.modules.ScreenPowerHelper $mode"
                val stream = mgr.openStream("shell:$cmd")
                val out = stream.openInputStream().bufferedReader().use { it.readText() }
                runCatching { stream.close() }
                out.contains("OK:")
            }.getOrDefault(false)

            if (ok) {
                localScreenOffActive = turnOff
            } else if (!turnOff) {
                localScreenOffActive = false
            }
            onResult?.invoke(ok)
        }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "MultiDock Pareamento Local",
                NotificationManager.IMPORTANCE_HIGH,
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun postStatusNotification(
        context: Context,
        title: String,
        text: String,
        withCodeInput: Boolean,
    ) {
        ensureChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(withCodeInput)

        if (withCodeInput) {
            val remoteInput = RemoteInput.Builder(EXTRA_PAIR_CODE)
                .setLabel("Código de 6 dígitos")
                .build()
            val intent = Intent(context, LocalAdbPairReceiver::class.java).apply {
                action = ACTION_PAIR_SUBMIT
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(context, 42, intent, flags)
            val action = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                "Inserir código",
                pi,
            ).addRemoteInput(remoteInput).build()
            builder.addAction(action)
        }

        nm.notify(NOTIF_ID, builder.build())
    }

    private class MultiDockAdbManager(context: Context) : AbsAdbConnectionManager() {
        private val privKey: PrivateKey
        private val cert: Certificate

        init {
            setApi(Build.VERSION.SDK_INT)
            val keyFile = File(context.filesDir, "multidock_adb_key.pkcs8")
            val certFile = File(context.filesDir, "multidock_adb_cert.der")
            if (keyFile.isFile && certFile.isFile) {
                val kf = KeyFactory.getInstance("RSA")
                privKey = kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                cert = cf.generateCertificate(ByteArrayInputStream(certFile.readBytes()))
            } else {
                val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
                val kp = kpg.generateKeyPair()
                val certDer = generateSelfSignedX509Der(kp.public.encoded, kp.private)
                keyFile.writeBytes(kp.private.encoded)
                certFile.writeBytes(certDer)
                privKey = kp.private
                cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certDer))
            }
        }

        override fun getPrivateKey(): PrivateKey = privKey
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "MultiDock"
    }

    // Minimal pure-Kotlin ASN.1 DER X.509 v3 self-signed certificate generator (zero extra deps)
    private fun generateSelfSignedX509Der(pubKeySpkiDer: ByteArray, privKey: PrivateKey): ByteArray {
        fun derLen(len: Int): ByteArray = when {
            len < 128 -> byteArrayOf(len.toByte())
            len < 256 -> byteArrayOf(0x81.toByte(), len.toByte())
            else -> byteArrayOf(0x82.toByte(), (len ushr 8).toByte(), (len and 0xFF).toByte())
        }
        fun der(tag: Int, vararg parts: ByteArray): ByteArray {
            val body = ByteArrayOutputStream()
            for (p in parts) body.write(p)
            val b = body.toByteArray()
            val out = ByteArrayOutputStream()
            out.write(tag)
            out.write(derLen(b.size))
            out.write(b)
            return out.toByteArray()
        }
        fun oid(vararg bytes: Int): ByteArray = der(0x06, bytes.map { it.toByte() }.toByteArray())
        fun utf8(s: String): ByteArray = der(0x0C, s.toByteArray(Charsets.UTF_8))
        fun intDer(v: BigInteger): ByteArray = der(0x02, v.toByteArray())
        fun utcTime(date: Date): ByteArray {
            val sdf = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return der(0x17, sdf.format(date).toByteArray(Charsets.US_ASCII))
        }

        // sha256WithRSAEncryption: 1.2.840.113549.1.1.11
        val sigAlg = der(
            0x30,
            oid(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x0B),
            byteArrayOf(0x05, 0x00),
        )
        // CN=MultiDock
        val cnAttr = der(0x30, oid(0x55, 0x04, 0x03), utf8("MultiDock"))
        val name = der(0x30, der(0x31, cnAttr))

        val now = System.currentTimeMillis()
        val validity = der(
            0x30,
            utcTime(Date(now - 86_400_000L)),
            utcTime(Date(now + 10L * 365 * 86_400_000L)),
        )
        val version = der(0xA0, intDer(BigInteger.valueOf(2))) // v3
        val serial = intDer(BigInteger.valueOf(now and 0x7FFFFFFFL))

        val tbs = der(0x30, version, serial, sigAlg, name, validity, name, pubKeySpkiDer)
        val sigBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(privKey)
            update(tbs)
            sign()
        }
        val sigBitString = der(0x03, byteArrayOf(0x00), sigBytes)
        return der(0x30, tbs, sigAlg, sigBitString)
    }
}

class LocalAdbPairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != LocalAdbClient.ACTION_PAIR_SUBMIT) return
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val code = results.getCharSequence(LocalAdbClient.EXTRA_PAIR_CODE)?.toString().orEmpty()
        LocalAdbClient.completePairing(context, code)
    }
}
