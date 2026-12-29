package com.multidock.app.server

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency authenticated UDP audio receiver (port 8767).
 *
 * Packet layout (always < 1400 bytes to prevent Wi-Fi IP fragmentation):
 *   [0..7]   8-byte random stream_id (issued over the HMAC-authenticated WS channel)
 *   [8..11]  4-byte big-endian unsigned sequence number
 *   [12..]   Frame-aligned PCM16 little-endian or G.711 u-law audio payload
 *
 * Eliminates TCP head-of-line blocking, odd-byte framing clicks, and resampling distortion.
 */
class AudioSinkServer(val port: Int) {
    companion object {
        private const val HEADER_BYTES = 12
        private val ULAW_TABLE = ShortArray(256) { i -> decodeUlawSample(i) }

        private fun decodeUlawSample(uByte: Int): Short {
            val u = uByte.inv() and 0xFF
            val sign = u and 0x80
            val exponent = (u shr 4) and 0x07
            val mantissa = u and 0x0F
            var sample = ((mantissa shl 3) + 0x84) shl exponent
            sample -= 0x84
            return (if (sign != 0) -sample else sample).toShort()
        }
    }

    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    private var udpSocket: DatagramSocket? = null
    private var workerThread: Thread? = null

    @Volatile
    var activeStreamIdHex: String = ""
        private set

    val isRunning: Boolean
        get() = running.get()

    @Synchronized
    fun start(
        sampleRate: Int = 48_000,
        channels: Int = 2,
        codec: String = "ulaw",
        bufferMs: Int = 50,
    ): String {
        stop()

        val safeRate = sampleRate.coerceIn(16_000, 48_000)
        val safeChannels = if (channels == 1) 1 else 2
        val safeCodec = if (codec == "pcm16") "pcm16" else "ulaw"
        val safeBufferMs = bufferMs.coerceIn(20, 180)

        val streamId = ByteArray(8).also { random.nextBytes(it) }
        val streamIdHex = streamId.joinToString("") { "%02x".format(it) }
        activeStreamIdHex = streamIdHex

        val socket = DatagramSocket(port).apply {
            reuseAddress = true
            receiveBufferSize = 131_072
            soTimeout = 500
        }
        udpSocket = socket
        running.set(true)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runPlaybackLoop(socket, streamId, safeRate, safeChannels, safeCodec, safeBufferMs)
        }, "MultiDock-AudioUDP")
        workerThread = thread
        thread.start()
        return streamIdHex
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { udpSocket?.close() }
        udpSocket = null
        workerThread?.let { t ->
            runCatching { t.join(800) }
        }
        workerThread = null
        activeStreamIdHex = ""
    }

    private fun runPlaybackLoop(
        socket: DatagramSocket,
        expectedId: ByteArray,
        sampleRate: Int,
        channels: Int,
        codec: String,
        bufferMs: Int,
    ) {
        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val bytesPerMs = (sampleRate * channels * 2) / 1000
        val targetBufBytes = maxOf(minBuf, bytesPerMs * bufferMs)

        val trackBuilder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(targetBufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (bufferMs <= 60) {
            trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        val track = trackBuilder.build()

        val rxBuf = ByteArray(2048)
        val packet = DatagramPacket(rxBuf, rxBuf.size)
        val decodedShorts = ShortArray(2048)
        val prefillBytes = (bytesPerMs * (bufferMs / 2)).coerceAtLeast(bytesPerMs * 15)
        var bufferedBeforePlay = 0
        var started = false
        var lastSeq = -1L

        try {
            while (running.get()) {
                try {
                    socket.receive(packet)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }

                val len = packet.length
                if (len <= HEADER_BYTES) continue
                if (!matchesStreamId(rxBuf, expectedId)) continue

                val seq = ByteBuffer.wrap(rxBuf, 8, 4).int.toLong() and 0xFFFFFFFFL
                if (lastSeq >= 0 && seq <= lastSeq && (lastSeq - seq) < 10_000L) {
                    continue // Drop duplicate or late out-of-order packet
                }
                lastSeq = seq

                val payloadLen = len - HEADER_BYTES
                if (codec == "ulaw") {
                    for (i in 0 until payloadLen) {
                        decodedShorts[i] = ULAW_TABLE[rxBuf[HEADER_BYTES + i].toInt() and 0xFF]
                    }
                    track.write(decodedShorts, 0, payloadLen, AudioTrack.WRITE_NON_BLOCKING)
                    bufferedBeforePlay += payloadLen * 2
                } else {
                    val aligned = payloadLen and 1.inv()
                    if (aligned > 0) {
                        track.write(rxBuf, HEADER_BYTES, aligned, AudioTrack.WRITE_NON_BLOCKING)
                        bufferedBeforePlay += aligned
                    }
                }

                if (!started && bufferedBeforePlay >= prefillBytes) {
                    track.play()
                    started = true
                }
            }
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun matchesStreamId(buf: ByteArray, expected: ByteArray): Boolean {
        var diff = 0
        for (i in 0 until 8) {
            diff = diff or (buf[i].toInt() xor expected[i].toInt())
        }
        return diff == 0
    }
}
