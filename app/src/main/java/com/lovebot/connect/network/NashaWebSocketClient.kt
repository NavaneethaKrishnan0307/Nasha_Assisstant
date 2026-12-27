package com.lovebot.connect.network

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Outbound WSS client connecting Android (com.lovebot.connect) to nasha-relay Durable Object.
 * Authenticates via Authorization: Bearer <appToken> header (never in URL, never logged).
 */
class NashaWebSocketClient(
    private val relayHost: String = NashaRelayProtocol.DEFAULT_RELAY_HOST,
    private val okHttpClient: OkHttpClient = defaultClient()
) {
    interface Listener {
        fun onConnected()
        fun onTextMessage(text: String)
        fun onBinaryMessage(bytes: ByteArray)
        fun onDisconnected(code: Int, reason: String)
        fun onFailure(error: Throwable)
    }

    private val isOpen = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    @Volatile
    private var socket: WebSocket? = null

    fun connect(deviceId: String, appToken: String, listener: Listener) {
        disconnect()
        isConnecting.set(true)
        val url = "wss://$relayHost/v1/app/$deviceId/ws"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $appToken")
            .build()

        Log.i(TAG, "Opening WSS to wss://$relayHost/v1/app/$deviceId/ws")
        val created = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== socket) return
                isConnecting.set(false)
                isOpen.set(true)
                listener.onConnected()
                webSocket.send(NashaRelayProtocol.buildControlJson("hello"))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== socket) return
                listener.onTextMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== socket) return
                listener.onBinaryMessage(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== socket) return
                isConnecting.set(false)
                isOpen.set(false)
                listener.onDisconnected(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== socket) return
                isConnecting.set(false)
                isOpen.set(false)
                listener.onFailure(t)
            }
        })
        socket = created
    }

    fun sendText(json: String): Boolean {
        val ws = socket ?: return false
        return if (isOpen.get()) ws.send(json) else false
    }

    fun sendBinary(frame: ByteArray): Boolean {
        val ws = socket ?: return false
        return if (isOpen.get()) ws.send(frame.toByteString(0, frame.size)) else false
    }

    fun connected(): Boolean = isOpen.get()
    fun isConnectedOrConnecting(): Boolean = isOpen.get() || isConnecting.get()

    fun disconnect(reason: String = "client_disconnect") {
        isConnecting.set(false)
        isOpen.set(false)
        val old = socket
        socket = null
        try {
            old?.close(1000, reason)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "NashaWebSocketClient"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
