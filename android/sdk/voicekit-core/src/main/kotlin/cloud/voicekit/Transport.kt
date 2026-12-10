package cloud.voicekit

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Carries SIP text to and from the edge. Callbacks run on the executor given to [connect]. */
interface SipTransport {
    var onOpen: (() -> Unit)?
    var onClose: ((Throwable?) -> Unit)?
    var onMessage: ((String) -> Unit)?
    fun connect(url: String, executor: Executor)
    fun send(text: String)
    fun close()
}

/** SIP over secure WebSocket (RFC 7118), subprotocol `sip`, with a ping every 20 seconds. */
class WebSocketTransport(private val client: OkHttpClient = defaultClient) : SipTransport {
    override var onOpen: (() -> Unit)? = null
    override var onClose: ((Throwable?) -> Unit)? = null
    override var onMessage: ((String) -> Unit)? = null

    @Volatile private var socket: WebSocket? = null
    @Volatile private var closed = false

    companion object {
        val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .pingInterval(20, TimeUnit.SECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .build()
        }
    }

    override fun connect(url: String, executor: Executor) {
        closed = false
        val request = Request.Builder().url(url).header("Sec-WebSocket-Protocol", "sip").build()
        lateinit var ws: WebSocket
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                executor.execute { if (webSocket === socket && !closed) onOpen?.invoke() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                executor.execute { if (webSocket === socket && !closed) onMessage?.invoke(text) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                fail(webSocket, null, executor)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = fail(webSocket, null, executor)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = fail(webSocket, t, executor)
        })
        socket = ws
    }

    private fun fail(ws: WebSocket, t: Throwable?, executor: Executor) {
        executor.execute {
            if (ws !== socket || closed) return@execute
            close()
            onClose?.invoke(t)
        }
    }

    override fun send(text: String) {
        if (!closed) socket?.send(text)
    }

    override fun close() {
        if (closed) return
        closed = true
        socket?.close(1000, null)
    }
}
