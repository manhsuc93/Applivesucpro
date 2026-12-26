import 'package:flutter/material.dart';

import '../core/live_bridge.dart';
import '../core/live_types.dart' as live_types;

class SettingsPage extends StatefulWidget {
  const SettingsPage({super.key, required this.config});

  final live_types.LiveConfig config;

  @override
  State<SettingsPage> createState() => _SettingsPageState();
}

class _SettingsPageState extends State<SettingsPage> {
  late live_types.LiveConfig _cfg = live_types.LiveConfig(
    streamUrl: widget.config.streamUrl,
    videoBitrate: widget.config.videoBitrate,
    audioBitrate: widget.config.audioBitrate,
    width: widget.config.width,
    height: widget.config.height,
    fps: widget.config.fps,
    orientation: widget.config.orientation,
    audioEnabled: widget.config.audioEnabled,
    autoReconnect: widget.config.autoReconnect,
    recordLocal: widget.config.recordLocal,
    source: live_types.InputSourceX.fromKey(widget.config.source.key),
    rtmpInPort: widget.config.rtmpInPort,
    ingestViewEnabled: widget.config.ingestViewEnabled,
  );

  late final TextEditingController _urlCtrl = TextEditingController(text: _cfg.streamUrl);
  late final TextEditingController _portCtrl = TextEditingController(text: '${_cfg.rtmpInPort}');
  bool _serverOn = LiveBridge.instance.lastStats.serverRunning;

  @override
  void dispose() {
    _urlCtrl.dispose();
    _portCtrl.dispose();
    super.dispose();
  }

  void _applyResolution(String value) {
    final parts = value.split('x');
    setState(() {
      _cfg.width = int.tryParse(parts[0]) ?? 1280;
      _cfg.height = int.tryParse(parts[1]) ?? 720;
    });
  }

