package app.ezylocshare.android

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal MQTT 3.1.1 client over a raw or TLS socket (no external library).
 * QoS 0/1 publish + subscribe, Last Will, keep-alive ping.
 */
class MqttClient(
    private val host: String,
    private val port: Int,
    private val clientId: String,
    private val willTopic: String?,
    private val willPayload: ByteArray?,
    private val onMessage: (topic: String, payload: ByteArray) -> Unit,
    private val onDisconnected: (reason: String) -> Unit,
    private val useTls: Boolean = false,
) {
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private val writeLock = Any()
    private val running = AtomicBoolean(false)
    private val packetId = AtomicInteger(1)
    @Volatile var connected: Boolean = false
        private set

    private fun nextPacketId(): Int {
        var id = packetId.incrementAndGet()
        if (id > 65535) {
            packetId.set(1)
            id = 1
        }
        return id
    }

    private fun encodeLength(len: Int, out: ByteArrayOutputStream) {
        var n = len
        do {
            var b = n % 128
            n /= 128
            if (n > 0) b = b or 0x80
            out.write(b)
        } while (n > 0)
    }

    private fun writeString(out: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        out.write((bytes.size shr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun send(firstByte: Int, body: ByteArray) {
        val packet = ByteArrayOutputStream()
        packet.write(firstByte)
        encodeLength(body.size, packet)
        packet.write(body)
        synchronized(writeLock) {
            val o = out ?: throw IllegalStateException("not connected")
            o.write(packet.toByteArray())
            o.flush()
        }
    }

    /** Blocking connect; returns true on CONNACK accepted. Starts reader + ping threads. */
    fun connect(keepAliveSec: Int = 60): Boolean {
        Log.i("EzyLocShare", "MQTT connecting to $host:$port useTls=$useTls clientId=$clientId")
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(host, port), 10_000)
        val s: Socket = if (useTls) {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
            ssl.soTimeout = 10_000
            ssl.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                try { ssl.close() } catch (_: Exception) {}
                throw SSLException("TLS hostname verification failed for $host")
            }
            ssl
        } else {
            raw
        }
        socket = s
        out = DataOutputStream(s.getOutputStream())
        val input = BufferedInputStream(s.getInputStream())

        val body = ByteArrayOutputStream()
        writeString(body, "MQTT")
        body.write(4) // protocol level 3.1.1
        var flags = 0x02 // clean session
        if (willTopic != null && willPayload != null) {
            flags = flags or 0x04 or 0x20 or (1 shl 3) // will + retain + QoS 1
        }
        body.write(flags)
        body.write((keepAliveSec shr 8) and 0xFF)
        body.write(keepAliveSec and 0xFF)
        writeString(body, clientId)
        if (willTopic != null && willPayload != null) {
            writeString(body, willTopic)
            body.write((willPayload.size shr 8) and 0xFF)
            body.write(willPayload.size and 0xFF)
            body.write(willPayload)
        }
        send(0x10, body.toByteArray())

        // Read CONNACK
        s.soTimeout = 10_000
        val first = input.read()
        if (first != 0x20) {
            closeQuietly()
            return false
        }
        val len = readRemainingLength(input) ?: run { closeQuietly(); return false }
        val connack = ByteArray(len)
        readFully(input, connack)
        if (len < 2 || connack[1].toInt() != 0) {
            Log.w("EzyLocShare", "MQTT CONNACK rejected len=$len rc=${if (len >= 2) connack[1].toInt() else -1}")
            closeQuietly()
            return false
        }
        Log.i("EzyLocShare", "MQTT connected to $host:$port")
        // Detect dead half-open connections if no traffic/PINGRESP arrives within ~2x keepAlive.
        s.soTimeout = (keepAliveSec * 2 + 10) * 1000
        connected = true
        running.set(true)

        Thread({ readLoop(input) }, "mqtt-reader").apply { isDaemon = true }.start()
        Thread({
            while (running.get()) {
                try {
                    Thread.sleep((keepAliveSec * 1000L) / 2)
                    if (running.get()) send(0xC0, ByteArray(0)) // PINGREQ
                } catch (e: Exception) {
                    break
                }
            }
        }, "mqtt-ping").apply { isDaemon = true }.start()
        return true
    }

    private fun readRemainingLength(input: BufferedInputStream): Int? {
        var multiplier = 1
        var value = 0
        repeat(4) {
            val b = input.read()
            if (b < 0) return null
            value += (b and 0x7F) * multiplier
            if (b and 0x80 == 0) return value
            multiplier *= 128
        }
        return null
    }

    private fun readFully(input: BufferedInputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n < 0) throw IllegalStateException("eof")
            offset += n
        }
    }

    private fun readLoop(input: BufferedInputStream) {
        var reason = "connection closed"
        try {
            while (running.get()) {
                val first = input.read()
                if (first < 0) break
                val len = readRemainingLength(input) ?: break
                if (len > 1_048_576) break
                val body = ByteArray(len)
                if (len > 0) readFully(input, body)
                when (first shr 4) {
                    3 -> { // PUBLISH
                        val qos = (first shr 1) and 0x03
                        if (body.size < 2) continue
                        val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                        if (2 + topicLen > body.size) continue
                        val topic = String(body, 2, topicLen, Charsets.UTF_8)
                        var pos = 2 + topicLen
                        var pid = 0
                        if (qos > 0) {
                            if (pos + 2 > body.size) continue
                            pid = ((body[pos].toInt() and 0xFF) shl 8) or (body[pos + 1].toInt() and 0xFF)
                            pos += 2
                        }
                        val payload = body.copyOfRange(pos, body.size)
                        if (qos == 1) {
                            try {
                                send(0x40, byteArrayOf((pid shr 8).toByte(), pid.toByte())) // PUBACK
                            } catch (_: Exception) {}
                        }
                        onMessage(topic, payload)
                    }
                    // SUBACK / PUBACK / PINGRESP: nothing to do
                    else -> {}
                }
            }
        } catch (e: Exception) {
            reason = e.message ?: "read error"
        } finally {
            val wasRunning = running.getAndSet(false)
            connected = false
            closeQuietly()
            if (wasRunning) onDisconnected(reason)
        }
    }

    fun subscribe(filter: String, qos: Int = 1) {
        Log.d("EzyLocShare", "MQTT SUBSCRIBE $filter qos=$qos")
        val body = ByteArrayOutputStream()
        val pid = nextPacketId()
        body.write((pid shr 8) and 0xFF)
        body.write(pid and 0xFF)
        writeString(body, filter)
        body.write(qos)
        send(0x82, body.toByteArray())
    }

    fun publish(topic: String, payload: ByteArray, qos: Int = 1, retain: Boolean = false) {
        Log.d("EzyLocShare", "MQTT PUBLISH $topic len=${payload.size} qos=$qos retain=$retain")
        val body = ByteArrayOutputStream()
        writeString(body, topic)
        if (qos > 0) {
            val pid = nextPacketId()
            body.write((pid shr 8) and 0xFF)
            body.write(pid and 0xFF)
        }
        body.write(payload)
        val first = 0x30 or (qos shl 1) or (if (retain) 1 else 0)
        send(first, body.toByteArray())
    }

    fun disconnect(graceful: Boolean = true) {
        if (graceful && connected) {
            try { send(0xE0, ByteArray(0)) } catch (_: Exception) {}
        }
        running.set(false)
        connected = false
        closeQuietly()
    }

    private fun closeQuietly() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        out = null
    }
}
