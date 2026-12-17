package com.example.screenagent

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import kotlin.math.min

/** Headless foreground service: commands in, recording + upload out. No UI. */
class MediaProjectionService : Service() {

    private lateinit var wsClient: WsClient
    private lateinit var uploader: ZipUploader
    private val handler = Handler(Looper.getMainLooper())
    private var deviceId: String = ""
    private var recorder: ScreenshotRecorder? = null
    private var activeSessionId: String? = null
    private var timer: Runnable? = null

    private val wsListener = object : WsClient.Listener {
        override fun onConnected() {
            Log.i(TAG, "connected to server")
        }

        override fun onCommand(type: String, message: JSONObject) {
            when (type) {
                "start" -> {
                    val id = message.optString("sessionId").ifBlank { UUID.randomUUID().toString() }
                    val duration = message.optLong("maxDurationMs", Config.MAX_RECORDING_MS)
                        .coerceIn(1000L, Config.MAX_RECORDING_MS)
                    startRecording(id, duration)
                }

                "stop" -> {
                    val id = message.optString("sessionId")
                    if (id.isBlank() || id == activeSessionId) {
                        stopRecording("SERVER_COMMAND")
                    }
                }
            }
        }

        override fun onConnectionLost() {
            // Server gone / unreachable: never keep recording unattended.
            stopRecording("SERVER_DISCONNECTED")
        }
    }

    override fun onCreate() {
        super.onCreate()
        deviceId = DeviceId.get(this)
        uploader = ZipUploader(this)
        wsClient = WsClient(deviceId, wsListener)
        promoteToForeground()
        wsClient.start()
        uploader.retryPending()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startRecording(sessionId: String, durationMs: Long) {
        if (recorder != null) {
            send("""{"type":"recording.rejected","sessionId":"$sessionId","reason":"ALREADY_RECORDING"}""")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            send("""{"type":"recording.failed","sessionId":"$sessionId","reason":"ANDROID_TOO_OLD"}""")
            return
        }
        val access = ScreenAccessService.instance
        if (access == null) {
            send("""{"type":"recording.failed","sessionId":"$sessionId","reason":"ACCESSIBILITY_DISABLED"}""")
            return
        }

        activeSessionId = sessionId
        try {
            recorder = ScreenshotRecorder(this, access, sessionId) { reason, file, error ->
                onRecordingFinished(sessionId, reason, file, error)
            }.also { it.start() }
        } catch (e: Exception) {
            Log.e(TAG, "start failed: ${e.message}")
            recorder = null
            activeSessionId = null
            send("""{"type":"recording.failed","sessionId":"$sessionId","reason":"START_ERROR"}""")
            return
        }

        timer?.let { handler.removeCallbacks(it) }
        val timerRunnable = Runnable { stopRecording("TIMEOUT") }
        timer = timerRunnable
        handler.postDelayed(timerRunnable, min(durationMs, Config.MAX_RECORDING_MS))

        send("""{"type":"recording.started","sessionId":"$sessionId","deviceId":"$deviceId","startedAt":${System.currentTimeMillis()}}""")
    }

    private fun onRecordingFinished(
        sessionId: String,
        reason: String,
        file: java.io.File?,
        error: String?,
    ) {
        // Called from the capture thread -> hop back to the main thread.
        handler.post {
            recorder = null
            activeSessionId = null
            timer?.let { handler.removeCallbacks(it) }
            timer = null

            val size = file?.length() ?: 0L
            val err = if (error != null) ",\"error\":\"$error\"" else ""
            send("""{"type":"recording.stopped","sessionId":"$sessionId","deviceId":"$deviceId","reason":"$reason","sizeBytes":$size$err}""")

            if (file != null) {
                val zip = uploader.zip(file, sessionId)
                if (zip != null) {
                    uploader.upload(zip, sessionId) { ok, message ->
                        if (ok) {
                            file.delete()
                            zip.delete()
                            Log.i(TAG, "uploaded and deleted local files: $message")
                        } else {
                            Log.w(TAG, "upload pending, keeping local files: $message")
                        }
                    }
                }
            }
        }
    }

    private fun stopRecording(reason: String) {
        val current = recorder
        if (current == null) {
            activeSessionId = null
            return
        }
        current.stop(reason)
    }

    private fun send(text: String) {
        if (::wsClient.isInitialized) wsClient.send(text)
    }

    private fun promoteToForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        return Notification.Builder(this, AgentApp.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("System Service")
            .setContentText("Running")
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopRecording("SERVICE_DESTROYED")
        if (::wsClient.isInitialized) wsClient.stop()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "AgentService"
    }
}
