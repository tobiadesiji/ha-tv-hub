package uk.co.tsasystems.tvhub.sendspin

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import kotlin.concurrent.thread

/**
 * A minimal RFC 6455 WebSocket server for the Sendspin endpoint: one path, no extensions,
 * text and binary messages, ping/pong and close. Upgrades carrying an Origin header are
 * refused, as the Sendspin spec requires. Pure JVM.
 */
class WsServer(
    private val port: Int,
    private val path: String,
    private val onConnection: (WsConnection) -> Unit,
    private val log: (String) -> Unit = {},
) {
    @Volatile private var server: ServerSocket? = null

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        thread(isDaemon = true, name = "sendspin-accept") {
            while (!s.isClosed) {
                val sock = try { s.accept() } catch (e: Exception) { break }
                thread(isDaemon = true, name = "sendspin-conn") { handshake(sock) }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    private fun handshake(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val lines = readHeaders(input)
            val request = lines.firstOrNull() ?: return sock.close()
            val headers = lines.drop(1).mapNotNull { l ->
                val i = l.indexOf(':')
                if (i <= 0) null else l.substring(0, i).trim().lowercase() to l.substring(i + 1).trim()
            }.toMap()
            val reqPath = request.split(' ').getOrNull(1)?.substringBefore('?')
            val key = headers["sec-websocket-key"]
            when {
                reqPath != path || key == null || headers["upgrade"]?.lowercase() != "websocket" -> {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush(); sock.close(); return
                }
                headers.containsKey("origin") -> {
                    out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush(); sock.close(); return
                }
            }
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            )
            out.write(
                ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
            )
            out.flush()
            sock.soTimeout = 0
            onConnection(WsConnection(sock, input, out, log))
        } catch (e: Exception) {
            log("WebSocket upgrade failed: ${e.message}")
            runCatching { sock.close() }
        }
    }

    private fun readHeaders(input: InputStream): List<String> {
        val lines = ArrayList<String>()
        val line = StringBuilder()
        var total = 0
        while (true) {
            val c = input.read()
            if (c < 0) throw EOFException()
            if (++total > 16384) throw IllegalStateException("Headers too long")
            if (c == '\n'.code) {
                val l = line.toString().trimEnd('\r')
                if (l.isEmpty()) return lines
                lines += l
                line.setLength(0)
            } else {
                line.append(c.toChar())
            }
        }
    }
}

/** A whole WebSocket message, with the local time (µs, monotonic) its last byte arrived. */
class SpMessage(val text: Boolean, val data: ByteArray, val receivedUs: Long)

/** A WebSocket either side opened: [receive] blocks for the next whole message; sends are thread-safe. */
interface SpSocket {
    fun sendText(text: String)
    fun sendBinary(data: ByteArray)
    fun receive(): SpMessage
    fun close()
}

/** One WebSocket connection the TV accepted. */
class WsConnection(
    private val sock: Socket,
    private val input: InputStream,
    private val out: OutputStream,
    private val log: (String) -> Unit,
) : SpSocket {
    val remoteAddress: String get() = sock.inetAddress?.hostAddress ?: ""

    @Volatile var closed = false; private set
    private val sendLock = Any()

    override fun sendText(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))

    override fun sendBinary(data: ByteArray) = sendFrame(0x2, data)

    override fun close() {
        if (closed) return
        runCatching { sendFrame(0x8, byteArrayOf(0x03, 0xE8.toByte())) }
        closed = true
        runCatching { sock.close() }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        synchronized(sendLock) {
            if (closed) throw EOFException("Closed")
            val header = ByteArrayOutputStream(10)
            header.write(0x80 or opcode)
            when {
                payload.size < 126 -> header.write(payload.size)
                payload.size < 65536 -> { header.write(126); header.write(payload.size shr 8); header.write(payload.size and 0xFF) }
                else -> {
                    header.write(127)
                    val len = payload.size.toLong()
                    for (i in 7 downTo 0) header.write(((len shr (8 * i)) and 0xFF).toInt())
                }
            }
            out.write(header.toByteArray())
            out.write(payload)
            out.flush()
        }
    }

    private fun readFully(n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
        return b
    }

    /** The next text or binary message; answers pings itself. Throws when the connection ends. */
    override fun receive(): SpMessage {
        val assembled = ByteArrayOutputStream()
        var messageOpcode = -1
        while (true) {
            val h = readFully(2)
            val fin = (h[0].toInt() and 0x80) != 0
            val opcode = h[0].toInt() and 0x0F
            val masked = (h[1].toInt() and 0x80) != 0
            var len = (h[1].toInt() and 0x7F).toLong()
            if (len == 126L) {
                val e = readFully(2); len = ((e[0].toLong() and 0xFF) shl 8) or (e[1].toLong() and 0xFF)
            } else if (len == 127L) {
                val e = readFully(8); len = 0
                for (b in e) len = (len shl 8) or (b.toLong() and 0xFF)
            }
            if (len > 64L * 1024 * 1024) throw IllegalStateException("Frame too large")
            val mask = if (masked) readFully(4) else null
            val data = readFully(len.toInt())
            if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            when (opcode) {
                0x8 -> { closed = true; runCatching { sock.close() }; throw EOFException("Closed by peer") }
                0x9 -> { runCatching { sendFrame(0xA, data) }; continue }
                0xA -> continue
                0x0 -> if (messageOpcode < 0) throw IllegalStateException("Unexpected continuation")
                0x1, 0x2 -> {
                    if (messageOpcode >= 0) throw IllegalStateException("Interleaved message")
                    messageOpcode = opcode
                }
                else -> throw IllegalStateException("Unknown opcode $opcode")
            }
            assembled.write(data)
            if (fin) return SpMessage(messageOpcode == 0x1, assembled.toByteArray(), System.nanoTime() / 1000)
        }
    }
}
