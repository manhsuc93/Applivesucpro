package com.zaka.livecast.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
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
    private val onExternalDisconnected: (() -> Unit)? = null,
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val generation = AtomicInteger(0)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var surface: Surface? = null
    private var lastTexture: SurfaceTexture? = null
    private var currentCharacteristics: CameraCharacteristics? = null
    private var currentFpsRange: Range<Int>? = null

    @Volatile
    private var currentZoomRatio: Float = 1.0f

    @Volatile
    private var externalDisconnectedFired = false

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

    private fun pickCamera(
        preferExternal: Boolean,
        preferFront: Boolean,
        allowFallback: Boolean = true,
    ): String? {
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
        if (preferExternal) {
            return external ?: if (allowFallback) (back ?: front ?: ids.first()) else null
        }
        return when {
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

    private fun applyZoomToRequest(
        builder: CaptureRequest.Builder,
        ch: CameraCharacteristics,
        zoom: Float,
        external: Boolean,
    ) {
        if (external) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val clamped = if (range != null) zoom.coerceIn(range.lower, range.upper) else zoom.coerceAtLeast(1.0f)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
        } else {
            val activeRect = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val maxZoom = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
            val ratio = zoom.coerceIn(1.0f, maxOf(1.0f, maxZoom))
            val cropW = (activeRect.width() / ratio).toInt().coerceAtLeast(1)
            val cropH = (activeRect.height() / ratio).toInt().coerceAtLeast(1)
            val left = (activeRect.width() - cropW) / 2
            val top = (activeRect.height() - cropH) / 2
            builder.set(
                CaptureRequest.SCALER_CROP_REGION,
                Rect(left, top, left + cropW, top + cropH),
            )
        }
    }

    fun setZoom(zoom: Float): Boolean {
        if (isExternal) return false
        val target = zoom.coerceIn(1.0f, 5.0f)
        currentZoomRatio = target
        val cam = device ?: return false
        val sess = session ?: return false
        val s = surface ?: return false
        val h = handler ?: return false
        val ch = currentCharacteristics ?: return false
        if (!s.isValid) return false
        return try {
            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(s)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                currentFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                applyZoomToRequest(this, ch, target, external = false)
            }.build()
            sess.setRepeatingRequest(req, null, h)
            true
        } catch (e: Exception) {
            onLog("zoom lỗi: ${e.message ?: ""}")
            false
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
        val id = pickCamera(
            preferExternal = preferExternal,
            preferFront = preferFront,
            allowFallback = !preferExternal,
        )
        if (id == null) {
            onLog(if (preferExternal) "không tìm thấy thiết bị HDMI/UVC" else "không tìm thấy camera nào")
            return false
        }
        stop()
        val myGen = generation.incrementAndGet()
        externalDisconnectedFired = false
        return try {
            val ch = manager.getCameraCharacteristics(id)
            currentCharacteristics = ch
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            val external = facing == CameraCharacteristics.LENS_FACING_EXTERNAL
            isExternal = external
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
            val fpsRange = if (external) null else pickFpsRange(ch, targetFps)
            currentFpsRange = fpsRange
            val initialZoom = if (external) 1.0f else currentZoomRatio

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
                            if (!external) {
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            if (fpsRange != null) {
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                            }
                            applyZoomToRequest(this, ch, initialZoom, external = external)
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
                                    onLog(if (external) "đã mở nguồn HDMI/UVC ($id)" else "đã mở camera $id")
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
                    val shouldFallback = external && generation.get() == myGen && !externalDisconnectedFired
                    if (generation.get() == myGen) {
                        device = null
                        session = null
                        currentCameraId = null
                        isExternal = false
                        isFrontFacing = false
                    }
                    onLog("camera bị ngắt")
                    if (shouldFallback) {
                        externalDisconnectedFired = true
                        onExternalDisconnected?.invoke()
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    val shouldFallback = external && generation.get() == myGen && !externalDisconnectedFired
                    if (generation.get() == myGen) {
                        device = null
                        session = null
                        currentCameraId = null
                        isExternal = false
                        isFrontFacing = false
                    }
                    onLog("camera lỗi $error")
                    if (shouldFallback) {
                        externalDisconnectedFired = true
                        onExternalDisconnected?.invoke()
                    }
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
        currentZoomRatio = 1.0f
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
        externalDisconnectedFired = true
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
        currentCharacteristics = null
        currentFpsRange = null
        currentZoomRatio = 1.0f
        currentCameraId = null
        isExternal = false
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
