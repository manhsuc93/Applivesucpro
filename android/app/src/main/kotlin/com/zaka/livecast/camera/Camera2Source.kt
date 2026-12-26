package com.zaka.livecast.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicInteger

class Camera2Source(
    private val context: Context,
    private val onLog: (String) -> Unit = {},
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val generation = AtomicInteger(0)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var surface: Surface? = null
    private var lastTexture: SurfaceTexture? = null

    var currentCameraId: String? = null
        private set
    var isExternal = false
        private set
    var isFrontFacing = false
        private set
    var sourceWidth: Int = 1280
        private set
    var sourceHeight: Int = 720
        private set
    var displayRotationDegrees: Int = 0
        private set

    fun hasPermission(): Boolean =
        context.checkCallingOrSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun availableCameras(): List<String> = try {
        manager.cameraIdList.toList()
    } catch (_: Exception) {
        emptyList()
    }

    private fun pickCamera(preferExternal: Boolean, preferFront: Boolean): String? {
        val ids = availableCameras()
        if (ids.isEmpty()) return null
        var external: String? = null
        var back: String? = null
        var front: String? = null
        for (id in ids) {
            val ch = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_EXTERNAL) external = id
            if (facing == CameraCharacteristics.LENS_FACING_BACK) back = id
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) front = id
        }
        return when {
            preferExternal && external != null -> external
            preferFront -> front ?: back ?: ids.first()
            else -> back ?: front ?: external ?: ids.first()
        }
    }

    private fun computeRotationDegrees(ch: CameraCharacteristics, facing: Int?): Int {
        val displayRotation = runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            wm.defaultDisplay.rotation
        }.getOrDefault(Surface.ROTATION_0)
        val displayDegrees = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val sensorDegrees = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorDegrees + displayDegrees) % 360
        } else {
            (sensorDegrees - displayDegrees + 360) % 360
        }
    }

    private fun pickFpsRange(ch: CameraCharacteristics, targetFps: Int): Range<Int>? {
        val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        if (ranges.isEmpty()) return null
        val target = targetFps.coerceIn(15, 60)
        return ranges.firstOrNull { it.lower == target && it.upper == target }
            ?: ranges.firstOrNull { it.upper == target && it.lower >= 15 }
            ?: ranges.minByOrNull { r ->
                kotlin.math.abs(r.upper - target) * 10 + kotlin.math.abs(r.lower - target)
            }
    }

    fun start(
        texture: SurfaceTexture,
        preferExternal: Boolean,
        preferFront: Boolean,
        targetWidth: Int,
        targetHeight: Int,
        targetFps: Int = 30,
    ): Boolean {
        if (!hasPermission()) {
            onLog("chưa có quyền camera")
            return false
        }
        stop()
        val myGen = generation.incrementAndGet()
        val id = pickCamera(preferExternal, preferFront)
        if (id == null) {
            onLog("không tìm thấy camera nào")
            return false
        }
        return try {
            val ch = manager.getCameraCharacteristics(id)
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            isExternal = facing == CameraCharacteristics.LENS_FACING_EXTERNAL
            isFrontFacing = facing == CameraCharacteristics.LENS_FACING_FRONT
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) as? StreamConfigurationMap
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            val picked = if (sizes != null && sizes.isNotEmpty()) {
                chooseSize(sizes, targetWidth, targetHeight)
            } else {
                Size(1280, 720)
            }
            sourceWidth = picked.width
            sourceHeight = picked.height
            displayRotationDegrees = computeRotationDegrees(ch, facing)

            texture.setDefaultBufferSize(picked.width, picked.height)
            val s = Surface(texture)
            if (!s.isValid) {
                s.release()
                onLog("Surface camera không hợp lệ")
                return false
            }
            surface = s
            lastTexture = texture

            val ht = HandlerThread("livecast-camera").also { it.start() }
            thread = ht
            val h = Handler(ht.looper)
            handler = h
            currentCameraId = id
            val fpsRange = pickFpsRange(ch, targetFps)

            val stateCallback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (generation.get() != myGen || !s.isValid) {
                        runCatching { camera.close() }
                        return
                    }
                    device = camera
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(s)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            if (fpsRange != null) {
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                val minZoom = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1.0f
                                set(CaptureRequest.CONTROL_ZOOM_RATIO, maxOf(1.0f, minZoom))
                            }
                        }.build()
                        camera.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(sess: CameraCaptureSession) {
                                if (generation.get() != myGen || !s.isValid) {
                                    runCatching { sess.close() }
                                    return
                                }
                                session = sess
                                try {
                                    sess.setRepeatingRequest(req, null, h)
                                    onLog(if (isExternal) "đã mở nguồn HDMI/UVC ($id)" else "đã mở camera $id")
                                } catch (e: Exception) {
                                    onLog("không chạy được preview: ${e.message ?: ""}")
                                }
                            }

                            override fun onConfigureFailed(sess: CameraCaptureSession) {
                                onLog("cấu hình phiên camera thất bại")
                            }
                        }, h)
                    } catch (e: Exception) {
                        onLog("tạo capture request lỗi: ${e.message ?: ""}")
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    if (generation.get() == myGen) device = null
                    onLog("camera bị ngắt")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    if (generation.get() == myGen) device = null
                    onLog("camera lỗi $error")
                }
            }
            manager.openCamera(id, stateCallback, h)
            true
        } catch (e: Exception) {
            onLog("mở camera lỗi: ${e.message ?: ""}")
            false
        }
    }

    fun switchToNext(targetWidth: Int = 1280, targetHeight: Int = 720): Boolean {
        val ids = availableCameras()
        if (ids.size < 2) return false
        val idx = ids.indexOf(currentCameraId)
        val next = ids[(idx + 1) % ids.size]
        val ch = runCatching { manager.getCameraCharacteristics(next) }.getOrNull()
        val front = ch?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val ext = ch?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
        val tex = lastTexture ?: return false
        return start(tex, preferExternal = ext, preferFront = front, targetWidth = targetWidth, targetHeight = targetHeight)
    }

    fun rememberTexture(t: SurfaceTexture) { lastTexture = t }

    /** Làm mới góc xoay khi người dùng xoay điện thoại mà không khởi động lại camera. */
    fun refreshDisplayRotation(): Int {
        val id = currentCameraId ?: return displayRotationDegrees
        val ch = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()
            ?: return displayRotationDegrees
        val facing = ch.get(CameraCharacteristics.LENS_FACING)
        isFrontFacing = facing == CameraCharacteristics.LENS_FACING_FRONT
        displayRotationDegrees = computeRotationDegrees(ch, facing)
        return displayRotationDegrees
    }

    private fun chooseSize(sizes: Array<Size>, w: Int, h: Int): Size {
        val safeW = if (w > 0) w else 1280
        val safeH = if (h > 0) h else 720
        val targetLong = maxOf(safeW, safeH)
        val targetShort = minOf(safeW, safeH)
        val targetArea = targetLong.toLong() * targetShort.toLong()

        var best = sizes.first()
        var bestScore = Long.MAX_VALUE
        for (s in sizes) {
            if (s.width <= 0 || s.height <= 0) continue
            val sLong = maxOf(s.width, s.height)
            val sShort = minOf(s.width, s.height)
            val areaDiff = kotlin.math.abs(sLong.toLong() * sShort.toLong() - targetArea)
            val ratioPenalty = kotlin.math.abs((sLong.toFloat() / sShort) - (targetLong.toFloat() / targetShort)) * 200_000L
            val score = areaDiff + ratioPenalty.toLong()
            if (score < bestScore) {
                bestScore = score
                best = s
            }
        }
        return best
    }

    fun stop() {
        generation.incrementAndGet()
        val oldSession = session
        val oldDevice = device
        val oldSurface = surface
        val oldThread = thread
        session = null
        device = null
        surface = null
        thread = null
        handler = null
        currentCameraId = null
        isFrontFacing = false

        runCatching { oldSession?.stopRepeating() }
        runCatching { oldSession?.close() }
        runCatching { oldDevice?.close() }
        runCatching { oldSurface?.release() }
        runCatching {
            oldThread?.quitSafely()
            oldThread?.join(400)
        }
    }

    @Suppress("unused")
    private fun logFormat(f: Int) = ImageFormat.YUV_420_888 == f
}
