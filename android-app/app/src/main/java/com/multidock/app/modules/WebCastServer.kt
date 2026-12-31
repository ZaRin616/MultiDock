package com.multidock.app.modules

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import com.multidock.app.R
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone embedded HTTP (:8772) + WebSocket (:8773) Cast server running directly on Android.
 * Muxes live MediaCodec H.264 frames into 1-frame-per-fragment fMP4 (ISO BMFF) for universal
 * GPU-accelerated low-latency MSE playback over plain HTTP in Chrome, Edge, Firefox, and Smart TVs,
 * alongside real-time 48 kHz stereo WebAudio game audio.
 */
class WebCastServer(
    private val context: Context,
    val httpPort: Int = 8772,
    val wsPort: Int = 8773,
) {
    private val iconPngBytes: ByteArray by lazy {
        runCatching {
            val bmp = BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
            val bos = ByteArrayOutputStream()
            bmp?.compress(Bitmap.CompressFormat.PNG, 100, bos)
            bos.toByteArray()
        }.getOrDefault(ByteArray(0))
    }
    private val running = AtomicBoolean(false)
    private var httpServer: ServerSocket? = null
    private var httpThread: Thread? = null
    private var wsServer: CastWsServer? = null

    @Volatile
    private var cachedInitPacket: ByteArray? = null
    @Volatile
    private var curWidth: Int = 1280
    @Volatile
    private var curHeight: Int = 720
    private var seqNum: Int = 1
    private var decodeTime90k: Long = 0L
    private var lastPtsUs: Long = -1L
    private var savedMusicVolume: Int? = null

    private fun setPhoneSpeakerMuted(mute: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (mute) {
                if (savedMusicVolume == null) {
                    savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            } else {
                val prev = savedMusicVolume
                savedMusicVolume = null
                if (prev != null) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, prev, 0)
                }
            }
        }
    }

    val isRunning: Boolean
        get() = running.get()

    val clientCount: Int
        get() = wsServer?.clientCount() ?: 0

    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        return try {
            seqNum = 1
            decodeTime90k = 0L
            lastPtsUs = -1L
            cachedInitPacket = null

            val ws = CastWsServer(wsPort).apply {
                isReuseAddr = true
                start()
            }
            wsServer = ws

            val ss = ServerSocket(httpPort).apply { reuseAddress = true }
            httpServer = ss
            running.set(true)

            httpThread = Thread({
                while (running.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread({ handleHttpClient(sock) }, "MultiDock-WebCastHttp").start()
                }
            }, "MultiDock-WebCastAccept").apply { start() }
            true
        } catch (_: Exception) {
            stop()
            false
        }
    }

    @Synchronized
    fun broadcastVideo(mdv1Pkt: ByteArray) {
        if (!running.get() || mdv1Pkt.size <= 18) return
        val hdr = ByteBuffer.wrap(mdv1Pkt, 0, 18).order(ByteOrder.LITTLE_ENDIAN)
        val flags = hdr.get(4).toInt() and 0xFF
        val width = hdr.getShort(6).toInt() and 0xFFFF
        val height = hdr.getShort(8).toInt() and 0xFFFF
        val ptsUs = hdr.getLong(10)
        val annexB = mdv1Pkt.copyOfRange(18, mdv1Pkt.size)

        val nals = splitAnnexBNals(annexB)
        if (nals.isEmpty()) return

        if ((flags and 1) != 0) {
            val sps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 7 } ?: return
            val pps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 8 } ?: return
            curWidth = width.coerceAtLeast(320)
            curHeight = height.coerceAtLeast(320)
            seqNum = 1
            decodeTime90k = 0L
            lastPtsUs = -1L

            val codecStr = if (sps.size >= 4) {
                "avc1.%02X%02X%02X".format(
                    sps[1].toInt() and 0xFF,
                    sps[2].toInt() and 0xFF,
                    sps[3].toInt() and 0xFF,
                )
            } else {
                "avc1.42E028"
            }
            val initSeg = buildFmp4InitSegment(curWidth, curHeight, sps, pps)
            val codecBytes = codecStr.toByteArray(StandardCharsets.US_ASCII)
            val out = ByteArray(5 + codecBytes.size + initSeg.size)
            out[0] = 'M'.code.toByte()
            out[1] = 'D'.code.toByte()
            out[2] = 'F'.code.toByte()
            out[3] = '0'.code.toByte()
            out[4] = codecBytes.size.toByte()
            System.arraycopy(codecBytes, 0, out, 5, codecBytes.size)
            System.arraycopy(initSeg, 0, out, 5 + codecBytes.size, initSeg.size)
            cachedInitPacket = out
            wsServer?.broadcastBinary(out)
            return
        }

        if (cachedInitPacket == null || clientCount == 0) return

        val avcc = ByteArrayOutputStream(annexB.size + 16)
        var isKey = (flags and 2) != 0
        for (nal in nals) {
            val nType = nal[0].toInt() and 0x1F
            if (nType == 7 || nType == 8 || nType == 9) continue
            if (nType == 5) isKey = true
            avcc.write((nal.size ushr 24) and 0xFF)
            avcc.write((nal.size ushr 16) and 0xFF)
            avcc.write((nal.size ushr 8) and 0xFF)
            avcc.write(nal.size and 0xFF)
            avcc.write(nal)
        }
        val sampleData = avcc.toByteArray()
        if (sampleData.isEmpty()) return

        val dur90k = if (lastPtsUs >= 0L && ptsUs > lastPtsUs) {
            (((ptsUs - lastPtsUs) * 90L) / 1000L).toInt().coerceIn(600, 9000)
        } else {
            1500 // 60 FPS nominal
        }
        lastPtsUs = ptsUs

        val frag = buildFmp4MediaSegment(seqNum++, decodeTime90k, dur90k, isKey, sampleData)
        decodeTime90k += dur90k.toLong()

        val pkt = ByteArray(5 + frag.size)
        pkt[0] = 'M'.code.toByte()
        pkt[1] = 'D'.code.toByte()
        pkt[2] = 'F'.code.toByte()
        pkt[3] = '1'.code.toByte()
        pkt[4] = if (isKey) 1 else 0
        System.arraycopy(frag, 0, pkt, 5, frag.size)
        wsServer?.broadcastBinary(pkt)
    }

    fun broadcastAudio(pcm48kStereo: ByteArray, length: Int) {
        if (!running.get() || length <= 0 || clientCount == 0) return
        val pkt = ByteArray(4 + length)
        pkt[0] = 'M'.code.toByte()
        pkt[1] = 'D'.code.toByte()
        pkt[2] = 'A'.code.toByte()
        pkt[3] = '2'.code.toByte()
        System.arraycopy(pcm48kStereo, 0, pkt, 4, length)
        wsServer?.broadcastBinary(pkt)
    }

    @Synchronized
    fun stop() {
        running.set(false)
        setPhoneSpeakerMuted(false)
        cachedInitPacket = null
        runCatching { httpServer?.close() }
        httpServer = null
        httpThread?.interrupt()
        httpThread = null
        runCatching { wsServer?.stop(500) }
        wsServer = null
    }

    // --- Minimal ISO BMFF (fMP4) muxer for 1-frame-per-fragment MSE ---

    private fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>(4)
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i + 3)
                    i += 3
                    continue
                } else if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i + 4)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return if (data.isNotEmpty()) listOf(data) else emptyList()
        val out = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val s = starts[idx]
            var e = if (idx + 1 < starts.size) starts[idx + 1] - 3 else data.size
            while (e > s && data[e - 1].toInt() == 0) e--
            if (e > s) out.add(data.copyOfRange(s, e))
        }
        return out
    }

    private fun box(type: String, vararg payloads: ByteArray): ByteArray {
        var total = 8
        for (p in payloads) total += p.size
        val bb = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(total)
        bb.put(type.toByteArray(StandardCharsets.US_ASCII), 0, 4)
        for (p in payloads) bb.put(p)
        return bb.array()
    }

    private fun fullBox(type: String, version: Int, flags: Int, vararg payloads: ByteArray): ByteArray {
        val vf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
            .putInt((version shl 24) or (flags and 0xFFFFFF)).array()
        return box(type, vf, *payloads)
    }

    private fun buildFmp4InitSegment(width: Int, height: Int, sps: ByteArray, pps: ByteArray): ByteArray {
        val ftyp = box(
            "ftyp",
            "isom".toByteArray(StandardCharsets.US_ASCII),
            ByteBuffer.allocate(4).putInt(0x200).array(),
            "isomiso5iso6mp41".toByteArray(StandardCharsets.US_ASCII),
        )

        val mvhd = fullBox(
            "mvhd", 0, 0,
            ByteBuffer.allocate(96).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0) // creation
                putInt(0) // modification
                putInt(90000) // timescale
                putInt(0) // duration
                putInt(0x00010000) // rate 1.0
                putShort(0x0100) // volume 1.0
                put(ByteArray(10)) // reserved
                // Unity matrix
                putInt(0x00010000); putInt(0); putInt(0)
                putInt(0); putInt(0x00010000); putInt(0)
                putInt(0); putInt(0); putInt(0x40000000)
                put(ByteArray(24)) // pre_defined
                putInt(2) // next_track_ID
            }.array(),
        )

        val tkhd = fullBox(
            "tkhd", 0, 3,
            ByteBuffer.allocate(80).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0); putInt(0)
                putInt(1) // track_ID
                putInt(0); putInt(0)
                put(ByteArray(8))
                putShort(0); putShort(0); putShort(0); putShort(0)
                putInt(0x00010000); putInt(0); putInt(0)
                putInt(0); putInt(0x00010000); putInt(0)
                putInt(0); putInt(0); putInt(0x40000000)
                putInt(width shl 16)
                putInt(height shl 16)
            }.array(),
        )

        val mdhd = fullBox(
            "mdhd", 0, 0,
            ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0); putInt(0)
                putInt(90000) // timescale
                putInt(0) // duration
                putShort(0x55C4.toShort()) // und
                putShort(0)
            }.array(),
        )

        val hdlr = fullBox(
            "hdlr", 0, 0,
            ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0)
                put("vide".toByteArray(StandardCharsets.US_ASCII))
                put(ByteArray(12))
                put(0) // null-terminated empty name
            }.array(),
        )

        val vmhd = fullBox("vmhd", 0, 1, ByteArray(8))
        val dref = fullBox("dref", 0, 0, ByteBuffer.allocate(4).putInt(1).array(), fullBox("url ", 0, 1))
        val dinf = box("dinf", dref)

        val profile = if (sps.size >= 4) sps[1].toInt() and 0xFF else 0x42
        val compat = if (sps.size >= 4) sps[2].toInt() and 0xFF else 0xE0
        val level = if (sps.size >= 4) sps[3].toInt() and 0xFF else 0x28
        val avcCBody = ByteBuffer.allocate(11 + sps.size + pps.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(1) // configurationVersion
            put(profile.toByte())
            put(compat.toByte())
            put(level.toByte())
            put(0xFF.toByte()) // lengthSizeMinusOne = 3 (4 bytes)
            put(0xE1.toByte()) // numOfSequenceParameterSets = 1
            putShort(sps.size.toShort())
            put(sps)
            put(1) // numOfPictureParameterSets = 1
            putShort(pps.size.toShort())
            put(pps)
        }.array()
        val avcC = box("avcC", avcCBody)

        val avc1Head = ByteBuffer.allocate(78).order(ByteOrder.BIG_ENDIAN).apply {
            put(ByteArray(6))
            putShort(1) // data_reference_index
            put(ByteArray(16))
            putShort(width.toShort())
            putShort(height.toShort())
            putInt(0x00480000) // horizresolution 72 dpi
            putInt(0x00480000) // vertresolution 72 dpi
            putInt(0)
            putShort(1) // frame_count
            put(ByteArray(32)) // compressorname
            putShort(0x0018) // depth
            putShort((-1).toShort())
        }.array()
        val avc1 = box("avc1", avc1Head, avcC)

        val stsd = fullBox("stsd", 0, 0, ByteBuffer.allocate(4).putInt(1).array(), avc1)
        val empty4 = ByteBuffer.allocate(4).putInt(0).array()
        val stts = fullBox("stts", 0, 0, empty4)
        val stsc = fullBox("stsc", 0, 0, empty4)
        val stsz = fullBox("stsz", 0, 0, ByteArray(8))
        val stco = fullBox("stco", 0, 0, empty4)
        val stbl = box("stbl", stsd, stts, stsc, stsz, stco)
        val minf = box("minf", vmhd, dinf, stbl)
        val mdia = box("mdia", mdhd, hdlr, minf)
        val trak = box("trak", tkhd, mdia)

        val trex = fullBox(
            "trex", 0, 0,
            ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(1) // track_ID
                putInt(1) // default_sample_description_index
                putInt(1500) // default_sample_duration
                putInt(0) // default_sample_size
                putInt(0) // default_sample_flags
            }.array(),
        )
        val mvex = box("mvex", trex)
        val moov = box("moov", mvhd, trak, mvex)

        val out = ByteArray(ftyp.size + moov.size)
        System.arraycopy(ftyp, 0, out, 0, ftyp.size)
        System.arraycopy(moov, 0, out, ftyp.size, moov.size)
        return out
    }

    private fun buildFmp4MediaSegment(
        sequenceNumber: Int,
        baseDecodeTime: Long,
        duration90k: Int,
        isKey: Boolean,
        avccSample: ByteArray,
    ): ByteArray {
        val mfhd = fullBox("mfhd", 0, 0, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(sequenceNumber).array())
        // tfhd flags: 0x020000 = default-base-is-moof
        val tfhd = fullBox("tfhd", 0, 0x020000, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(1).array())
        val tfdt = fullBox("tfdt", 1, 0, ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(baseDecodeTime).array())

        // trun flags: 0x000001 (data-offset) | 0x000100 (duration) | 0x000200 (size) | 0x000400 (flags)
        val trunFlags = 0x000701
        val sampleFlags = if (isKey) 0x02000000 else 0x01010000
        // Build with placeholder dataOffset=0 first to compute exact moof size
        fun makeTrun(dataOffset: Int): ByteArray = fullBox(
            "trun", 0, trunFlags,
            ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(1) // sample_count
                putInt(dataOffset)
                putInt(duration90k)
                putInt(avccSample.size)
                putInt(sampleFlags)
            }.array(),
        )

        val draftMoof = box("moof", mfhd, box("traf", tfhd, tfdt, makeTrun(0)))
        val moof = box("moof", mfhd, box("traf", tfhd, tfdt, makeTrun(draftMoof.size + 8)))
        val mdat = box("mdat", avccSample)

        val out = ByteArray(moof.size + mdat.size)
        System.arraycopy(moof, 0, out, 0, moof.size)
        System.arraycopy(mdat, 0, out, moof.size, mdat.size)
        return out
    }

    private fun handleHttpClient(sock: Socket) {
        try {
            sock.soTimeout = 3000
            val buf = ByteArray(1024)
            val n = sock.getInputStream().read(buf)
            val reqLine = if (n > 0) String(buf, 0, n, StandardCharsets.US_ASCII).lineSequence().firstOrNull().orEmpty() else ""
            val out = BufferedOutputStream(sock.getOutputStream())
            if (reqLine.startsWith("GET /icon.png") || reqLine.startsWith("GET /favicon.ico")) {
                val png = iconPngBytes
                val header = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: image/png\r\n" +
                        "Content-Length: ${png.size}\r\n" +
                        "Cache-Control: public, max-age=3600\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(StandardCharsets.US_ASCII)
                out.write(header)
                out.write(png)
                out.flush()
                return
            }
            val html = buildPlayerHtml(wsPort).toByteArray(StandardCharsets.UTF_8)
            val header = (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${html.size}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(StandardCharsets.US_ASCII)
            out.write(header)
            out.write(html)
            out.flush()
        } catch (_: Exception) {
        } finally {
            runCatching { sock.close() }
        }
    }

    private inner class CastWsServer(port: Int) : WebSocketServer(InetSocketAddress(port)) {
        private val clients = ConcurrentHashMap.newKeySet<WebSocket>()

        override fun onStart() {
            isTcpNoDelay = true
            connectionLostTimeout = 20
        }

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            clients.add(conn)
            cachedInitPacket?.let { cfg ->
                runCatching { conn.send(cfg) }
            }
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            clients.remove(conn)
            if (clients.isEmpty()) setPhoneSpeakerMuted(false)
        }

        override fun onMessage(conn: WebSocket, message: String) {
            runCatching {
                val obj = JSONObject(message)
                if (obj.optString("cmd") == "mute_phone") {
                    setPhoneSpeakerMuted(obj.optBoolean("mute", false))
                }
            }
        }

        override fun onError(conn: WebSocket?, ex: Exception) {
            if (conn != null) clients.remove(conn)
        }

        fun clientCount(): Int = clients.count { it.isOpen }

        fun broadcastBinary(data: ByteArray) {
            for (c in clients) {
                if (c.isOpen) {
                    runCatching { c.send(data) }
                }
            }
        }
    }

    private fun buildPlayerHtml(wsPort: Int): String = """
<!DOCTYPE html>
<html lang="pt-BR">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>MultiDock</title>
  <link rel="icon" type="image/png" href="/icon.png" />
  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; }
    html, body { width: 100%; height: 100%; background: #000; color: #fff; font-family: system-ui, -apple-system, sans-serif; overflow: hidden; }
    #stage { width: 100vw; height: 100vh; display: flex; align-items: center; justify-content: center; position: relative; }
    video { width: 100%; height: 100%; object-fit: contain; display: block; background: #000; }
    #hud {
      position: fixed; top: 14px; right: 16px; display: flex; gap: 8px; z-index: 10;
      opacity: 1; transition: opacity 0.25s ease;
    }
    #hud.hidden {
      opacity: 0; pointer-events: none;
    }
    .btn {
      background: rgba(17, 22, 34, 0.88); color: #fff; border: 1px solid #2b354a;
      border-radius: 6px; padding: 8px 14px; font-size: 13px; font-weight: 600; cursor: pointer;
      outline: none;
    }
    .btn:hover, .btn.on, .btn.focused, .btn:focus { background: #ff002c; border-color: #ff002c; }
    #msg {
      position: fixed; inset: 0; display: flex; flex-direction: column; align-items: center;
      justify-content: center; gap: 14px; background: #070a13; z-index: 5; text-align: center; padding: 24px;
    }
    #msg img {
      width: 84px; height: 84px; border-radius: 16px; border: 1px solid #2b354a; display: block;
    }
    #msg h1 { font-size: 22px; letter-spacing: 0.02em; }
    #msg p { font-size: 14px; color: #9ba3b4; max-width: 420px; }
  </style>
</head>
<body>
  <div id="stage">
    <video id="vid" autoplay muted playsinline></video>
  </div>
  <div id="hud">
    <button id="btn-sound" class="btn" onclick="toggleAudio()">Ativar Som</button>
    <button id="btn-fs" class="btn" onclick="toggleFs()">Tela Cheia</button>
  </div>
  <div id="msg">
    <img src="/icon.png" alt="MultiDock" />
    <h1>MultiDock</h1>
    <p id="status">Conectando ao celular...</p>
  </div>
  <script>
    const WS_PORT = $wsPort;
    const vid = document.getElementById('vid');
    const msgBox = document.getElementById('msg');
    const statusEl = document.getElementById('status');

    let ms = null, sb = null, queue = [], hasKey = false, pendingInit = null;
    let audioCtx = null, audioOn = false, nextPlayAt = 0;
    let activeWs = null;
    let hudTimer = null, hudVisible = true, focusIdx = 0;
    const hudEl = document.getElementById('hud');
    const hudBtns = [document.getElementById('btn-sound'), document.getElementById('btn-fs')];

    function updateHudFocus() {
      hudBtns.forEach((b, i) => b.classList.toggle('focused', hudVisible && i === focusIdx));
    }

    function showHudTemporarily(msDelay = 4000) {
      hudVisible = true;
      hudEl.classList.remove('hidden');
      updateHudFocus();
      clearTimeout(hudTimer);
      hudTimer = setTimeout(() => {
        hudVisible = false;
        hudEl.classList.add('hidden');
        updateHudFocus();
      }, msDelay);
    }

    document.addEventListener('keydown', (e) => {
      const k = e.key;
      if (k === 'ArrowLeft' || k === 'ArrowRight' || k === 'ArrowUp' || k === 'ArrowDown') {
        e.preventDefault();
        if (hudVisible) {
          if (k === 'ArrowLeft' || k === 'ArrowUp') focusIdx = (focusIdx + hudBtns.length - 1) % hudBtns.length;
          if (k === 'ArrowRight' || k === 'ArrowDown') focusIdx = (focusIdx + 1) % hudBtns.length;
        }
        showHudTemporarily(4500);
        hudBtns[focusIdx]?.focus();
      } else if ((k === 'Enter' || k === ' ') && hudVisible) {
        e.preventDefault();
        hudBtns[focusIdx]?.click();
        showHudTemporarily(4000);
      }
    });

    function toggleFs() {
      if (!document.fullscreenElement) {
        document.documentElement.requestFullscreen?.().catch(() => {});
      } else {
        document.exitFullscreen?.().catch(() => {});
      }
    }

    function toggleAudio() {
      const btn = document.getElementById('btn-sound');
      if (!audioCtx) {
        const AC = window.AudioContext || window.webkitAudioContext;
        if (AC) audioCtx = new AC({ sampleRate: 48000 });
      }
      if (!audioCtx) return;
      audioOn = !audioOn;
      if (audioOn) {
        audioCtx.resume?.();
        nextPlayAt = audioCtx.currentTime + 0.04;
      }
      btn.classList.toggle('on', audioOn);
      btn.textContent = audioOn ? 'Som Ativo' : 'Ativar Som';
      if (activeWs && activeWs.readyState === 1) {
        activeWs.send(JSON.stringify({ cmd: 'mute_phone', mute: audioOn }));
      }
    }

    function playPcm(u8) {
      if (!audioOn || !audioCtx || u8.byteLength < 8) return;
      const samples = (u8.byteLength >> 2);
      const dv = new DataView(u8.buffer, u8.byteOffset, u8.byteLength);
      const ab = audioCtx.createBuffer(2, samples, 48000);
      const chL = ab.getChannelData(0), chR = ab.getChannelData(1);
      for (let i = 0; i < samples; i++) {
        chL[i] = dv.getInt16(i * 4, true) / 32768;
        chR[i] = dv.getInt16(i * 4 + 2, true) / 32768;
      }
      const src = audioCtx.createBufferSource();
      src.buffer = ab;
      src.connect(audioCtx.destination);
      const now = audioCtx.currentTime;
      if (nextPlayAt < now || nextPlayAt > now + 0.16) nextPlayAt = now + 0.025;
      src.start(nextPlayAt);
      nextPlayAt += ab.duration;
    }

    function flushQueue() {
      if (!sb || sb.updating || queue.length === 0) return;
      // Drop backlog delta fragments to keep latency minimal
      if (queue.length > 6) {
        const lastKeyIdx = queue.findLastIndex ? queue.findLastIndex(x => x.key) : -1;
        if (lastKeyIdx > 0) queue = queue.slice(lastKeyIdx);
      }
      const item = queue.shift();
      try {
        sb.appendBuffer(item.data);
      } catch (_) {
        if (pendingInit) setupMse(pendingInit.codec, pendingInit.data);
      }
    }

    function chaseLiveEdge() {
      if (!vid.buffered || vid.buffered.length === 0) return;
      const start = vid.buffered.start(0);
      const end = vid.buffered.end(vid.buffered.length - 1);
      if (end - vid.currentTime > 0.10) {
        vid.currentTime = Math.max(start, end - 0.02);
      }
      if (vid.paused) vid.play().catch(() => {});
      if (sb && !sb.updating && end - start > 2.0) {
        try { sb.remove(start, end - 0.5); } catch (_) {}
      }
    }

    function setupMse(codec, initData) {
      if (!('MediaSource' in window)) {
        statusEl.textContent = 'Navegador sem suporte a vídeo MSE.';
        return;
      }
      pendingInit = { codec, data: initData };
      queue = [];
      hasKey = false;
      sb = null;
      if (vid.src) {
        try { URL.revokeObjectURL(vid.src); } catch (_) {}
      }
      ms = new MediaSource();
      vid.src = URL.createObjectURL(ms);
      ms.addEventListener('sourceopen', () => {
        const mime = 'video/mp4; codecs="' + codec + '"';
        const chosen = MediaSource.isTypeSupported(mime) ? mime : 'video/mp4; codecs="avc1.42E028"';
        try {
          sb = ms.addSourceBuffer(chosen);
          sb.mode = 'segments';
          sb.addEventListener('updateend', () => {
            chaseLiveEdge();
            flushQueue();
          });
          sb.appendBuffer(initData);
        } catch (e) {
          statusEl.textContent = 'Falha ao iniciar vídeo: ' + e.message;
        }
      });
    }

    vid.addEventListener('playing', () => {
      msgBox.style.display = 'none';
      showHudTemporarily(4000);
    });

    function connect() {
      const ws = new WebSocket('ws://' + location.hostname + ':' + WS_PORT);
      activeWs = ws;
      ws.binaryType = 'arraybuffer';
      ws.onopen = () => {
        statusEl.textContent = 'Aguardando vídeo do celular...';
        if (audioOn) ws.send(JSON.stringify({ cmd: 'mute_phone', mute: true }));
      };
      ws.onmessage = (ev) => {
        const buf = new Uint8Array(ev.data);
        if (buf.byteLength < 6) return;
        // MDA2 -> 48kHz stereo PCM audio
        if (buf[0] === 77 && buf[1] === 68 && buf[2] === 65 && buf[3] === 50) {
          playPcm(buf.subarray(4));
          return;
        }
        // MDF0 -> fMP4 init segment (ftyp + moov)
        if (buf[0] === 77 && buf[1] === 68 && buf[2] === 70 && buf[3] === 48) {
          const cLen = buf[4];
          const codec = new TextDecoder().decode(buf.subarray(5, 5 + cLen));
          const initData = buf.slice(5 + cLen);
          setupMse(codec, initData);
          return;
        }
        // MDF1 -> fMP4 single-frame media segment (moof + mdat)
        if (buf[0] === 77 && buf[1] === 68 && buf[2] === 70 && buf[3] === 49) {
          const isKey = buf[4] === 1;
          if (!hasKey && !isKey) return;
          if (isKey) hasKey = true;
          queue.push({ key: isKey, data: buf.slice(5) });
          flushQueue();
        }
      };
      ws.onclose = () => {
        msgBox.style.display = 'flex';
        statusEl.textContent = 'Reconectando...';
        setTimeout(connect, 1500);
      };
    }
    connect();
  </script>
</body>
</html>
    """.trimIndent()
}
