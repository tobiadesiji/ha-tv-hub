package uk.co.tsasystems.tvhub.sendspin

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.EOFException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A WebSocket the TV opens to a Sendspin server (client-initiated connection), over OkHttp. */
class OkSocket(url: String) : SpSocket {
    private val queue = LinkedBlockingQueue<SpMessage>(256)
    @Volatile private var closed = false
    private val ws: WebSocket

    init {
        ws = client.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    enqueue(webSocket, SpMessage(true, text.toByteArray(Charsets.UTF_8), System.nanoTime() / 1000))
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    enqueue(webSocket, SpMessage(false, bytes.toByteArray(), System.nanoTime() / 1000))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    end()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = end()

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = end()
            },
        )
    }

    // The stream is ordered. Reconnect on overload instead of playing an ever-growing backlog.
    @Synchronized private fun enqueue(socket: WebSocket, message: SpMessage) {
        if (!closed && !queue.offer(message)) {
            end()
            socket.cancel()
        }
    }

    @Synchronized private fun end() {
        if (closed) return
        closed = true
        queue.clear()
        queue.offer(CLOSED)
    }

    override fun sendText(text: String) {
        if (closed || !ws.send(text)) throw EOFException("Closed")
    }

    override fun sendBinary(data: ByteArray) {
        if (closed || !ws.send(data.toByteString())) throw EOFException("Closed")
    }

    override fun receive(): SpMessage {
        val m = queue.poll(90, TimeUnit.SECONDS) ?: throw EOFException("No messages for 90 s")
        if (m === CLOSED) {
            queue.put(CLOSED)
            throw EOFException("Closed")
        }
        return m
    }

    override fun close() {
        if (!closed) runCatching { ws.close(1000, null) }
        end()
    }

    companion object {
        private val CLOSED = SpMessage(false, ByteArray(0), 0)

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }
    }
}
