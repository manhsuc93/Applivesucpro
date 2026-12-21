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
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface

/**
 * Nguồn hình Camera2. Ưu tiên camera ngoài (UVC capture card) khi chọn nguồn HDMI —
 * trên các máy Android có driver UVC, thiết bị HDMI-USB xuất hiện như camera LENS_FACING_EXTERNAL.
 */
class Camera2Source(
    private val context: Context,
    private val onLog: (String) -> Unit = {},
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var surface: Surface? = null

    var currentCameraId: String? = null
        private set
    var isExternal = false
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

    fun start(
        texture: SurfaceTexture,
        preferExternal: Boolean,
        preferFront: Boolean,
        targetWidth: Int,
        targetHeight: Int,
    ): Boolean {
        if (!hasPermission()) {
            onLog("chưa có quyền camera")
            return false
        }
        stop()
        val id = pickCamera(preferExternal, preferFront)
        if (id == null) {
            onLog("không tìm thấy camera nào")
            return false
        }
        return try {
            val ch = manager.getCameraCharacteristics(id)
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            isExternal = facing == CameraCharacteristics.LENS_FACING_EXTERNAL
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) as StreamConfigurationMap
            val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1280, 720))
            val picked = chooseSize(sizes, targetWidth, targetHeight)
            texture.setDefaultBufferSize(picked.width, picked.height)
            val s = Surface(texture)
            surface = s

            val ht = HandlerThread("livecast-camera").also { it.start() }
            thread = ht
            val h = Handler(ht.looper)
            handler = h
            currentCameraId = id

            val stateCallback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(s)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }.build()
                        camera.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(sess: CameraCaptureSession) {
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
                    camera.close()
                    device = null
                    onLog("camera bị ngắt")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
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

    fun switchToNext(): Boolean {
        val ids = availableCameras()
        if (ids.size < 2) return false
        val idx = ids.indexOf(currentCameraId)
        val next = ids[(idx + 1) % ids.size]
        val ch = runCatching { manager.getCameraCharacteristics(next) }.getOrNull()
        val front = ch?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val ext = ch?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
        val tex = lastTexture ?: return false
        return start(tex, preferExternal = ext, preferFront = front, targetWidth = 1280, targetHeight = 720)
    }

    private var lastTexture: SurfaceTexture? = null

    fun rememberTexture(t: SurfaceTexture) { lastTexture = t }

    private fun chooseSize(sizes: Array<Size>, w: Int, h: Int): Size {
        val target = w.toLong() * h.toLong()
        var best = sizes.first()
        var bestDiff = Long.MAX_VALUE
        for (s in sizes) {
            // ưu tiên 16:9 gần độ phân giải mong muốn
            val aspectOkay = kotlin.math.abs(s.width.toFloat() / s.height - w.toFloat() / h) < 0.12f
            val diff = kotlin.math.abs(s.width.toLong() * s.height - target) + if (aspectOkay) 0 else Long.MAX_VALUE / 4
            if (diff < bestDiff) { bestDiff = diff; best = s }
        }
        return best
    }

    fun stop() {
        try { session?.stopRepeating() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        try { surface?.release() } catch (_: Exception) {}
        surface = null
        try { thread?.quitSafely() } catch (_: Exception) {}
        thread = null
        handler = null
        currentCameraId = null
    }

    @Suppress("unused")
    private fun logFormat(f: Int) = ImageFormat.YUV_420_888 == f
}
