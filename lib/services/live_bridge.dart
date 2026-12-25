import 'dart:async';
import 'package:flutter/services.dart';

class LiveBridge {
  static const _channel = MethodChannel('com.zaka.livecast/core');
  static const _events = EventChannel('com.zaka.livecast/state');

  Stream>? _stream;

  Stream> events() {
    _stream ??= _events.receiveBroadcastStream().map((event) {
      if (event is Map) {
        return event.map((k, v) => MapEntry(k.toString(), v));
      }
      return <String, dynamic>{};
    });
    return _stream!;
  }

  Future<dynamic> _invoke(String method, [Map<String, dynamic>? args]) async {
    try {
      return await _channel.invokeMethod(method, args);
    } on PlatformException {
      return null;
    }
  }

  Future<bool> attachPreview(int surfaceId, int width, int height) async {
    final r = await _invoke('attachPreview', {
      'surfaceId': surfaceId,
      'width': width,
      'height': height,
    });
    return r is bool ? r : false;
  }

  Future<void> detachPreview() => _invoke('detachPreview');

  Future<bool> setPreviewSource(String source) async {
    final normalized = source == 'hdmi' ? 'hdmi' : 'cam';
    final r = await _invoke('setPreviewSource', {'source': normalized});
    return r is bool ? r : false;
  }

  Future<bool> setIngestView(bool enabled, {int port = 1935}) async {
    final r = await _invoke('setIngestView', {
      'enabled': enabled,
      'port': port,
    });
    return r is bool ? r : false;
  }

  Future<bool> startPreview(String source) async {
    final normalized = source == 'hdmi' ? 'hdmi' : 'cam';
    final r = await _invoke('startPreview', {'source': normalized});
    return r is bool ? r : false;
  }

  Future<void> stopPreview() => _invoke('stopPreview');

  Future<bool> switchCamera() async {
    final r = await _invoke('switchCamera');
    return r is bool ? r : false;
  }

  Future<bool> setZoom(double zoom) async {
    final r = await _invoke('setZoom', {'zoom': zoom});
    return r is bool ? r : false;
  }

  Future<bool> startServer(int port) async {
    final r = await _invoke('startServer', {'port': port});
    return r is bool ? r : false;
  }

  Future<void> stopServer() => _invoke('stopServer');

  Future<bool> startStream(Map<String, dynamic> config) async {
    final r = await _invoke('startStream', config);
    return r is bool ? r : false;
  }

  Future<void> stopStream() => _invoke('stopStream');

  Future<void> setMic(bool enabled) => _invoke('setMic', {'enabled': enabled});

  Future<void> setOverlay(String json) => _invoke('setOverlay', {'json': json});

  Future<void> setPort(int port) => _invoke('setPort', {'port': port});

  Future<void> startService() => _invoke('startService');

  Future<void> stopService() => _invoke('stopService');
}
