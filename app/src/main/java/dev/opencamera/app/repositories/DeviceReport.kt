/*
 * SPDX-FileCopyrightText: Open Camera contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.opencamera.app.repositories

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.core.content.pm.PackageInfoCompat
import dev.opencamera.profiles.DeviceProfile
import dev.opencamera.profiles.LensChip
import dev.opencamera.profiles.LensPlan
import dev.opencamera.profiles.ProfileJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Result of opening one zoom chip and reading a frame from it. */
data class StopResult(
    val label: String,
    val cameraId: String,
    val zoom: Float,
    val opened: Boolean,
    val chroma: Float? = null,
    val luma: Float? = null,
    val error: String? = null,
    val millis: Long = 0,
) {
    /** Null when no frame arrived; false for a grey/mono picture. */
    val colour: Boolean? get() = chroma?.let { it >= ChromaStats.COLOUR_THRESHOLD }

    fun toJson(): JSONObject = JSONObject().apply {
        put("label", label)
        put("cameraId", cameraId)
        put("zoom", zoom.toDouble())
        put("opened", opened)
        chroma?.let { put("chroma", it.toDouble()) }
        luma?.let { put("luma", it.toDouble()) }
        colour?.let { put("colour", it) }
        error?.let { put("error", it) }
        put("ms", millis)
    }
}

/** Chroma of a YUV frame: mean distance of U/V from neutral plus their spread. Mono sensors give ~0. */
object ChromaStats {
    const val COLOUR_THRESHOLD = 1.0f

    /** [u] and [v] hold one sample per chroma pixel (128 = neutral). */
    fun chroma(u: ByteArray, v: ByteArray): Float {
        val n = minOf(u.size, v.size)
        if (n == 0) return 0f
        var dev = 0.0
        var sum = 0.0
        var sq = 0.0
        for (i in 0 until n) {
            val cu = (u[i].toInt() and 0xff) - 128
            val cv = (v[i].toInt() and 0xff) - 128
            dev += abs(cu) + abs(cv)
            sum += cu + cv
            sq += cu * cu + cv * cv
        }
        val count = 2.0 * n
        val mean = sum / count
        val spread = sqrt(maxOf(0.0, sq / count - mean * mean))
        return round1(dev / count + spread)
    }

    fun mean(y: ByteArray): Float =
        if (y.isEmpty()) 0f else round1(y.sumOf { it.toInt() and 0xff }.toDouble() / y.size)

    private fun round1(x: Double) = ((x * 10).roundToInt() / 10f)
}

/**
 * Builds and sends the device report from Settings: the scanned profile, the profile in use and
 * a self-test of every zoom chip. Sending is always started by the user after a preview.
 */
class DeviceReport(private val context: Context, private val profiles: DeviceProfileRepository) {

