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
  static const MethodChannel _engineChannel =
      MethodChannel('com.zaka.livecast/core');

  final LiveBridge _bridge = LiveBridge.instance;

  live_types.LiveConfig _config = live_types.LiveConfig();
  live_types.OverlayState _overlay = live_types.OverlayState();
  live_types.LiveStats _stats = live_types.LiveStats.empty;

  StreamSubscription<live_types.LiveStats>? _statsSub;
  Timer? _clockUiTimer;
  bool _previewReady = false;
  bool _micOn = true;
  bool _editScore = false;
  bool _ingestViewOn = false;
  double _zoom = 1.0;
  bool _showZoomSlider = false;

  // Đồng hồ bấm giờ đơn giản đi kèm bảng tỉ số.
  bool _clockRunning = false;
  int _clockSeconds = 0;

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
        final savedIngest =
            cfg['ingestViewEnabled'] as bool? ?? (rawSource == 'rtmp');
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

  String _formatClock(int totalSeconds) {
    final mm = (totalSeconds ~/ 60).toString().padLeft(2, '0');
    final ss = (totalSeconds % 60).toString().padLeft(2, '0');
    return '$mm:$ss';
  }

  void _syncClockTimer() {
    _clockUiTimer?.cancel();
    if (!_clockRunning) return;
    _clockUiTimer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (!mounted || !_clockRunning) return;
      setState(() => _clockSeconds++);
    });
  }

  Future<void> _toggleClock() async {
    final nextRunning = !_clockRunning;
    setState(() => _clockRunning = nextRunning);
    _syncClockTimer();
    try {
      await _engineChannel
          .invokeMethod(nextRunning ? 'startClock' : 'pauseClock');
    } on MissingPluginException {
      await _bridge.applyOverlay(_overlay);
    } catch (_) {}
  }

  Future<void> _resetClock() async {
    _clockUiTimer?.cancel();
    setState(() {
      _clockRunning = false;
      _clockSeconds = 0;
    });
    try {
      await _engineChannel.invokeMethod('resetClock');
    } on MissingPluginException {
      await _bridge.applyOverlay(_overlay);
    } catch (_) {}
  }

  @override
  void dispose() {
    _clockUiTimer?.cancel();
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
      if (mounted) setState(() {});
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
        _toast('Không mở được cổng ${_config.rtmpInPort} để nhận luồng');
        return;
      }
    }
    await _bridge.applyOverlay(_overlay);
    final ok = await _bridge.startStream(_config);
    if (!mounted) return;
    setState(() {});
    if (!ok) {
      _toast('Không kết nối được máy chủ RTMP — kiểm tra lại địa chỉ / mạng');
    }
  }

  Future<void> _openSettings() async {
    final updated = await Navigator.of(context).push<live_types.LiveConfig>(
      MaterialPageRoute(builder: (_) => SettingsPage(config: _config)),
    );
    if (updated != null) {
      final sourceChanged = updated.source != _config.source;
      setState(() {
        _config = live_types.LiveConfig(
          streamUrl: updated.streamUrl,
          videoBitrate: updated.videoBitrate,
          audioBitrate: updated.audioBitrate,
          width: updated.width,
          height: updated.height,
          fps: updated.fps,
          orientation: updated.orientation,
          audioEnabled: updated.audioEnabled,
          autoReconnect: updated.autoReconnect,
          recordLocal: updated.recordLocal,
          source: live_types.InputSourceX.fromKey(updated.source.key),
          rtmpInPort: updated.rtmpInPort,
          ingestViewEnabled: _ingestViewOn,
        );
      });
      await _saveConfig();
      if (sourceChanged) {
        if (_stats.streaming) await _bridge.stopStream();
        if (!mounted) return;
        setState(() {
          _zoom = 1.0;
          _showZoomSlider = false;
        });
        await _bridge.setPreviewSource(_config.source);
      }
    } else {
      await _refreshServerState();
    }
  }

  Future<void> _refreshServerState() async {
    if (mounted) setState(() {});
  }

  Future<void> _toggleIngestView(bool enabled) async {
    final ok = await _bridge.setIngestView(enabled, port: _config.rtmpInPort);
    if (!mounted) return;
    if (ok) {
      setState(() => _ingestViewOn = enabled);
      await _saveConfig();
      _toast(enabled
          ? 'Đang nhận luồng tại rtmp://<IP-máy-này>:${_config.rtmpInPort}/live'
          : 'Đã tắt hiển thị luồng RTMP ingest');
    } else {
      _toast('Không mở được cổng ${_config.rtmpInPort} để nhận luồng');
    }
  }

  Future<void> _openOverlaySheet() async {
    setState(() => _editScore = true);
    final updated = await showModalBottomSheet<live_types.OverlayState>(
      context: context,
      isScrollControlled: true,
      backgroundColor: Colors.transparent,
      builder: (_) => OverlaySheet(
        overlay: _overlay,
        ingestEnabled: _ingestViewOn,
        ingestPort: _config.rtmpInPort,
        serverClients: _stats.serverClients,
        onToggleIngest: _toggleIngestView,
      ),
    );
    if (updated != null && mounted) {
      setState(() => _overlay = updated);
      await _bridge.applyOverlay(_overlay);
      await _saveConfig();
    }
  }

  Future<void> _applyZoom(double value) async {
    final clamped = value.clamp(1.0, 5.0);
    setState(() => _zoom = clamped);
    await _bridge.setZoom(clamped);
  }

  @override
  Widget build(BuildContext context) {
    final live = _stats.streaming;
    final isLandscape =
        MediaQuery.of(context).orientation == Orientation.landscape;
    return Scaffold(
      backgroundColor: Colors.black,
      body: Stack(
        children: [
          Positioned.fill(child: _preview()),
          Positioned.fill(child: _scoreGestureLayer()),
          SafeArea(
            minimum: EdgeInsets.symmetric(
              horizontal: isLandscape ? 14 : 10,
              vertical: isLandscape ? 6 : 8,
            ),
            child: Column(
              children: [
                _topBar(live, compact: isLandscape),
                const Spacer(),
                if (_overlay.scoreVisible)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 8),
                    child: _clockControlBar(compact: isLandscape),
                  ),
                if (_showZoomSlider &&
                    _config.source == live_types.InputSource.cam)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 8),
                    child: _zoomSliderBar(compact: isLandscape),
                  ),
                _bottomBar(live, compact: isLandscape),
              ],
            ),
          ),
          if (_stats.error != null && _stats.error!.isNotEmpty)
            Positioned(
              left: 12,
              right: 12,
              top: isLandscape ? 58 : 76,
              child: _errorBanner(_stats.error!),
            ),
        ],
      ),
    );
  }

  Widget _clockControlBar({bool compact = false}) {
    return Container(
      padding: EdgeInsets.symmetric(
        horizontal: compact ? 12 : 10,
        vertical: compact ? 4 : 6,
      ),
      decoration: BoxDecoration(
        color: Colors.black.withValues(alpha: 0.72),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(
            Icons.timer_outlined,
            size: 16,
            color: _clockRunning ? const Color(0xFFFF6E6A) : Colors.white70,
          ),
          const SizedBox(width: 6),
          Text(
            _formatClock(_clockSeconds),
            style: const TextStyle(
              color: Colors.white,
              fontSize: 13,
              fontWeight: FontWeight.w700,
              fontFeatures: [FontFeature.tabularFigures()],
            ),
          ),
          const SizedBox(width: 10),
          SizedBox(
            height: 28,
            child: FilledButton.tonal(
              style: FilledButton.styleFrom(
                padding: const EdgeInsets.symmetric(horizontal: 10),
                visualDensity: VisualDensity.compact,
              ),
              onPressed: _toggleClock,
              child: Text(
                _clockRunning ? 'Tạm dừng' : 'Start',
                style:
                    const TextStyle(fontSize: 11.5, fontWeight: FontWeight.w700),
              ),
            ),
          ),
          const SizedBox(width: 6),
          SizedBox(
            height: 28,
            child: OutlinedButton(
              style: OutlinedButton.styleFrom(
                padding: const EdgeInsets.symmetric(horizontal: 10),
                foregroundColor: Colors.white70,
                side: BorderSide(color: Colors.white.withValues(alpha: 0.25)),
                visualDensity: VisualDensity.compact,
              ),
              onPressed: _resetClock,
              child: const Text('Reset', style: TextStyle(fontSize: 11.5)),
            ),
          ),
        ],
      ),
    );
  }

  Widget _zoomSliderBar({bool compact = false}) {
    return Container(
      padding: EdgeInsets.symmetric(
        horizontal: compact ? 14 : 12,
        vertical: compact ? 4 : 6,
      ),
      decoration: BoxDecoration(
        color: Colors.black.withValues(alpha: 0.72),
        borderRadius: BorderRadius.circular(18),
        border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
      ),
      child: Row(
        children: [
          const Text('1.0x',
              style: TextStyle(color: Colors.white70, fontSize: 11.5)),
          Expanded(
            child: SliderTheme(
              data: SliderTheme.of(context).copyWith(
                trackHeight: 3,
                thumbShape:
                    const RoundSliderThumbShape(enabledThumbRadius: 7),
              ),
              child: Slider(
                value: _zoom,
                min: 1.0,
                max: 5.0,
                divisions: 40,
                label: '${_zoom.toStringAsFixed(1)}x',
                onChanged: (v) => _applyZoom(v),
              ),
            ),
          ),
          const Text('5.0x',
              style: TextStyle(color: Colors.white70, fontSize: 11.5)),
          const SizedBox(width: 6),
          InkWell(
            borderRadius: BorderRadius.circular(12),
            onTap: () => _applyZoom(1.0),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 3),
              child: Text(
                'Đặt lại',
                style: TextStyle(
                  color: _zoom > 1.0 ? const Color(0xFF60A5FA) : Colors.white54,
                  fontSize: 11,
                  fontWeight: FontWeight.w600,
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _preview() {
    if (!_previewReady) {
      return const ColoredBox(color: Colors.black);
    }
    if (Platform.isAndroid) {
      return AndroidView(
        viewType: 'livecast/view',
        creationParams: const <String, dynamic>{'inline': true},
        creationParamsCodec: const StandardMessageCodec(),
        onPlatformViewCreated: (id) => _bridge.initialize(id),
      );
    }
    if (Platform.isIOS) {
      return UiKitView(
        viewType: 'livecast/view',
        creationParams: const <String, dynamic>{'inline': true},
        creationParamsCodec: const StandardMessageCodec(),
        onPlatformViewCreated: (id) => _bridge.initialize(id),
      );
    }
    return const Center(
      child: Text('Nền tảng này chưa được hỗ trợ',
          style: TextStyle(color: Colors.white70)),
    );
  }

  Widget _scoreGestureLayer() {
    if (!_editScore || !_overlay.scoreVisible) return const SizedBox.shrink();
    return LayoutBuilder(builder: (context, box) {
      return GestureDetector(
        behavior: HitTestBehavior.translucent,
        onScaleStart: (d) {
          _gestureStartScale = _overlay.scoreScale;
          _gestureStartPos = Offset(_overlay.scoreX, _overlay.scoreY);
        },
        onScaleUpdate: (d) {
          final start =
              _gestureStartPos ?? Offset(_overlay.scoreX, _overlay.scoreY);
          setState(() {
            _overlay.scoreScale = (_gestureStartScale * d.scale).clamp(0.4, 3.5);
            if (d.pointerCount >= 1) {
              final nx = start.dx + d.focalPointDelta.dx / box.maxWidth;
              final ny = start.dy + d.focalPointDelta.dy / box.maxHeight;
              _overlay.scoreX = nx.clamp(0.0, 1.0);
              _overlay.scoreY = ny.clamp(0.05, 0.72);
              _gestureStartPos = Offset(_overlay.scoreX, _overlay.scoreY);
            }
          });
          _bridge.applyOverlay(_overlay);
        },
      );
    });
  }

  Widget _topBar(bool live, {bool compact = false}) {
    final statusColor =
        live ? const Color(0xFFE53935) : const Color(0xFF6B7280);
    return Container(
      padding: EdgeInsets.symmetric(
        horizontal: compact ? 12 : 10,
        vertical: compact ? 6 : 8,
      ),
      decoration: BoxDecoration(
        color: Colors.black.withValues(alpha: 0.55),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: Colors.white.withValues(alpha: 0.12)),
      ),
      child: Row(
        children: [
          Container(
            width: 9,
            height: 9,
            decoration:
                BoxDecoration(color: statusColor, shape: BoxShape.circle),
          ),
          const SizedBox(width: 7),
          Text(
            live ? 'ĐANG LIVE' : 'SẴN SÀNG',
            style: TextStyle(
              color: live ? const Color(0xFFFF6E6A) : Colors.white70,
              fontSize: compact ? 12 : 12.5,
              fontWeight: FontWeight.w700,
              letterSpacing: 0.2,
            ),
          ),
          if (live) ...[
            const SizedBox(width: 10),
            Text(
              '${_stats.bitrateKbps} kbps',
              style: TextStyle(
                color: Colors.white70,
                fontSize: compact ? 11 : 11.5,
              ),
            ),
            const SizedBox(width: 8),
            Text(
              _formatDuration(_stats.seconds),
              style: TextStyle(
                color: Colors.white,
                fontSize: compact ? 11 : 11.5,
                fontFeatures: const [FontFeature.tabularFigures()],
              ),
            ),
          ],
          const Spacer(),
          _sourceChip(),
          const SizedBox(width: 6),
          _iconBtn(Icons.tune, () => _openSettings(), tooltip: 'Cài đặt'),
          _iconBtn(Icons.close, _confirmExit, tooltip: 'Thoát'),
        ],
      ),
    );
  }

  Widget _sourceChip() {
    final isHdmi = _config.source == live_types.InputSource.hdmi;
    final label = _config.source.label;
    final color = isHdmi ? const Color(0xFF8B5CF6) : const Color(0xFF3B82F6);
    return InkWell(
      borderRadius: BorderRadius.circular(20),
      onTap: _cycleSource,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
        decoration: BoxDecoration(
          color: color.withValues(alpha: 0.20),
          borderRadius: BorderRadius.circular(20),
          border: Border.all(color: color.withValues(alpha: 0.55)),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              isHdmi ? Icons.usb : Icons.photo_camera_outlined,
              size: 13,
              color: color,
            ),
            const SizedBox(width: 4),
            Text(
              label,
              style: TextStyle(
                  color: color, fontSize: 11, fontWeight: FontWeight.w700),
            ),
          ],
        ),
      ),
    );
  }

  Widget _iconBtn(IconData icon, VoidCallback onTap, {String? tooltip}) {
    return IconButton(
      onPressed: onTap,
      tooltip: tooltip,
      iconSize: 20,
      visualDensity: VisualDensity.compact,
      color: Colors.white,
      icon: Icon(icon),
    );
  }

  Widget _bottomBar(bool live, {bool compact = false}) {
    final canZoom = _config.source == live_types.InputSource.cam;
    return Container(
      padding: EdgeInsets.symmetric(
        horizontal: compact ? 12 : 8,
        vertical: compact ? 6 : 8,
      ),
      decoration: BoxDecoration(
        color: Colors.black.withValues(alpha: 0.55),
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: Colors.white.withValues(alpha: 0.12)),
      ),
      child: Row(
        mainAxisAlignment: MainAxisAlignment.spaceEvenly,
        crossAxisAlignment: CrossAxisAlignment.center,
        children: [
          _roundBtn(
            icon: Icons.cameraswitch_outlined,
            label: 'Đổi',
            onTap: canZoom
                ? () async {
                    await _bridge.switchCamera();
                    if (!mounted) return;
                    setState(() {
                      _zoom = 1.0;
                      _showZoomSlider = false;
                    });
                  }
                : () => _toast('Chỉ dùng cho camera trong máy'),
          ),
          _roundBtn(
            icon: _micOn ? Icons.mic : Icons.mic_off,
            label: _micOn ? 'Mic' : 'Tắt',
            active: _micOn,
            onTap: () async {
              setState(() => _micOn = !_micOn);
              await _bridge.setMic(_micOn);
            },
          ),
          // Nút LIVE duy nhất: BẮT ĐẦU / KẾT THÚC cố định ở giữa
          _liveBtn(live),
          _roundBtn(
            icon: Icons.layers_outlined,
            label: 'Lớp',
            active: _overlay.scoreVisible ||
                _overlay.marqueeVisible ||
                _overlay.logoVisible ||
                _ingestViewOn,
            onTap: _openOverlaySheet,
          ),
          _roundBtn(
            icon: _showZoomSlider ? Icons.zoom_out : Icons.zoom_in,
            label: _zoom > 1.01 ? '${_zoom.toStringAsFixed(1)}x' : 'Phóng',
            active: _showZoomSlider || _zoom > 1.01,
            onTap: canZoom
                ? () => setState(() => _showZoomSlider = !_showZoomSlider)
                : () => _toast('Chỉ dùng cho camera trong máy'),
          ),
        ],
      ),
    );
  }

  Widget _roundBtn({
    required IconData icon,
    required String label,
    required VoidCallback onTap,
    bool active = false,
    Color activeColor = const Color(0xFF3B82F6),
  }) {
    return InkWell(
      borderRadius: BorderRadius.circular(18),
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 3),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 22, color: active ? activeColor : Colors.white),
            const SizedBox(height: 3),
            Text(
              label,
              style: TextStyle(
                  fontSize: 10, color: active ? activeColor : Colors.white70),
            ),
          ],
        ),
      ),
    );
  }

  Widget _liveBtn(bool live) {
    final bgColor = live ? const Color(0xFFE53935) : const Color(0xFF2E7D32);
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        GestureDetector(
          onTap: _toggleStream,
          child: AnimatedContainer(
            duration: const Duration(milliseconds: 200),
            width: 124,
            height: 46,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: bgColor,
              borderRadius: BorderRadius.circular(24),
              boxShadow: [
                BoxShadow(
                  color: bgColor.withValues(alpha: 0.45),
                  blurRadius: 12,
                  spreadRadius: 1,
                ),
              ],
            ),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Icon(
                  live ? Icons.stop_circle_outlined : Icons.sensors,
                  color: Colors.white,
                  size: 19,
                ),
                const SizedBox(width: 6),
                Text(
                  live ? 'KẾT THÚC' : 'BẮT ĐẦU',
                  style: const TextStyle(
                    color: Colors.white,
                    fontWeight: FontWeight.w800,
                    fontSize: 13,
                    letterSpacing: 0.3,
                  ),
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: 3),
        Text(
          live ? 'Đang phát LIVE' : 'Chưa phát',
          style: const TextStyle(color: Colors.white70, fontSize: 10),
        ),
      ],
    );
  }

  Widget _errorBanner(String msg) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
      decoration: BoxDecoration(
        color: const Color(0xFF7F1D1D).withValues(alpha: 0.9),
        borderRadius: BorderRadius.circular(10),
      ),
      child: Row(
        children: [
          const Icon(Icons.warning_amber_rounded,
              size: 16, color: Colors.white),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              msg,
              style: const TextStyle(color: Colors.white, fontSize: 11.5),
              maxLines: 3,
              overflow: TextOverflow.ellipsis,
            ),
          ),
        ],
      ),
    );
  }

  Future<void> _cycleSource() async {
    if (_stats.streaming) {
      _toast('Dừng live trước khi đổi nguồn hình');
      return;
    }
    final next = _config.source == live_types.InputSource.cam
        ? live_types.InputSource.hdmi
        : live_types.InputSource.cam;
    setState(() {
      _config.source = next;
      _zoom = 1.0;
      _showZoomSlider = false;
    });
    await _saveConfig();
    await _bridge.setPreviewSource(next);
  }

  Future<void> _confirmExit() async {
    if (_stats.streaming) {
      final leave = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('Đang live'),
          content: const Text('Dừng live và thoát?'),
          actions: [
            TextButton(
                onPressed: () => Navigator.pop(ctx, false),
                child: const Text('Ở lại')),
            FilledButton(
                onPressed: () => Navigator.pop(ctx, true),
                child: const Text('Dừng & thoát')),
          ],
        ),
      );
      if (leave != true) return;
    }
    await _bridge.stopStream();
    await _bridge.stopServer();
    await _bridge.stopPreview();
    if (mounted) SystemNavigator.pop();
  }
}
