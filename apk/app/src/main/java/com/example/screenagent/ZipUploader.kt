package com.example.screenagent

import android.content.Context
import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Zips the MP4 and uploads it. Keeps files on failure so they can be retried. */
class ZipUploader(private val context: Context) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val outboxDir: File
        get() = File(context.filesDir, "outbox").apply { mkdirs() }

    fun zip(mp4: File, sessionId: String): File? {
        if (!mp4.exists() || mp4.length() == 0L) return null
        val zip = File(outboxDir, "$sessionId.zip")
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(zip))).use { zos ->
                zos.putNextEntry(ZipEntry("$sessionId.mp4"))
                BufferedInputStream(FileInputStream(mp4)).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        zos.write(buffer, 0, read)
                    }
                }
                zos.closeEntry()
            }
            return zip
        } catch (e: Exception) {
            Log.e(TAG, "zip failed: ${e.message}")
            if (zip.exists()) zip.delete()
            return null
        }
    }

    fun upload(zip: File, sessionId: String, onResult: (Boolean, String?) -> Unit) {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("deviceId", DeviceId.get(context))
            .addFormDataPart("sessionId", sessionId)
            .addFormDataPart("token", Config.TOKEN)
            .addFormDataPart(
                "file",
                zip.name,
                zip.asRequestBody("application/zip".toMediaType()),
            )
            .build()

        val request = Request.Builder().url(Config.UPLOAD_URL).post(body).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                Log.w(TAG, "upload failed: ${e.message}")
                onResult(false, e.message)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val ok = it.isSuccessful
                    val message = if (ok) {
                        try {
                            JSONObject(it.body?.string().orEmpty()).optString("fileId")
                        } catch (_: Exception) {
                            "uploaded"
                        }
                    } else {
                        "HTTP ${it.code}"
                    }
                    Log.i(TAG, "upload result ok=$ok message=$message")
                    onResult(ok, message)
                }
            }
        })
    }

    /** Retry zips that were left behind from a previous failed upload. */
    fun retryPending() {
        val zips = outboxDir.listFiles { _, name -> name.endsWith(".zip") } ?: return
        zips.forEach { zip ->
            val sessionId = zip.nameWithoutExtension
            upload(zip, sessionId) { ok, _ ->
                if (ok) {
                    zip.delete()
                    File(File(context.filesDir, "recordings"), "$sessionId.mp4").delete()
                }
            }
        }
    }

    companion object {
        private const val TAG = "ZipUploader"
    }
}