    /** Opens every back zoom chip the app would show and reads one frame. Never throws. */
    suspend fun selfTest(): List<StopResult> = withContext(Dispatchers.Default) {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return@withContext emptyList()
        }
        runCatching {
            val manager = context.getSystemService(CameraManager::class.java)
            val back = manager.cameraIdList.filter {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraMetadata.LENS_FACING_BACK
            }.toSet()
            LensPlan.from(profiles.profile()).chips(back).map { testChip(manager, it) }
        }.onFailure { Log.w(LOG_TAG, "Self-test failed", it) }.getOrDefault(emptyList())
    }

    suspend fun build(results: List<StopResult>): JSONObject = withContext(Dispatchers.Default) {
        val resolved: DeviceProfile = profiles.profile()
        val manager = context.getSystemService(CameraManager::class.java)
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        JSONObject().apply {
            put("reportVersion", 1)
            put("app", JSONObject().apply {
                put("package", context.packageName)
                put("versionName", info?.versionName ?: "")
                put("versionCode", info?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L)
            })
            put("build", JSONObject().apply {
                put("brand", Build.BRAND)
                put("manufacturer", Build.MANUFACTURER)
                put("device", Build.DEVICE)
                put("model", Build.MODEL)
                put("product", Build.PRODUCT)
                put("fingerprint", Build.FINGERPRINT)
                put("sdk", Build.VERSION.SDK_INT)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) put("soc", Build.SOC_MODEL)
            })
            put("listedIds", JSONArray(runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())))
            put("auto", ProfileJson.toJson(profiles.autoProfile()))
            put("resolved", JSONObject().apply {
                put("id", resolved.id)
                put("source", resolved.source.key)
                put("zoomStops", ProfileJson.toJson(resolved).optJSONArray("zoomStops") ?: JSONArray())
            })
            put("selfTest", JSONArray(results.map { it.toJson() }))
        }
    }

    /** POSTs the report; returns the report id, or throws with a message for the user. */
    suspend fun send(report: JSONObject): String = withContext(Dispatchers.IO) {
        val c = URL(ENDPOINT).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(report.toString().toByteArray()) }
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (code !in 200..299) error(json?.optString("error")?.ifEmpty { null } ?: "HTTP $code")
            json?.optString("id")?.ifEmpty { null } ?: error("no report id")
        } finally {
            c.disconnect()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun testChip(manager: CameraManager, chip: LensChip): StopResult {
        val started = SystemClock.elapsedRealtime()
        fun done(opened: Boolean, chroma: Float? = null, luma: Float? = null, error: String? = null) =
            StopResult(chip.label, chip.cameraId, chip.zoomRatio, opened, chroma, luma, error,
                SystemClock.elapsedRealtime() - started)

        val thread = HandlerThread("lens-self-test").apply { start() }
        val handler = Handler(thread.looper)
        var device: CameraDevice? = null
        var reader: ImageReader? = null
        try {
            val chars = manager.getCameraCharacteristics(chip.cameraId)
            val size = smallYuvSize(chars) ?: return done(false, error = "no YUV output")
            val opened = CompletableDeferred<Result<CameraDevice>>()
            manager.openCamera(chip.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { opened.complete(Result.success(camera)) }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    opened.complete(Result.failure(IllegalStateException("disconnected")))
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    opened.complete(Result.failure(IllegalStateException("camera error $error")))
                }
            }, handler)
            device = (withTimeoutOrNull(OPEN_TIMEOUT_MS) { opened.await() }
                ?: return done(false, error = "open timed out")).getOrElse { return done(false, error = it.message) }

            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            val frames = CompletableDeferred<Pair<Float, Float>>()
            var seen = 0
            reader.setOnImageAvailableListener({ r ->
                val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                image.use {
                    // Skip the first frames while exposure and white balance settle.
                    if (++seen < SETTLE_FRAMES || frames.isCompleted) return@use
                    val (y, u, v) = samples(it)
                    frames.complete(ChromaStats.chroma(u, v) to ChromaStats.mean(y))
                }
            }, handler)

            val session = CompletableDeferred<CameraCaptureSession?>()
            @Suppress("DEPRECATION")
            device.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session.complete(s) }
                override fun onConfigureFailed(s: CameraCaptureSession) { session.complete(null) }
            }, handler)
            val s = withTimeoutOrNull(OPEN_TIMEOUT_MS) { session.await() }
                ?: return done(true, error = "session not configured")
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                applyZoom(this, chars, chip.zoomRatio)
            }.build()
            s.setRepeatingRequest(request, null, handler)
            val (chroma, luma) = withTimeoutOrNull(FRAME_TIMEOUT_MS) { frames.await() }
                ?: return done(true, error = "no frame")
            return done(true, chroma, luma)
        } catch (e: Exception) {
            return done(device != null, error = "${e.javaClass.simpleName}: ${e.message}".take(160))
        } finally {
            runCatching { device?.close() }
            runCatching { reader?.close() }
            thread.quitSafely()
        }
    }

    private fun smallYuvSize(chars: CameraCharacteristics): Size? =
        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.filter { it.width >= 320 && it.height >= 240 }
            ?.minByOrNull { it.width * it.height }

    private fun applyZoom(b: CaptureRequest.Builder, chars: CameraCharacteristics, zoom: Float) {
        if (abs(zoom - 1f) < 0.01f) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null && zoom in range.lower..range.upper) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                return
            }
        }
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val w = (active.width() / zoom).toInt()
        val h = (active.height() / zoom).toInt()
        val left = active.left + (active.width() - w) / 2
        val top = active.top + (active.height() - h) / 2
        b.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + w, top + h))
    }

    /** Subsampled Y, U and V planes (every 4th chroma pixel is plenty for the statistics). */
    private fun samples(image: android.media.Image): Triple<ByteArray, ByteArray, ByteArray> {
        fun plane(index: Int, w: Int, h: Int, step: Int): ByteArray {
            val p = image.planes[index]
            val buf = p.buffer
            val out = ArrayList<Byte>((w / step + 1) * (h / step + 1))
            for (row in 0 until h step step) {
                for (col in 0 until w step step) {
                    val i = row * p.rowStride + col * p.pixelStride
                    if (i < buf.limit()) out.add(buf.get(i))
                }
            }
            return out.toByteArray()
        }
        val cw = image.width / 2
        val ch = image.height / 2
        return Triple(plane(0, image.width, image.height, 8), plane(1, cw, ch, 4), plane(2, cw, ch, 4))
    }

    companion object {
        private const val LOG_TAG = "DeviceReport"
        const val ENDPOINT = "https://open-camera-reports.vercel.app/api/report"
        private const val TIMEOUT_MS = 15_000
        private const val OPEN_TIMEOUT_MS = 4_000L
        private const val FRAME_TIMEOUT_MS = 4_000L
        private const val SETTLE_FRAMES = 8
    }
}
