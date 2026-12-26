import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:ui' show FontFeature;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../core/live_bridge.dart';
import '../core/live_types.dart' as live_types;
import 'overlay_sheet.dart';
import 'settings_page.dart';

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> with WidgetsBindingObserver {
  final LiveBridge _bridge = LiveBridge.instance;

  live_types.LiveConfig _config = live_types.LiveConfig();
  live_types.OverlayState _overlay = live_types.OverlayState();
  live_types.LiveStats _stats = live_types.LiveStats.empty;

  StreamSubscription<live_types.LiveStats>? _statsSub;
  bool _previewReady = false;
  bool _micOn = true;
  bool _editScore = false;
  bool _ingestViewOn = false;
  double _zoom = 1.0;
  bool _showZoomSlider = false;

  // Trạng thái kéo/zoom bàn tỉ số (theo toạ độ chuẩn hoá 0..1 của khung hình).
  double _gestureStartScale = 1;
  Offset? _gestureStartPos;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _bridge.listen();
    _statsSub = _bridge.stats.listen((s) {
      if (!mounted) return;
      setState(() {
        _stats = s;
        _ingestViewOn = s.ingestActive;
      });
    });
    WidgetsBinding.instance.addPostFrameCallback((_) => _boot());
  }

  Future<void> _boot() async {
    final granted = await _bridge.requestPermissions();
    await _loadConfig();
    if (!mounted) return;
    setState(() {
      _previewReady = true;
      _micOn = _config.audioEnabled;
    });
    await _bridge.applyOverlay(_overlay);
    if (granted) {
      await _bridge.setPreviewSource(_config.source);
      if (_ingestViewOn) {
        await _bridge.setIngestView(true, port: _config.rtmpInPort);
      }
    } else if (mounted) {
      _toast('Cần quyền camera và micro để bắt đầu');
    }
  }

  Future<void> _loadConfig() async {
    try {
      final raw = await _bridge.readConfig();
      if (raw == null || raw.isEmpty) return;
      final map = jsonDecode(raw) as Map<String, dynamic>;
      final cfg = map['config'];
      final ov = map['overlay'];
      if (cfg is Map<String, dynamic>) {
        final rawSource = cfg['source'] as String?;
        final savedIngest = cfg['ingestViewEnabled'] as bool? ?? (rawSource == 'rtmp');
        _config = live_types.LiveConfig(
          streamUrl: cfg['streamUrl'] as String? ?? '',
          videoBitrate: (cfg['videoBitrate'] as num?)?.toInt() ?? 2500000,
          audioBitrate: (cfg['audioBitrate'] as num?)?.toInt() ?? 128000,
          width: (cfg['width'] as num?)?.toInt() ?? 1280,
          height: (cfg['height'] as num?)?.toInt() ?? 720,
          fps: (cfg['fps'] as num?)?.toInt() ?? 30,
          orientation: cfg['orientation'] == 'landscape'
              ? live_types.VideoOrientation.landscape
              : live_types.VideoOrientation.portrait,
          audioEnabled: cfg['audioEnabled'] as bool? ?? true,
          autoReconnect: cfg['autoReconnect'] as bool? ?? true,
          recordLocal: cfg['recordLocal'] as bool? ?? false,
          source: live_types.InputSourceX.fromKey(rawSource),
          rtmpInPort: (cfg['rtmpInPort'] as num?)?.toInt() ?? 1935,
          ingestViewEnabled: savedIngest,
        );
        _ingestViewOn = savedIngest;
      }
      if (ov is Map<String, dynamic>) {
        _overlay = live_types.OverlayState.fromJson(ov);
      }
    } catch (_) {
      // file cấu hình hỏng -> dùng mặc định
    }
  }

  Future<void> _saveConfig() async {
    _config.ingestViewEnabled = _ingestViewOn;
    await _bridge.writeConfig(jsonEncode({
      'config': _config.toJson(),
      'overlay': _overlay.toJson(),
    }));
  }

  String _formatDuration(int totalSeconds) {
    final hours = totalSeconds ~/ 3600;
    final minutes = (totalSeconds % 3600) ~/ 60;
    final seconds = totalSeconds % 60;
    final mm = minutes.toString().padLeft(2, '0');
    final ss = seconds.toString().padLeft(2, '0');
    if (hours > 0) {
      final hh = hours.toString().padLeft(2, '0');
      return '$hh:$mm:$ss';
    }
    return '$mm:$ss';
  }

  @override
  void dispose() {
    _statsSub?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused && !_stats.streaming) {
      _bridge.stopPreview();
    } else if (state == AppLifecycleState.resumed) {
      _bridge.setPreviewSource(_config.source);
      if (_ingestViewOn) {
        _bridge.setIngestView(true, port: _config.rtmpInPort);
      }
    }
  }

  void _toast(String msg) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..clearSnackBars()
      ..showSnackBar(SnackBar(
        content: Text(msg),
        behavior: SnackBarBehavior.floating,
        duration: const Duration(seconds: 3),
      ));
  }

  Future<void> _toggleStream() async {
    if (_stats.streaming) {
      await _bridge.stopStream();
      setState(() {});
      return;
    }
    if (_config.streamUrl.trim().isEmpty) {
      _toast('Chưa có địa chỉ RTMP — mở ⚙ để nhập');
      await _openSettings();
      return;
    }
    if (_ingestViewOn && !_stats.serverRunning) {
      final ok = await _bridge.setIngestView(true, port: _config.rtmpInPort);
      if (!ok) {
        _toast('Không mở được cổng