  @override
  Widget build(BuildContext context) {
    final resLabel = '${_cfg.width}x${_cfg.height}';
    final isStreaming = LiveBridge.instance.lastStats.streaming;
    return Scaffold(
      appBar: AppBar(
        title: const Text('Cài đặt'),
        actions: [
          TextButton(
            onPressed: () {
              _cfg.streamUrl = _urlCtrl.text.trim();
              _cfg.rtmpInPort = int.tryParse(_portCtrl.text) ?? 1935;
              Navigator.of(context).pop(_cfg);
            },
            child: const Text('LƯU', style: TextStyle(fontWeight: FontWeight.w800)),
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(14, 10, 14, 40),
        children: [
          _section('Đầu ra RTMP'),
          TextField(
            controller: _urlCtrl,
            style: const TextStyle(fontSize: 13.5),
            decoration: const InputDecoration(
              labelText: 'rtmp://server/app/streamKey',
              hintText: 'VD: rtmp://a.rtmp.youtube.com/live2/xxxx-xxxx',
              border: OutlineInputBorder(),
              isDense: true,
            ),
            keyboardType: TextInputType.url,
            autocorrect: false,
          ),
          const SizedBox(height: 12),
          _row(
            'Độ phân giải',
            DropdownButton<String>(
              value: live_types.LiveConfig.resolutions.contains(resLabel) ? resLabel : '1280x720',
              underline: const SizedBox.shrink(),
              items: live_types.LiveConfig.resolutions
                  .map((r) => DropdownMenuItem(
                        value: r,
                        child: Text(r, style: const TextStyle(fontSize: 13.5)),
                      ))
                  .toList(),
              onChanged: (v) => v == null ? null : _applyResolution(v),
            ),
          ),
          _row(
            'Khung hình',
            DropdownButton<int>(
              value: live_types.LiveConfig.fpsOptions.contains(_cfg.fps) ? _cfg.fps : 30,
              underline: const SizedBox.shrink(),
              items: live_types.LiveConfig.fpsOptions
                  .map((f) => DropdownMenuItem(
                        value: f,
                        child: Text('$f fps', style: const TextStyle(fontSize: 13.5)),
                      ))
                  .toList(),
              onChanged: (v) => setState(() => _cfg.fps = v ?? 30),
            ),
          ),
          _row(
            'Bitrate video',
            Text(
              '${(_cfg.videoBitrate / 1000).round()} kbps',
              style: const TextStyle(fontSize: 13, color: Colors.white70),
            ),
          ),
          Slider(
            value: _cfg.videoBitrate.toDouble().clamp(400000, 8000000),
            min: 400000,
            max: 8000000,
            divisions: 38,
            label: '${(_cfg.videoBitrate / 1000).round()} kbps',
            onChanged: (v) => setState(() => _cfg.videoBitrate = (v / 100000).round() * 100000),
          ),
          _row(
            'Hướng khung',
            SegmentedButton<live_types.VideoOrientation>(
              segments: const [
                ButtonSegment(value: live_types.VideoOrientation.portrait, label: Text('Dọc')),
                ButtonSegment(value: live_types.VideoOrientation.landscape, label: Text('Ngang')),
              ],
              selected: {_cfg.orientation},
              onSelectionChanged: (s) => setState(() => _cfg.orientation = s.first),
              style: const ButtonStyle(visualDensity: VisualDensity.compact),
            ),
          ),
          const SizedBox(height: 6),
          _section('Âm thanh & tự động'),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            dense: true,
            title: const Text('Âm thanh micro', style: TextStyle(fontSize: 13.5)),
            value: _cfg.audioEnabled,
            onChanged: (v) => setState(() => _cfg.audioEnabled = v),
          ),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            dense: true,
            title: const Text('Tự kết nối lại khi mất mạng', style: TextStyle(fontSize: 13.5)),
            value: _cfg.autoReconnect,
            onChanged: (v) => setState(() => _cfg.autoReconnect = v),
          ),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            dense: true,
            title: const Text('Ghi lại bản sao vào máy (MP4)', style: TextStyle(fontSize: 13.5)),
            value: _cfg.recordLocal,
            onChanged: (v) => setState(() => _cfg.recordLocal = v),
          ),
          const SizedBox(height: 8),
          _section('Nguồn hình preview'),
          _row(
            'Đang dùng',
            DropdownButton<live_types.InputSource>(
              value: _cfg.source,
              underline: const SizedBox.shrink(),
              items: live_types.InputSource.values
                  .map((s) => DropdownMenuItem(
                        value: s,
                        child: Text(_sourceName(s), style: const TextStyle(fontSize: 13.5)),
                      ))
                  .toList(),
              onChanged: (v) => setState(() => _cfg.source = v ?? live_types.InputSource.cam),
            ),
          ),
          if (isStreaming)
            const Padding(
              padding: EdgeInsets.only(bottom: 4),
              child: Text(
                'Đang LIVE: đổi nguồn CAM / HDMI sẽ chuyển trực tiếp không ngắt luồng.',
                style: TextStyle(fontSize: 11.5, color: Color(0xFF34D399)),
              ),
            ),
          const SizedBox(height: 8),
          _section('Nhận RTMP từ máy khác (Overlay)'),
          Row(
            children: [
              Expanded(
                child: TextField(
                  controller: _portCtrl,
                  keyboardType: TextInputType.number,
                  style: const TextStyle(fontSize: 13.5),
                  decoration: const InputDecoration(
                    labelText: 'Cổng RTMP nhận vào',
                    border: OutlineInputBorder(),
                    isDense: true,
                  ),
                  onChanged: (v) => _cfg.rtmpInPort = int.tryParse(v) ?? 1935,
                ),
              ),
              const SizedBox(width: 10),
              FilledButton.tonal(
                onPressed: _toggleServer,
                child: Text(_serverOn ? 'ĐANG MỞ' : 'MỞ CỔNG'),
              ),
            ],
          ),
          const SizedBox(height: 6),
          Text(
            'Máy khác đẩy vào: rtmp://<IP-máy-này>:${_cfg.rtmpInPort}/live  (H.264 + AAC)',
            style: const TextStyle(fontSize: 11.5, color: Colors.white54),
          ),
          const SizedBox(height: 14),
          _section('Ghi chú'),
          const Text(
            '• Đổi nguồn CAM ↔ HDMI hoạt động cả khi đang LIVE.\n'
            '• Đổi hướng khung sẽ áp dụng từ lần LIVE kế tiếp.\n'
            '• Bitrate thấp (≤1200 kbps) phù hợp mạng 4G yếu.\n'
            '• Nguồn HDMI cần bộ thu UVC cắm qua USB-OTG (Android).',
            style: TextStyle(fontSize: 12, color: Colors.white60, height: 1.5),
          ),
        ],
      ),
    );
  }

  String _sourceName(live_types.InputSource s) => switch (s) {
        live_types.InputSource.cam => 'Camera trong máy',
        live_types.InputSource.hdmi => 'HDMI / USB (UVC)',
      };

  Future<void> _toggleServer() async {
    if (_serverOn) {
      await LiveBridge.instance.stopServer();
      setState(() {
        _serverOn = false;
        _cfg.ingestViewEnabled = false;
      });
    } else {
      _cfg.rtmpInPort = int.tryParse(_portCtrl.text) ?? 1935;
      final ok = await LiveBridge.instance.startServer(_cfg.rtmpInPort);
      setState(() => _serverOn = ok);
    }
  }

  Widget _section(String title) => Padding(
        padding: const EdgeInsets.only(top: 8, bottom: 8),
        child: Text(
          title.toUpperCase(),
          style: const TextStyle(
            fontSize: 11,
            letterSpacing: 1.1,
            color: Colors.white54,
            fontWeight: FontWeight.w700,
          ),
        ),
      );

  Widget _row(String label, Widget trailing) => Padding(
        padding: const EdgeInsets.symmetric(vertical: 4),
        child: Row(
          children: [
            Expanded(child: Text(label, style: const TextStyle(fontSize: 13.5))),
            trailing,
          ],
        ),
      );
}
