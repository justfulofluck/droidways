package com.example.screenagent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Display
import androidx.annotation.RequiresApi
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Records the screen by taking AccessibilityService screenshots and encoding
 * them into a 320p H.264 MP4. No MediaProjection, no consent popup.
 *
 * All callbacks and media work run on a single scheduler thread.
 */
@RequiresApi(Build.VERSION_CODES.R)
class ScreenshotRecorder(
    context: Context,
    private val accessibilityService: AccessibilityService,
    val sessionId: String,
    private val onFinished: (reason: String, file: File?, error: String?) -> Unit,
) {
    private val recordingDir = File(context.filesDir, "recordings").apply { mkdirs() }
    private val outputFile = File(recordingDir, "$sessionId.mp4")
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val startedAtNanos = SystemClock.elapsedRealtimeNanos()

    private var width = 0
    private var height = Config.TARGET_HEIGHT
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var lastPtsUs = 0L

    @Volatile private var running = true
    private var inFlight = false
    private var finished = false
    private var stopReason = ""
    private var nextScheduled: ScheduledFuture<*>? = null

    fun start() {
        scheduler.execute { scheduleNext(0L) }
    }

    fun stop(reason: String) {
        if (finished) return
        if (stopReason.isBlank()) stopReason = reason
        running = false
        nextScheduled?.cancel(false)
        scheduler.execute { maybeFinish() }
    }

    private fun scheduleNext(delayMs: Long) {
        if (!running || finished) return
        nextScheduled = scheduler.schedule(
            { requestScreenshot() },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun requestScreenshot() {
        if (!running || finished) {
            maybeFinish()
            return
        }
        if (inFlight) return
        inFlight = true
        try {
            accessibilityService.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                scheduler,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        inFlight = false
                        val bitmap = toBitmap(screenshot)
                        if (!running || finished) {
                            bitmap?.recycle()
                            maybeFinish()
                            return
                        }
                        if (bitmap != null) {
                            try {
                                processFrame(bitmap)
                            } catch (e: Exception) {
                                Log.e(TAG, "encode error: ${e.message}")
                                stopInternal("ENCODER_ERROR")
                                bitmap.recycle()
                                return
                            }
                            bitmap.recycle()
                        }
                        scheduleNext(Config.CAPTURE_INTERVAL_MS)
                    }

                    override fun onFailure(errorCode: Int) {
                        inFlight = false
                        Log.w(TAG, "takeScreenshot failed: $errorCode")
                        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS) {
                            stopInternal("ACCESSIBILITY_DISABLED")
                            return
                        }
                        if (!running || finished) {
                            maybeFinish()
                            return
                        }
                        val delay = if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            150L
                        } else {
                            Config.CAPTURE_INTERVAL_MS
                        }
                        scheduleNext(delay)
                    }
                },
            )
        } catch (e: Exception) {
            inFlight = false
            Log.e(TAG, "takeScreenshot threw: ${e.message}")
            stopInternal("CAPTURE_ERROR")
        }
    }

    private fun toBitmap(result: AccessibilityService.ScreenshotResult): Bitmap? {
        val hardwareBuffer = result.hardwareBuffer ?: return null
        return try {
            val wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, result.colorSpace) ?: return null
            wrapped.copy(Bitmap.Config.ARGB_8888, false)
        } catch (e: Exception) {
            Log.w(TAG, "screenshot decode failed: ${e.message}")
            null
        } finally {
            hardwareBuffer.close()
        }
    }

    private fun processFrame(source: Bitmap) {
        var scaled: Bitmap? = null
        try {
            if (codec == null) {
                val sw = source.width
                val sh = source.height
                if (sw <= 0 || sh <= 0) return
                var w = (Config.TARGET_HEIGHT.toFloat() * sw / sh).roundToInt()
                if (w % 2 != 0) w++
                width = w.coerceAtLeast(2)
                height = Config.TARGET_HEIGHT
                setupEncoder()
            }
            val c = codec ?: return
            scaled = if (source.width == width && source.height == height) {
                source
            } else {
                Bitmap.createScaledBitmap(source, width, height, true)
            }

            val inIndex = c.dequeueInputBuffer(20_000L)
            if (inIndex < 0) return

            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            val yuv = rgbToYuv420(pixels, width, height)

            val image = try {
                c.getInputImage(inIndex)
            } catch (_: Exception) {
                null
            }
            if (image != null) {
                writeYuv(image, yuv, width, height)
                image.close()
            } else {
                val buffer = c.getInputBuffer(inIndex)
                if (buffer != null) {
                    buffer.clear()
                    buffer.put(yuv.y)
                    buffer.put(yuv.u)
                    buffer.put(yuv.v)
                }
            }

            lastPtsUs = max(
                (SystemClock.elapsedRealtimeNanos() - startedAtNanos) / 1000L,
                lastPtsUs + 1L,
            )
            c.queueInputBuffer(inIndex, 0, width * height * 3 / 2, lastPtsUs, 0)
            drainEncoder(false)
        } finally {
            if (scaled != null && scaled !== source) scaled.recycle()
        }
    }

    private fun setupEncoder() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, Config.BIT_RATE)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, Config.TARGET_FPS)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, Config.I_FRAME_INTERVAL_SEC)

        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        codec = c
        muxer = MediaMuxer(outputFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        Log.i(TAG, "session=$sessionId ${width}x$height @${Config.TARGET_FPS}fps")
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        var idle = 0
        while (true) {
            val outIndex = c.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return
                if (++idle > 20) return
                continue
            }
            idle = 0
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val m = muxer
                if (m != null && !muxerStarted) {
                    trackIndex = m.addTrack(c.outputFormat)
                    m.start()
                    muxerStarted = true
                }
                continue
            }
            if (outIndex < 0) continue

            val buffer = c.getOutputBuffer(outIndex)
            if (buffer != null && info.size > 0 && muxerStarted &&
                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
            ) {
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                muxer?.writeSampleData(trackIndex, buffer, info)
            }
            c.releaseOutputBuffer(outIndex, false)
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
        }
    }

    private fun stopInternal(reason: String) {
        if (finished) return
        if (stopReason.isBlank()) stopReason = reason
        running = false
        nextScheduled?.cancel(false)
        maybeFinish()
    }

    private fun maybeFinish() {
        if (finished || inFlight) return
        finishOnScheduler()
    }

    private fun finishOnScheduler() {
        if (finished) return
        finished = true
        running = false
        nextScheduled?.cancel(false)

        try {
            val c = codec
            if (c != null) {
                try {
                    val inIndex = c.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        c.queueInputBuffer(
                            inIndex,
                            0,
                            0,
                            lastPtsUs,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                    }
                } catch (_: Exception) {
                }
                try {
                    drainEncoder(true)
                } catch (_: Exception) {
                }
                try {
                    c.stop()
                } catch (_: Exception) {
                }
                try {
                    c.release()
                } catch (_: Exception) {
                }
            }
        } finally {
            codec = null
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            muxer = null
        }

        scheduler.shutdown()
        val file = if (outputFile.exists() && outputFile.length() > 0L) outputFile else null
        val reason = stopReason.ifBlank { "STOPPED" }
        Log.i(TAG, "finished session=$sessionId reason=$reason file=${file?.length() ?: 0}")
        onFinished(reason, file, if (file == null) "empty or missing output" else null)
    }

    private class Yuv(val y: ByteArray, val u: ByteArray, val v: ByteArray)

    private fun rgbToYuv420(pixels: IntArray, w: Int, h: Int): Yuv {
        val y = ByteArray(w * h)
        val uvW = w / 2
        val uvH = h / 2
        val u = ByteArray(uvW * uvH)
        val v = ByteArray(uvW * uvH)

        for (row in 0 until h) {
            val rowOffset = row * w
            for (col in 0 until w) {
                val px = pixels[rowOffset + col]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val yv = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                y[rowOffset + col] = yv.coerceIn(0, 255).toByte()
            }
        }

        for (crow in 0 until uvH) {
            val row0 = (crow * 2) * w
            val row1 = row0 + w
            for (ccol in 0 until uvW) {
                val x0 = ccol * 2
                val p00 = pixels[row0 + x0]
                val p01 = pixels[row0 + x0 + 1]
                val p10 = pixels[row1 + x0]
                val p11 = pixels[row1 + x0 + 1]
                val r = (((p00 shr 16) and 0xFF) + ((p01 shr 16) and 0xFF) +
                    ((p10 shr 16) and 0xFF) + ((p11 shr 16) and 0xFF)) / 4
                val g = (((p00 shr 8) and 0xFF) + ((p01 shr 8) and 0xFF) +
                    ((p10 shr 8) and 0xFF) + ((p11 shr 8) and 0xFF)) / 4
                val b = ((p00 and 0xFF) + (p01 and 0xFF) + (p10 and 0xFF) + (p11 and 0xFF)) / 4
                val uu = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val vv = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                u[crow * uvW + ccol] = uu.coerceIn(0, 255).toByte()
                v[crow * uvW + ccol] = vv.coerceIn(0, 255).toByte()
            }
        }
        return Yuv(y, u, v)
    }

    private fun writeYuv(image: Image, yuv: Yuv, w: Int, h: Int) {
        val planes = image.planes
        val yPlane = planes[0]
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        for (row in 0 until h) {
            val base = row * yRowStride
            val src = row * w
            for (col in 0 until w) {
                yBuf.put(base + col * yPixelStride, yuv.y[src + col])
            }
        }

        val uPlane = planes[1]
        val vPlane = planes[2]
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        val uvW = w / 2
        val uvH = h / 2
        for (row in 0 until uvH) {
            val uBase = row * uRowStride
            val vBase = row * vRowStride
            val src = row * uvW
            for (col in 0 until uvW) {
                uBuf.put(uBase + col * uPixelStride, yuv.u[src + col])
                vBuf.put(vBase + col * vPixelStride, yuv.v[src + col])
            }
        }
    }

    companion object {
        private const val TAG = "ScreenshotRecorder"
    }
}
