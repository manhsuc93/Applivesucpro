package com.zaka.livecast

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        if (flutterEngine.plugins.get(LiveCastPlugin::class.java) == null) {
            flutterEngine.plugins.add(LiveCastPlugin())
        }
    }
}
