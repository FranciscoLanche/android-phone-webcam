package com.sibo.plugcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import kotlin.math.abs

/**
 * Camera2 -> MediaCodec (surface input) -> socket, with Camera2 manual controls.
 * The encoder output is Annex B, exactly what the desktop decoder expects.
 */
class CameraStreamer(
    private val context: Context,
    private val cameraId: String,
    private val physicalId: String?,
    private val reqWidth: Int,
    private val reqHeight: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val codecName: String,
    private val videoOut: OutputStream,
    private val controlOut: OutputStream,
    private val onFatal: (String) -> Unit,
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("plugcam-camera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    @Volatile private var running = false
    @Volatile private var drainThread: Thread? = null

    private var chars: CameraCharacteristics? = null
    private var captureSize = Size(1920, 1080)
    private var fpsRange: Range<Int> = Range(30, 30)
    private var isoRange: Range<Int> = Range(100, 3200)
    private var exposureRange: Range<Long> = Range(64_518L, 32_000_000_000L)
    private var minFocus = 0f
    private var maxFocus = 0f
    private var maxZoom = 1f
    private var hasFlash = false
    private var afModes: IntArray = IntArray(0)
    private var awbModes: IntArray = IntArray(0)

    // Manual state, changed from the control socket.
    @Volatile private var manual = false
    @Volatile private var iso = 400
    @Volatile private var exposureNs = 16_666_666L
    @Volatile private var focusDiopters = -1f // < 0 = autofocus
    @Volatile private var wbMode = "auto"
    @Volatile private var wbGains: FloatArray? = null
    @Volatile private var zoomRatio = 1f
    @Volatile private var torch = false

    private val lock = Any()

    /** Picks the capture size and starts the encoder. Returns the size the stream will carry. */
    fun prepare(): Size {
        val logical = manager.getCameraCharacteristics(cameraId)
        val c = physicalId?.let { manager.getCameraCharacteristics(it) } ?: logical
        chars = c
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("camera $cameraId has no stream configuration map")
        val sizes = (map.getOutputSizes(MediaCodec::class.java) ?: map.getOutputSizes(android.graphics.ImageFormat.PRIVATE)).toList()
        captureSize = pickSize(sizes, reqWidth, reqHeight)
        fpsRange = pickFpsRange(c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES), fps)
        c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { isoRange = it }
        c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { exposureRange = it }
        minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        maxFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        maxZoom = if (physicalId != null) {
            c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        } else {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper
                ?: c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                ?: 1f
        }
        hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
        afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)

        val mime = if (Proto.codecId(codecName) == Proto.CODEC_H265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, captureSize.width, captureSize.height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fpsRange.upper)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / fpsRange.upper * 5)
        if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
        }
        val enc = MediaCodec.createEncoderByType(mime)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = enc.createInputSurface()
        enc.start()
        try {
            enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1) })
        } catch (e: Exception) {
            Log.w(TAG, "low latency parameter not accepted: ${e.message}")
        }
        codec = enc
        return captureSize
    }

    /** Opens the camera, starts the repeating request and the encoder drain thread. */
    @SuppressLint("MissingPermission")
    fun startCamera() {
        running = true
        val enc = codec ?: throw IllegalStateException("prepare() first")
        val surface = inputSurface!!
        drainThread = Thread({ drainLoop(enc) }, "plugcam-drain").apply { start() }
        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                try {
                    val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    builder.addTarget(surface)
                    applyRequest(builder)
                    val output = OutputConfiguration(surface)
                    physicalId?.let(output::setPhysicalCameraId)
                    camera.createCaptureSessionByOutputConfigurations(listOf(output), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            try {
                                s.setRepeatingRequest(builder.build(), null, handler)
                                emitStatus()
                            } catch (e: Exception) {
                                fail("repeating request: ${e.message}")
                            }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) = fail("capture session failed")
                    }, handler)
                } catch (e: Exception) {
                    fail("start camera: ${e.message}")
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                if (running) fail("camera disconnected")
            }

            override fun onError(camera: CameraDevice, error: Int) = fail("camera error $error")
        }, handler)
    }

    fun stop() {
        running = false
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        if (hasFlash) try { manager.setTorchMode(cameraId, false) } catch (_: Exception) {}
        session = null
        device = null
        codec = null
        inputSurface = null
        thread.quitSafely()
    }

    private fun fail(message: String) {
        Log.e(TAG, message)
        onFatal(message)
    }

    private fun drainLoop(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val idx = enc.dequeueOutputBuffer(info, 20_000)
                if (idx < 0) continue
                val buf = enc.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    val data = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    buf.get(data)
                    val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    synchronized(lock) {
                        Proto.writePacket(videoOut, data, info.presentationTimeUs, key, config)
                        videoOut.flush()
                    }
                }
                enc.releaseOutputBuffer(idx, false)
            }
        } catch (e: Exception) {
            if (running) fail("video socket: ${e.message}")
        }
    }

    private fun applyRequest(b: CaptureRequest.Builder) {
        setCameraKey(b, CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        if (manual) {
            setCameraKey(b, CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            setCameraKey(b, CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(isoRange.lower, isoRange.upper))
            val frameDurationNs = 1_000_000_000L / fpsRange.upper
            val exposure = exposureNs.coerceIn(exposureRange.lower, exposureRange.upper).coerceAtMost(frameDurationNs)
            setCameraKey(b, CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
            setCameraKey(b, CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs)
        } else {
            setCameraKey(b, CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }
        if (focusDiopters >= 0f && maxFocus > 0f) {
            setCameraKey(b, CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            setCameraKey(b, CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters.coerceIn(0f, maxFocus))
        } else {
            val mode = when {
                afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) -> CaptureRequest.CONTROL_AF_MODE_AUTO
                afModes.contains(CaptureRequest.CONTROL_AF_MODE_MACRO) -> CaptureRequest.CONTROL_AF_MODE_MACRO
                else -> CaptureRequest.CONTROL_AF_MODE_OFF
            }
            setCameraKey(b, CaptureRequest.CONTROL_AF_MODE, mode)
        }
        val gains = wbGains
        if (gains != null && gains.size == 3) {
            setCameraKey(b, CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            setCameraKey(b, CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_FAST)
            setCameraKey(b, CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(gains[0], gains[1], gains[1], gains[2]))
        } else {
            val wanted = when (wbMode) {
                "daylight" -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                "cloudy" -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                "tungsten" -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                "fluorescent" -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
            }
            val mode = if (awbModes.contains(wanted)) wanted else CaptureRequest.CONTROL_AWB_MODE_AUTO
            setCameraKey(b, CaptureRequest.CONTROL_AWB_MODE, mode)
        }
        val ratio = zoomRatio.coerceIn(1f, maxZoom)
        if (physicalId == null) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
        } else {
            val active = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (active != null) {
                val width = (active.width() / ratio).toInt().coerceAtLeast(1)
                val height = (active.height() / ratio).toInt().coerceAtLeast(1)
                val left = active.left + (active.width() - width) / 2
                val top = active.top + (active.height() - height) / 2
                setCameraKey(b, CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + width, top + height))
            }
        }
        if (physicalId != null) {
            setCameraKey(b, CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        }
    }

    private fun <T> setCameraKey(builder: CaptureRequest.Builder, key: CaptureRequest.Key<T>, value: T) {
        if (physicalId == null) builder.set(key, value) else builder.setPhysicalCameraKey(key, value, physicalId)
    }

    private fun reapply() {
        val cam = device ?: return
        val s = session ?: return
        val surface = inputSurface ?: return
        handler.post {
            try {
                val builder = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                builder.addTarget(surface)
                applyRequest(builder)
                s.setRepeatingRequest(builder.build(), null, handler)
                emitStatus()
            } catch (e: Exception) {
                fail("apply request: ${e.message}")
            }
        }
    }

    /** Applies one JSON command from the desktop. Unknown fields are ignored. */
    fun onCommand(json: JSONObject) {
        when (json.optString("cmd")) {
            "manual" -> {
                manual = json.optBoolean("enabled", manual)
                if (json.has("iso")) iso = json.optInt("iso", iso)
                if (json.has("exposureNs")) exposureNs = json.optLong("exposureNs", exposureNs)
                if (json.has("focusDiopters")) focusDiopters = json.optDouble("focusDiopters", focusDiopters.toDouble()).toFloat()
                if (json.has("wb")) {
                    wbMode = json.optString("wb", wbMode)
                    wbGains = null
                }
                if (json.has("wbGains")) {
                    val arr = json.optJSONArray("wbGains")
                    wbGains = if (arr != null && arr.length() == 3) floatArrayOf(arr.getDouble(0).toFloat(), arr.getDouble(1).toFloat(), arr.getDouble(2).toFloat()) else null
                }
                reapply()
            }
            "zoom" -> {
                zoomRatio = json.optDouble("ratio", zoomRatio.toDouble()).toFloat()
                reapply()
            }
            "torch" -> setTorch(json.optBoolean("on", false))
            "reset" -> {
                manual = false
                focusDiopters = -1f
                wbMode = "auto"
                wbGains = null
                zoomRatio = 1f
                reapply()
            }
        }
    }

    fun zoomBy(factor: Float) {
        zoomRatio = (zoomRatio * factor).coerceIn(1f, maxZoom)
        reapply()
    }

    fun setTorch(on: Boolean) {
        if (!hasFlash) return
        if (physicalId != null) {
            torch = on
            reapply()
            return
        }
        try {
            manager.setTorchMode(cameraId, on)
            torch = on
            emitStatus()
        } catch (e: Exception) {
            Log.w(TAG, "torch: ${e.message}")
        }
    }

    fun emitStatus() {
        val c = chars ?: return
        val obj = JSONObject()
            .put("type", "status")
            .put("cameraId", cameraId)
            .put("manual", manual)
            .put("iso", iso.coerceIn(isoRange.lower, isoRange.upper))
            .put("exposureNs", exposureNs.coerceIn(exposureRange.lower, exposureRange.upper))
            .put("focusDiopters", focusDiopters)
            .put("wb", wbMode)
            .put("zoom", zoomRatio)
            .put("torch", torch)
            .put("width", captureSize.width)
            .put("height", captureSize.height)
            .put("fps", fpsRange.upper)
        synchronized(lock) {
            try {
                controlOut.write((obj.toString() + "\n").toByteArray(Charsets.UTF_8))
                controlOut.flush()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "PlugcamCompanion"

        private fun pickSize(sizes: List<Size>, tw: Int, th: Int): Size {
            if (sizes.isEmpty()) return Size(tw, th)
            sizes.firstOrNull { it.width == tw && it.height == th }?.let { return it }
            val aspect = tw.toDouble() / th
            val same = sizes.filter { abs(it.width.toDouble() / it.height - aspect) < 0.02 && it.width >= tw && it.height >= th }
            if (same.isNotEmpty()) return same.minByOrNull { it.width.toLong() * it.height }!!
            val fit = sizes.filter { it.width <= tw && it.height <= th }
            if (fit.isNotEmpty()) return fit.maxByOrNull { it.width.toLong() * it.height }!!
            return sizes.minByOrNull { abs(it.width.toLong() * it.height - tw.toLong() * th) }!!
        }

        private fun pickFpsRange(ranges: Array<Range<Int>>?, fps: Int): Range<Int> {
            if (ranges == null || ranges.isEmpty()) return Range(fps, fps)
            ranges.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
            ranges.filter { it.upper == fps }.maxByOrNull { it.lower }?.let { return it }
            return ranges.maxByOrNull { it.upper } ?: Range(fps, fps)
        }

        /** Camera inventory and manual ranges, sent to the desktop as JSON. */
        fun capabilities(context: Context, activeCameraId: String, activePhysicalId: String?): JSONObject {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cams = JSONArray()
            for (id in manager.cameraIdList) {
                try {
                    val logical = manager.getCameraCharacteristics(id)
                    cams.put(lensCapabilities(id, null, logical))
                    for (physicalId in logical.physicalCameraIds.sorted()) {
                        try {
                            cams.put(lensCapabilities(id, physicalId, manager.getCameraCharacteristics(physicalId)))
                        } catch (e: Exception) {
                            Log.w(TAG, "physical camera $id/$physicalId: ${e.message}")
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "camera $id: ${e.message}")
                }
            }
            val activeId = activePhysicalId?.let { "$activeCameraId::$it" } ?: activeCameraId
            return JSONObject()
                .put("type", "caps")
                .put("device", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim())
                .put("android", android.os.Build.VERSION.RELEASE)
                .put("active", activeId)
                .put("cameras", cams)
        }

        private fun lensCapabilities(cameraId: String, physicalId: String?, c: CameraCharacteristics): JSONObject {
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
            val aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
            val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) ?: false
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                else -> "external"
            }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val focus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val zoom = if (physicalId != null) {
                c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            } else {
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper
                    ?: c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                    ?: 1f
            }
            val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            val lensId = physicalId?.let { "$cameraId::$it" } ?: cameraId
            return JSONObject()
                .put("id", lensId)
                .put("cameraId", cameraId)
                .put("physicalId", physicalId ?: JSONObject.NULL)
                .put("facing", facing)
                .put("focal", focal.toDouble())
                .put("aperture", aperture.toDouble())
                .put("sensorWidth", sensor?.width ?: 0)
                .put("sensorHeight", sensor?.height ?: 0)
                .put("ois", ois)
                .put("raw", caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW))
                .put("manual", caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR))
                .put("isoMin", iso?.lower ?: 0)
                .put("isoMax", iso?.upper ?: 0)
                .put("exposureMinNs", exp?.lower ?: 0L)
                .put("exposureMaxNs", exp?.upper ?: 0L)
                .put("maxFocusDiopters", focus.toDouble())
                .put("maxZoom", zoom.toDouble())
                .put("hasFlash", c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false)
                .put("af", af?.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) ?: false)
        }
    }
}
