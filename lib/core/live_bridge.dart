import 'dart:async';

import 'package:flutter/services.dart';

import 'live_types.dart';

/// Cầu nối duy nhất giữa UI Flutter và phần lõi native (Camera2 / AVCapture,
/// GL compose, MediaCodec encode, RTMP out, RTMP server in).
class LiveBridge {
  LiveBridge._();

  static final LiveBridge instance = LiveBridge._();

  static const MethodChannel _ch = MethodChannel('com.zaka.livecast/core');
  static const EventChannel _events = EventChannel('com.zaka.livecast/state');

  StreamSubscription<dynamic>? _sub;
  final StreamController<LiveStats> _statsCtrl = StreamController<LiveStats>.broadcast();
  LiveStats _last = LiveStats.empty;

  Stream<LiveStats> get stats => _statsCtrl.stream;
  LiveStats get lastStats => _last;

  void listen() {
    if (_sub != null) return;
    _sub = _events.receiveBroadcastStream().listen(
      (dynamic event) {
        if (event is Map) {
          _last = LiveStats.fromMap(event);
          if (!_statsCtrl.isClosed) _statsCtrl.add(_last);
        }
      },
      onError: (Object _) {
        // Kênh sự kiện chưa sẵn sàng (native chưa init) — bỏ qua, không làm sập UI.
      },
      onDone: () {
        _sub = null;
      },
    );
  }

  Future<void> dispose() async {
    await _sub?.cancel();
    _sub = null;
    if (!_statsCtrl.isClosed) await _statsCtrl.close();
  }

  Future<dynamic> _invoke(String method, [Map<String, dynamic>? args]) async {
    try {
      return await _ch.invokeMethod<dynamic>(method, args);
    } on MissingPluginException {
      return null;
    } on PlatformException {
      return null;
    }
  }

  Future<void> initialize(int textureId) async {
    await _invoke('initialize', {'previewId': textureId});
  }

  /// Chỉ dùng cho nút chuyển nguồn trên preview: cam <-> hdmi (không nhận rtmp).
  Future<bool> setPreviewSource(InputSource source) async {
    final key = source == InputSource.hdmi ? 'hdmi' : 'cam';
    final r = await _invoke('setPreviewSource', {'source': key});
    return r is bool ? r : false;
  }

  /// Điều khiển hiển thị luồng RTMP ingest từ máy khác (dành cho nút trong overlay).
  Future<bool> setIngestView(bool enabled, {int port = 1935}) async {
    final r = await _invoke('setIngestView', {
      'enabled': enabled,
      'port': port,
    });
    return r is bool ? r : false;
  }

  Future<void> startPreview(InputSource source) async {
    final key = source == InputSource.hdmi ? 'hdmi' : 'cam';
    await _invoke('startPreview', {'source': key});
  }

  Future<void> stopPreview() async {
    await _invoke('stopPreview');
  }

  Future<void> switchCamera() async {
    await _invoke('switchCamera');
  }

  Future<bool> setZoom(double zoom) async {
    final r = await _invoke('setZoom', {'zoom': zoom});
    return r is bool ? r : false;
  }

  Future<void> applyOverlay(OverlayState overlay) async {
    await _invoke('applyOverlay', {'overlay': overlay.toJson()});
  }

  Future<bool> startStream(LiveConfig config) async {
    final r = await _invoke('startStream', config.toJson());
    return r is bool ? r : false;
  }

  Future<void> stopStream() async {
    await _invoke('stopStream');
  }

  Future<bool> startServer(int port) async {
    final r = await _invoke('startServer', {'port': port});
    return r is bool ? r : false;
  }

  Future<void> stopServer() async {
    await _invoke('stopServer');
  }

  Future<void> setMic(bool enabled) async {
    await _invoke('setMic', {'enabled': enabled});
  }

  Future<bool> startRecording() async {
    final r = await _invoke('startRecording');
    return r is bool ? r : false;
  }

  Future<void> stopRecording() async {
    await _invoke('stopRecording');
  }

  Future<bool> requestPermissions() async {
    final r = await _invoke('requestPermissions');
    return r is bool ? r : false;
  }

  Future<String?> pickMedia(String type) async {
    final r = await _invoke('pickMedia', {'type': type});
    return r is String && r.isNotEmpty ? r : null;
  }

  Future<String> appFilesPath() async {
    final r = await _invoke('appFilesPath');
    return r is String ? r : '';
  }

  Future<String?> readConfig() async {
    final r = await _invoke('readConfig');
    return r is String ? r : null;
  }

  Future<void> writeConfig(String json) async {
    await _invoke('writeConfig', {'json': json});
  }
}
