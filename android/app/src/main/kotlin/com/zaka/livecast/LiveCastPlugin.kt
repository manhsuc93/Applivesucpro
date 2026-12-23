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
    private val messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {

    private val methodChannel = MethodChannel(messenger, "com.zaka.livecast/core", StandardMethodCodec.INSTANCE)
    private val eventChannel = EventChannel(messenger, "com.zaka.livecast/state", StandardMethodCodec.INSTANCE)

    private var events: EventChannel.EventSink? = null
    private var pendingPermission: MethodChannel.Result? = null
    private var pendingPick: MethodChannel.Result? = null

    val engine: LiveEngine by lazy {
        LiveEngine(activity.applicationContext, { stats ->
            activity.runOnUiThread { events?.success(stats) }
        }, { msg -> android.util.Log.i("LiveCast", msg) })
    }

    fun attach() {
        methodChannel.setMethodCallHandler(this)
        eventChannel.setStreamHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "initialize" -> result.success(null)
            "requestPermissions" -> requestPermissions(result)
            "startPreview" -> {
                @Suppress("UNCHECKED_CAST")
                val source = (call.arguments as? Map<String, Any?>)?.get("source") as? String ?: "cam"
                val ok = engine.startPreview(source)
                result.success(ok)
            }
            "stopPreview" -> { engine.stopPreview(); result.success(null) }
            "switchCamera" -> result.success(engine.switchCamera())
            "applyOverlay" -> {
                @Suppress("UNCHECKED_CAST")
                val ov = (call.arguments as? Map<String, Any?>)?.get("overlay")
                val json = if (ov is Map<*, *>) com.zaka.livecast.overlay.JsonUtil.mapToJson(ov) else ov as? String
                if (json != null) engine.setOverlay(json)
                result.success(null)
            }
            "startStream" -> {
                @Suppress("UNCHECKED_CAST")
                val args = call.arguments as? Map<String, Any?> ?: emptyMap()
                result.success(engine.startStream(args))
            }
            "stopStream" -> { engine.stopStream(); result.success(null) }
            "startServer" -> {
                val port = (call.arguments as? Map<*, *>)?.get("port") as? Int ?: 1935
                engine.setPort(port)
                result.success(engine.startServer(port))
            }
            "stopServer" -> { engine.stopServer(); result.success(null) }
            "setMic" -> {
                val on = (call.arguments as? Map<*, *>)?.get("enabled") as? Boolean ?: true
                engine.setMic(on)
                result.success(null)
            }
            "startRecording" -> result.success(engine.startRecording())
            "stopRecording" -> { engine.stopRecording(); result.success(null) }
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
        if (hasPermissions()) { result.success(true); return }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) { result.success(true); return }
        pendingPermission = result
        activity.requestPermissions(
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
            REQ_PERMISSIONS
        )
    }

    private fun hasPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val cam = activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mic = activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return cam && mic
    }

    private fun pickMedia(call: MethodCall, result: MethodChannel.Result) {
        val type = (call.arguments as? Map<*, *>)?.get("type") as? String ?: "image"
        pendingPick = result
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            this.type = if (type == "video") "video/*" else "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        activity.startActivityForResult(Intent.createChooser(intent, "Chọn tệp"), REQ_PICK)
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
        val name = queryName(uri) ?: "picked_${System.currentTimeMillis()}"
        val out = File(activity.cacheDir, name.replace(" ", "_"))
        activity.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(out).use { output -> input.copyTo(output) }
        }
        out.absolutePath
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
        methodChannel.setMethodCallHandler(null)
        eventChannel.setStreamHandler(null)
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
        plugin.engine.attachPreview(holder.surface, surfaceView.width, surfaceView.height)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        plugin.engine.attachPreview(holder.surface, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        plugin.engine.detachPreview()
    }

    override fun dispose() {
        surfaceView.holder.removeCallback(this)
        plugin.engine.detachPreview()
    }
}
