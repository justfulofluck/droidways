package com.example.screenagent

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.min

/** Text-only control channel. No video is sent over this socket. */
class WsClient(
    private val deviceId: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected()
        fun onCommand(type: String, message: JSONObject)
        fun onConnectionLost()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var client: OkHttpClient? = null
    private var socket: WebSocket? = null
    private var lastAckAt = 0L
    private var reconnectAttempt = 0
    private var stopped = false

    private val heartbeat = object : Runnable {
        override fun run() {
            if (stopped) return
            if (lastAckAt != 0L && SystemClock.elapsedRealtime() - lastAckAt > Config.HEARTBEAT_TIMEOUT_MS) {
                Log.w(TAG, "heartbeat timeout")
                listener.onConnectionLost()
                scheduleReconnect()
                return
            }
            send("""{"type":"heartbeat","ts":${System.currentTimeMillis()}}""")
            handler.postDelayed(this, Config.HEARTBEAT_INTERVAL_MS)
        }
    }

    fun start() {
        stopped = false
        connect()
    }

    fun stop() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        socket?.cancel()
        socket = null
        client?.dispatcher?.executorService?.shutdown()
        client = null
    }

    fun send(text: String) {
        socket?.send(text)
    }

    private fun connect() {
        if (stopped) return
        val token = URLEncoder.encode(Config.TOKEN, "UTF-8")
        val url = "${Config.WS_URL}?deviceId=$deviceId&token=$token"
        val request = Request.Builder().url(url).build()

        client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        socket = client!!.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                reconnectAttempt = 0
                lastAckAt = SystemClock.elapsedRealtime()
                handler.post {
                    listener.onConnected()
                    handler.removeCallbacks(heartbeat)
                    handler.post(heartbeat)
                    send("""{"type":"hello","deviceId":"$deviceId","appVersion":1}""")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    val type = json.optString("type", "")
                    if (type == "heartbeat.ack") {
                        lastAckAt = SystemClock.elapsedRealtime()
                        return
                    }
                    handler.post { listener.onCommand(type, json) }
                } catch (e: Exception) {
                    Log.w(TAG, "bad message: ${e.message}")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "socket closed: $code $reason")
                handler.post {
                    listener.onConnectionLost()
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                Log.w(TAG, "socket failure: ${t.message}")
                handler.post {
                    listener.onConnectionLost()
                    scheduleReconnect()
                }
            }
        })
    }

    private fun scheduleReconnect() {
        if (stopped) return
        handler.removeCallbacks(heartbeat)
        reconnectAttempt++
        val delay = min(1000L * (1L shl min(reconnectAttempt, 5)), 30_000L)
        handler.postDelayed({ connect() }, delay)
    }

    companion object {
        private const val TAG = "WsClient"
    }
}
