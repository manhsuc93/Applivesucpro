package com.zaka.livecast

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.zaka.livecast.engine.LiveEngine
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry

class LiveCastPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var appContext: Context
    private lateinit var channel: MethodChannel
    private var eventChannel: EventChannel? = null
    private var eventSink: EventChannel.EventSink? = null
    private var textures: TextureRegistry? = null
    private var engine: LiveEngine? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        textures = binding.textureRegistry
        channel = MethodChannel(binding.binaryMessenger, "livecast/control")
        channel.setMethodCallHandler(this)
        eventChannel = EventChannel(binding.binaryMessenger, "livecast/events")
        eventChannel?.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) { eventSink = events }
            override fun onCancel(arguments: Any?) { eventSink = null }
        })
        engine = LiveEngine(
            appContext,
            onStats = { map -> emitEvent(map) },
            onLog = { msg -> emitEvent(mapOf("type" to "log", "message" to msg)) }
        )
    }

    private fun emitEvent(map: Map<String, Any?>) {
        mainHandler.post { eventSink?.success(map) }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val eng = engine ?: run { result.error("NO_ENGINE", null, null); return }
        when (call.method) {
            "attachPreview" -> {
                val surfaceId = (call.argument<Number>("surfaceId")?.toLong() ?: -1L)
                val w = call.argument<Int>("width") ?: 720
                val h = call.argument<Int>("height") ?: 1280
                val entry = textures?.textureEntries?.firstOrNull { it.id() == surfaceId }
                val surface = if (entry is TextureRegistry.SurfaceProducer) entry.surface else null
                if (surface != null) {
                    eng.attachPreview(surface, w, h)
                    result.success(true)
                } else {
                    result.success(false)
                }
            }
            "detachPreview" -> { eng.detachPreview(); result.success(true) }
            "startPreview" -> {
                val src = call.argument<String>("source") ?: "cam"
                result.success(eng.startPreview(src))
            }
            "stopPreview" -> { eng.stopPreview(); result.success(true) }
            "switchCamera" -> result.success(eng.switchCamera())
            "setZoom" -> {
                val zoom = (call.argument<Number>("zoom")?.toFloat() ?: 1.0f)
                result.success(eng.setZoom(zoom))
            }
            "startServer" -> {
                val port = call.argument<Int>("port") ?: 1935
                result.success(eng.startServer(port))
            }
            "stopServer" -> { eng.stopServer(); result.success(true) }
            "startStream" -> {
                @Suppress("UNCHECKED_CAST")
                val map = (call.arguments as? Map<String, *>) ?: emptyMap<String, Any?>()
                result.success(eng.startStream(map))
            }
            "stopStream" -> { eng.stopStream(); result.success(true) }
            "setMic" -> {
                val on = call.argument<Boolean>("enabled") ?: true
                eng.setMic(on)
                result.success(true)
            }
            "setOverlay" -> {
                val json = call.argument<String>("json") ?: "{}"
                eng.setOverlay(json)
                result.success(true)
            }
            "setPort" -> {
                val port = call.argument<Int>("port") ?: 1935
                eng.setPort(port)
                result.success(true)
            }
            "startService" -> {
                val intent = Intent(appContext, LiveCastService::class.java)
                appContext.startForegroundService(intent)
                result.success(true)
            }
            "stopService" -> {
                appContext.stopService(Intent(appContext, LiveCastService::class.java))
                result.success(true)
            }
            else -> result.notImplemented()
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        eventChannel?.setStreamHandler(null)
        engine?.release()
        engine = null
    }
}
