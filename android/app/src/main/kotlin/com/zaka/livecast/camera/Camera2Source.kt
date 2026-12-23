package com.zaka.livecast.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface

class Camera2Source(
    context: Context,
    private val onLog: (String) -> Unit,
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var currentCameraId: String? = null
    private var lastTexture: SurfaceTexture? = null
    private var lastPreferExternal = false
    private var lastPreferFront = false
    private var lastW = 1280
    private var lastH = 720
    private var currentZoom = 1.0f

    fun rememberTexture(texture: SurfaceTexture) { lastTexture = texture }

    fun hasExternalCamera(): Boolean {
        return runCatching {
            manager.cameraIdList.any { id ->
                val ch = manager.getCameraCharacteristics(id)
                val facing = ch.get(CameraCharacteristics.LENS_FACING)
                facing == CameraCharacteristics.LENS_FACING_EXTERNAL || isLikelyExternalId(id, ch)
            }
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun start(
        texture: SurfaceTexture,
        preferExternal: Boolean = false,
        preferFront: Boolean = false,
        targetWidth: Int = 1280,
        targetHeight: Int = 720,
    ): Boolean {
        stop()
        lastTexture = texture
        lastPreferExternal = preferExternal
        lastPreferFront = preferFront
        lastW = targetWidth
        lastH = targetHeight

        val id = if (preferExternal) {
            pickExternalCameraId() ?: run {
                onLog("HDMI/UVC: không tìm thấy camera ngoài qua Camera2 (cần USB/UVC)")
                return false
            }
        } else {
            pickInternalCameraId(preferFront) ?: run {
                onLog("không tìm thấy camera trong máy")
                return false
            }
        }

        currentCameraId = id
        val ht = HandlerThread("livecast-cam").also { it.start() }
        thread = ht
        handler = Handler(ht.looper)

        val size = chooseSize(id, targetWidth, targetHeight)
        texture.setDefaultBufferSize(size.width, size.height)
        val surf = Surface(texture)
        surface = surf

        return try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    device = cam
                    createSession(cam, surf)
                }
                override fun onDisconnected(cam: CameraDevice) {
                    cam.close()
                    device = null
                }
                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close()
                    device = null
                    onLog("camera lỗi: $error")
                }
            }, handler)
            true
        } catch (e: Exception) {
            onLog("mở camera lỗi: ${e.message ?: ""}")
            false
        }
    }

    fun setZoom(ratio: Float): Boolean {
        val camId = currentCameraId ?: return false
        val dev = device ?: return false
        val sess = session ?: return false
        val h = handler ?: return false
        val surf = surface ?: return false
        val ch = runCatching { manager.getCameraCharacteristics(camId) }.getOrNull() ?: return false

        return try {
            val reqBuilder = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surf)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val range = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                val clamped = if (range != null) ratio.coerceIn(range.lower, range.upper) else ratio.coerceIn(1f, 8f)
                reqBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
                currentZoom = clamped
            } else {
                val rect = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return false
                val z = ratio.coerceIn(1f, 6f)
                val cropW = (rect.width() / z).toInt()
                val cropH = (rect.height() / z).toInt()
                val cropX = (rect.width() - cropW) / 2
                val cropY = (rect.height() - cropH) / 2
                reqBuilder.set(CaptureRequest.SCALER_CROP_REGION, Rect(cropX, cropY, cropX + cropW, cropY + cropH))
                currentZoom = z
            }
            sess.setRepeatingRequest(reqBuilder.build(), null, h)
            true
        } catch (e: Exception) {
            onLog("setZoom lỗi: ${e.message ?: ""}")
            false
        }
    }

    fun switchToNext(targetWidth: Int = lastW, targetHeight: Int = lastH): Boolean {
        val tex = lastTexture ?: return false
        if (lastPreferExternal) {
            onLog("đang dùng nguồn HDMI/UVC, không đổi sang camera máy")
            return false
        }
        val nextFront = !lastPreferFront
        return start(tex, preferExternal = false, preferFront = nextFront, targetWidth = targetWidth, targetHeight = targetHeight)
    }

    private fun createSession(cam: CameraDevice, surf: Surface) {
        val h = handler ?: return
        try {
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(surf), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(sess: CameraCaptureSession) {
                    session = sess
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(surf)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    }
                    sess.setRepeatingRequest(req.build(), null, h)
                    if (currentZoom > 1.01f) {
                        setZoom(currentZoom)
                    }
                }
                override fun onConfigureFailed(sess: CameraCaptureSession) {
                    onLog("cấu hình camera session thất bại")
                }
            }, h)
        } catch (e: Exception) {
            onLog("tạo session lỗi: ${e.message ?: ""}")
        }
    }

    private fun pickExternalCameraId(): String? {
        val ids = manager.cameraIdList
        return ids.firstOrNull { id ->
            val ch = manager.getCameraCharacteristics(id)
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            facing == CameraCharacteristics.LENS_FACING_EXTERNAL || isLikelyExternalId(id, ch)
        }
    }

    private fun pickInternalCameraId(preferFront: Boolean): String? {
        val ids = manager.cameraIdList.filter { id ->
            val ch = manager.getCameraCharacteristics(id)
            val facing = ch.get(CameraCharacteristics.LENS_FACING)
            facing != CameraCharacteristics.LENS_FACING_EXTERNAL && !isLikelyExternalId(id, ch)
        }
        val targetFacing = if (preferFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
        }?.let { return it }
        return ids.firstOrNull()
    }

    private fun isLikelyExternalId(id: String, ch: CameraCharacteristics): Boolean {
        val level = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        return id.startsWith("usb", ignoreCase = true) ||
            id.contains("uvc", ignoreCase = true) ||
            id.contains("ext", ignoreCase = true) ||
            (level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL)
    }

    private fun chooseSize(id: String, targetW: Int, targetH: Int): Size {
        val ch = manager.getCameraCharacteristics(id)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: return Size(targetW, targetH)
        val wantW = maxOf(targetW, targetH)
        val wantH = minOf(targetW, targetH)
        return sizes.minByOrNull { s ->
            val dw = kotlin.math.abs(s.width - wantW)
            val dh = kotlin.math.abs(s.height - wantH)
            dw + dh
        } ?: Size(wantW, wantH)
    }

    fun stop() {
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        runCatching { surface?.release() }
        surface = null
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
    }
}
