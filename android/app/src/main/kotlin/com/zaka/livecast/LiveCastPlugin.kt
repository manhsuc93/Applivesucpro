package com.zaka.livecast

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View

import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.common.StandardMethodCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory

import com.zaka.livecast.engine.LiveEngine
import java.io.File
import java.io.FileOutputStream

class LiveCastPlugin(
    private val activity: Activity,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {

    private val methodChannel = MethodChannel(messenger, "com.zaka.livecast/core", StandardMethodCodec.INSTANCE)
    private val eventChannel = EventChannel(messenger, "com.zaka.livecast/state", StandardMethodCodec.INSTANCE)

    @Volatile private var events: EventChannel.EventSink? = null
    @Volatile private var isDisposed = false
    private var pendingPermission: MethodChannel.Result? = null
    private var pendingPick: MethodChannel.Result? = null

    val engine: LiveEngine by lazy {
        LiveEngine(
            activity.applicationContext,
            { stats ->
                if (isDisposed || activity.isFinishing || activity.isDestroyed) return@LiveEngine
                activity.runOnUiThread {
                    val sink = events ?: return@runOnUiThread
                    if (isDisposed) return@runOnUiThread
                    runCatching { sink.success(stats) }.onFailure {
                        android.util.Log.e("LiveCast", "events.success failed", it)
                    }
                }
            },
            { msg -> android.util.Log.i("LiveCast", msg) }
        )
    }

    fun attach() {
        isDisposed = false
        methodChannel.setMethodCallHandler(this)
        eventChannel.setStreamHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (isDisposed) {
            result.success(null)
            return
        }
        when (call.method) {
            "initialize" -> result.success(null)
            "requestPermissions" -> requestPermissions(result)
            "startPreview" -> {
                @Suppress("UNCHECKED_CAST")
                val source = (call.arguments as? Map<String, Any?>)?.get("source") as? String ?: "cam"
                val ok = runCatching { engine.startPreview(source) }.getOrElse {
                    android.util.Log.e("LiveCast", "startPreview error", it)
                    false
                }
                result.success(ok)
            }
            "setPreviewSource" -> {
                @Suppress("UNCHECKED_CAST")
                val source = (call.arguments as? Map<String, Any?>)?.get("source") as? String ?: "cam"
                val ok = runCatching { engine.setPreviewSource(source) }.getOrElse {
                    android.util.Log.e("LiveCast", "setPreviewSource error", it)
                    false
                }
                result.success(ok)
            }
            "setZoom" -> {
                val zoom = ((call.arguments as? Map<*, *>)?.get("zoom") as? Number)?.toFloat() ?: 1.0f
                val ok = runCatching { engine.setZoom(zoom) }.getOrElse {
                    android.util.Log.e("LiveCast", "setZoom error", it)
                    false
                }
                result.success(ok)
            }
            "setIngestView" -> {
                val args = call.arguments as? Map<*, *>
                val enabled = args?.get("enabled") as? Boolean ?: false
                val port = (args?.get("port") as? Number)?.toInt() ?: 1935
                val ok = runCatching {
                    engine.setPort(port)
                    engine.setIngestViewEnabled(enabled, port)
                }.getOrElse {
                    android.util.Log.e("LiveCast", "setIngestView error", it)
                    false
                }
                result.success(ok)
            }
            "stopPreview" -> {
                runCatching { engine.stopPreview() }
                result.success(null)
            }
            "switchCamera" -> {
                val ok = runCatching { engine.switchCamera() }.getOrDefault(false)
                result.success(ok)
            }
            "applyOverlay" -> {
                @Suppress("UNCHECKED_CAST")
                val ov = (call.arguments as? Map<String, Any?>)?.get("overlay")
                val json = when (ov) {
                    is Map<*, *> -> com.zaka.livecast.overlay.JsonUtil.mapToJson(ov)
                    is String -> ov
                    else -> null
                }
                if (json != null) {
                    runCatching { engine.setOverlay(json) }.onFailure {
                        android.util.Log.e("LiveCast", "applyOverlay error", it)
                    }
                }
                result.success(null)
            }
            "startClock" -> {
                runCatching { engine.startClock() }
                result.success(null)
            }
            "pauseClock" -> {
                runCatching { engine.pauseClock() }
                result.success(null)
            }
            "resetClock" -> {
                runCatching { engine.resetClock() }
                result.success(null)
            }
            "startStream" -> {
                @Suppress("UNCHECKED_CAST")
                val args = call.arguments as? Map<String, Any?> ?: emptyMap()
                val ok = runCatching { engine.startStream(args) }.getOrElse {
                    android.util.Log.e("LiveCast", "startStream error", it)
                    false
                }
                result.success(ok)
            }
            "stopStream" -> {
                runCatching { engine.stopStream() }
                result.success(null)
            }
            "startServer" -> {
                val port = (call.arguments as? Map<*, *>)?.get("port") as? Int ?: 1935
                val ok = runCatching {
                    engine.setPort(port)
                    engine.startServer(port)
                }.getOrElse {
                    android.util.Log.e("LiveCast", "startServer error", it)
                    false
                }
                result.success(ok)
            }
            "stopServer" -> {
                runCatching { engine.stopServer() }
                result.success(null)
            }
            "setMic" -> {
                val on = (call.arguments as? Map<*, *>)?.get("enabled") as? Boolean ?: true
                runCatching { engine.setMic(on) }
                result.success(null)
            }
            "startRecording" -> {
                val ok = runCatching { engine.startRecording() }.getOrDefault(false)
                result.success(ok)
            }
            "stopRecording" -> {
                runCatching { engine.stopRecording() }
                result.success(null)
            }
            "pickMedia" -> pickMedia(call, result)
            "appFilesPath" -> result.success(activity.filesDir.absolutePath)
            "readConfig" -> result.success(readConfigFile())
            "writeConfig" -> {
                val json = (call.arguments as? Map<*, *>)?.get("json") as? String
                if (json != null) runCatching {
                    File(activity.filesDir, "livecast_config.json").writeText(json)
                }
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    private fun readConfigFile(): String? = runCatching {
        val f = File(activity.filesDir, "livecast_config.json")
        if (f.exists()) f.readText() else null
    }.getOrNull()

    private fun requestPermissions(result: MethodChannel.Result) {
        if (hasPermissions()) {
            result.success(true)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            result.success(true)
            return
        }
        if (pendingPermission != null) {
            result.success(false)
            return
        }
        pendingPermission = result
        runCatching {
            activity.requestPermissions(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                REQ_PERMISSIONS
            )
        }.onFailure {
            pendingPermission?.success(false)
            pendingPermission = null
        }
    }

    private fun hasPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val cam = activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mic = activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return cam && mic
    }

    private fun pickMedia(call: MethodCall, result: MethodChannel.Result) {
        if (pendingPick != null) {
            result.success(null)
            return
        }
        val type = (call.arguments as? Map<*, *>)?.get("type") as? String ?: "image"
        pendingPick = result
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            this.type = if (type == "video") "video/*" else "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        runCatching {
            activity.startActivityForResult(Intent.createChooser(intent, "Chọn tệp"), REQ_PICK)
        }.onFailure {
            pendingPick?.success(null)
            pendingPick = null
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_PICK) return false
        val result = pendingPick
        pendingPick = null
        if (resultCode != Activity.RESULT_OK || data?.data == null) {
            result?.success(null)
            return true
        }
        val uri = data.data!!
        val path = copyToCache(uri)
        android.util.Log.i("LiveCast", "picked media -> $path")
        result?.success(path)
        return true
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray): Boolean {
        if (requestCode != REQ_PERMISSIONS) return false
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        pendingPermission?.success(granted)
        pendingPermission = null
        return true
    }

    private fun copyToCache(uri: Uri): String? = runCatching {
        val rawName = queryName(uri) ?: "picked_${System.currentTimeMillis()}"
        val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val out = File(activity.cacheDir, safeName)
        activity.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(out).use { output -> input.copyTo(output) }
        }
        if (out.exists() && out.length() > 0L) out.absolutePath else null
    }.getOrNull()

    private fun queryName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()

    override fun onListen(arguments: Any?, eventSink: EventChannel.EventSink?) {
        events = eventSink
    }

    override fun onCancel(arguments: Any?) {
        events = null
    }

    fun dispose() {
        isDisposed = true
        events = null
        pendingPermission = null
        pendingPick = null
        methodChannel.setMethodCallHandler(null)
        eventChannel.setStreamHandler(null)
        runCatching { engine.release() }
    }

    companion object {
        const val REQ_PERMISSIONS = 4711
        const val REQ_PICK = 4712
    }
}

class LiveCastViewFactory(
    private val messenger: BinaryMessenger,
    private val plugin: LiveCastPlugin,
) : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView =
        LiveCastView(context, plugin)
}

class LiveCastView(
    context: Context,
    private val plugin: LiveCastPlugin,
) : PlatformView, SurfaceHolder.Callback {

    private val surfaceView = SurfaceView(context).apply {
        holder.addCallback(this@LiveCastView)
        setZOrderMediaOverlay(false)
    }

    override fun getView(): View = surfaceView

    override fun surfaceCreated(holder: SurfaceHolder) {
        val s = holder.surface
        if (s != null && s.isValid) {
            runCatching {
                plugin.engine.attachPreview(s, surfaceView.width, surfaceView.height)
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val s = holder.surface
        if (s != null && s.isValid) {
            runCatching {
                plugin.engine.attachPreview(s, width, height)
            }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        runCatching { plugin.engine.detachPreview() }
    }

    override fun dispose() {
        surfaceView.holder.removeCallback(this)
        runCatching { plugin.engine.detachPreview() }
    }
}
