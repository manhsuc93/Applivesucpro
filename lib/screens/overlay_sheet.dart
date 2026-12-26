import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../core/live_bridge.dart';
import '../core/live_types.dart' as live_types;

class OverlaySheet extends StatefulWidget {
  const OverlaySheet({
    super.key,
    required this.overlay,
    this.ingestEnabled = false,
    this.ingestPort = 1935,
    this.serverClients = 0,
    this.onToggleIngest,
  });

  final live_types.OverlayState overlay;
  final bool ingestEnabled;
  final int ingestPort;
  final int serverClients;
  final Future<void> Function(bool enabled)? onToggleIngest;

  @override
  State<OverlaySheet> createState() => _OverlaySheetState();
}

class _OverlaySheetState extends State<OverlaySheet> {
  static const MethodChannel _engineChannel =
      MethodChannel('com.zaka.livecast/core');

  late final live_types.OverlayState _ov =
      live_types.OverlayState.fromJson(widget.overlay.toJson());
  final LiveBridge _bridge = LiveBridge.instance;

  late bool _ingestEnabled = widget.ingestEnabled;
  bool _togglingIngest = false;

  void _push() {
    _bridge.applyOverlay(_ov);
    setState(() {});
  }

  void _setScoreX(double x) {
    _ov.scoreX = x.clamp(0.0, 1.0);
    _push();
  }

  Future<void> _toggleClock() async {
    final nextRunning = !_ov.clockRunning;
    setState(() {
      _ov.clockVisible = true;
      _ov.clockRunning = nextRunning;
    });
    try {
      await _engineChannel
          .invokeMethod(nextRunning ? 'startClock' : 'pauseClock');
    } on MissingPluginException {
      _bridge.applyOverlay(_ov);
    } catch (_) {}
  }

  Future<void> _resetClock() async {
    setState(() {
      _ov.clockRunning = false;
      _ov.clockSeconds = 0;
    });
    try {
      await _engineChannel.invokeMethod('resetClock');
    } on MissingPluginException {
      _bridge.applyOverlay(_ov);
    } catch (_) {}
  }

  Future<void> _handleIngestSwitch(bool enabled) async {
    if (_togglingIngest) return;
    setState(() {
      _togglingIngest = true;
      _ingestEnabled = enabled;
    });
    try {
      if (widget.onToggleIngest != null) {
        await widget.onToggleIngest!(enabled);
      } else {
        final ok = await _bridge.setIngestView(enabled, port: widget.ingestPort);
        if (!ok && mounted) {
          setState(() => _ingestEnabled = !enabled);
        }
      }
    } finally {
      if (mounted) {
        setState(() => _togglingIngest = false);
      }
    }
  }

  Future<void> _pick({required bool video, required bool isLogo}) async {
    final path = await _bridge.pickMedia(video ? 'video' : 'image');
    if (path == null || path.isEmpty) return;
    setState(() {
      if (video) {
        _ov.videoPath = path;
        _ov.videoVisible = true;
      } else if (isLogo) {
        _ov.logoPath = path;
        _ov.logoVisible = true;
      } else {
        _ov.imagePath = path;
        _ov.imageVisible = true;
      }
    });
    _push();
  }

  @override
  Widget build(BuildContext context) {
    return DraggableScrollableSheet(
      initialChildSize: 0.62,
      minChildSize: 0.35,
      maxChildSize: 0.92,
      builder: (context, scroll) {
        return Container(
          decoration: const BoxDecoration(
            color: Color(0xFF16181D),
            borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
          ),
          child: Column(
            children: [
              Container(
                margin: const EdgeInsets.only(top: 8, bottom: 4),
                width: 38,
                height: 4,
                decoration: BoxDecoration(
                  color: Colors.white24,
                  borderRadius: BorderRadius.circular(2),
                ),
              ),
              Row(
                children: [
                  const SizedBox(width: 16),
                  const Text(
                    'Lớp phủ khi live',
                    style: TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
                  ),
                  const Spacer(),
                  TextButton(
                    onPressed: () => Navigator.of(context).pop(_ov),
                    child: const Text('XONG',
                        style: TextStyle(fontWeight: FontWeight.w800)),
                  ),
                ],
              ),
              Expanded(
                child: ListView(
                  controller: scroll,
                  padding: const EdgeInsets.fromLTRB(16, 4, 16, 28),
                  children: [
                    _block(
                      title: 'Luồng RTMP máy khác (Ingest)',
                      value: _ingestEnabled,
                      onChanged: _togglingIngest ? (_) {} : _handleIngestSwitch,
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            'Địa chỉ nhận: rtmp://<IP-máy-này>:${widget.ingestPort}/live',
                            style: const TextStyle(
                                fontSize: 12, color: Colors.white70),
                          ),
                          const SizedBox(height: 4),
                          Text(
                            'Kết nối hiện tại: ${widget.serverClients} máy phát',
                            style: const TextStyle(
                                fontSize: 11.5, color: Color(0xFF34D399)),
                          ),
                        ],
                      ),
                    ),
                    _block(
                      title: 'Bàn tỉ số',
                      value: _ov.scoreVisible,
                      onChanged: (v) {
                        _ov.scoreVisible = v;
                        _push();
                      },
                      child: Column(
                        children: [
                          Row(
                            children: [
                              Expanded(
                                child: _teamField('Đội A', _ov.teamA,
                                    (v) => _ov.teamA = v),
                              ),
                              const SizedBox(width: 10),
                              Expanded(
                                child: _teamField('Đội B', _ov.teamB,
                                    (v) => _ov.teamB = v),
                              ),
                            ],
                          ),
                          const SizedBox(height: 10),
                          Row(
                            mainAxisAlignment: MainAxisAlignment.spaceEvenly,
                            children: [
                              _scoreStepper('A', _ov.scoreA, (v) {
                                _ov.scoreA = v;
                                _push();
                              }),
                              _scoreStepper('B', _ov.scoreB, (v) {
                                _ov.scoreB = v;
                                _push();
                              }),
                            ],
                          ),
                          const SizedBox(height: 8),
                          _clockSection(),
                          const SizedBox(height: 8),
                          _scoreAlignRow(),
                          Row(
                            children: [
                              const Text('Cỡ', style: TextStyle(fontSize: 12.5)),
                              Expanded(
                                child: Slider(
                                  value: _ov.scoreScale,
                                  min: 0.5,
                                  max: 2.5,
                                  onChanged: (v) {
                                    _ov.scoreScale = v;
                                    _push();
                                  },
                                ),
                              ),
                              Text(
                                '${_ov.scoreScale.toStringAsFixed(1)}x',
                                style: const TextStyle(fontSize: 12),
                              ),
                            ],
                          ),
                          const Text(
                            'Kéo / chụm 2 ngón trực tiếp trên khung hình để dời và phóng to bàn tỉ số.',
                            style:
                                TextStyle(fontSize: 11, color: Colors.white54),
                          ),
                        ],
                      ),
                    ),
                    _block(
                      title: 'Chữ chạy (marquee)',
                      value: _ov.marqueeVisible,
                      onChanged: (v) {
                        _ov.marqueeVisible = v;
                        _push();
                      },
                      child: Column(
                        children: [
                          TextFormField(
                            initialValue: _ov.marqueeText,
                            style: const TextStyle(fontSize: 13.5),
                            decoration: const InputDecoration(
                              labelText: 'Nội dung chạy',
                              border: OutlineInputBorder(),
                              isDense: true,
                            ),
                            onChanged: (v) {
                              _ov.marqueeText = v;
                              _push();
                            },
                          ),
                          Row(
                            children: [
                              const Text('Tốc độ',
                                  style: TextStyle(fontSize: 12.5)),
                              Expanded(
                                child: Slider(
                                  value: _ov.marqueeSpeed.clamp(40, 420),
                                  min: 40,
                                  max: 420,
                                  onChanged: (v) {
                                    _ov.marqueeSpeed = v;
                                    _push();
                                  },
                                ),
                              ),
                              Text(
                                '${_ov.marqueeSpeed.round()}',
                                style: const TextStyle(fontSize: 12),
                              ),
                            ],
                          ),
                        ],
                      ),
                    ),
                    _block(
                      title: 'Logo',
                      value: _ov.logoVisible,
                      onChanged: (v) {
                        _ov.logoVisible = v;
                        _push();
                      },
                      child: _mediaRow(
                        path: _ov.logoPath,
                        onPick: () => _pick(video: false, isLogo: true),
                        scale: _ov.logoScale,
                        onScale: (v) {
                          _ov.logoScale = v;
                          _push();
                        },
                      ),
                    ),
                    _block(
                      title: 'Ảnh chèn',
                      value: _ov.imageVisible,
                      onChanged: (v) {
                        _ov.imageVisible = v;
                        _push();
                      },
                      child: _mediaRow(
                        path: _ov.imagePath,
                        onPick: () => _pick(video: false, isLogo: false),
                        scale: _ov.imageScale,
                        onScale: (v) {
                          _ov.imageScale = v;
                          _push();
                        },
                      ),
                    ),
                    _block(
                      title: 'Video chèn (PiP)',
                      value: _ov.videoVisible,
                      onChanged: (v) {
                        _ov.videoVisible = v;
                        _push();
                      },
                      child: _mediaRow(
                        path: _ov.videoPath,
                        onPick: () => _pick(video: true, isLogo: false),
                        scale: _ov.videoScale,
                        onScale: (v) {
                          _ov.videoScale = v;
                          _push();
                        },
                        video: true,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _clockSection() {
    return Container(
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: const Color(0xFF16181D),
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: Colors.white12),
      ),
      child: Column(
        children: [
          Row(
            children: [
              const Icon(Icons.timer_outlined, size: 18, color: Colors.white70),
              const SizedBox(width: 8),
              const Expanded(
                child: Text(
                  'Đồng hồ trên bảng tỉ số',
                  style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600),
                ),
              ),
              Switch(
                value: _ov.clockVisible,
                onChanged: (v) {
                  _ov.clockVisible = v;
                  _push();
                },
              ),
            ],
          ),
          const SizedBox(height: 6),
          Row(
            children: [
              Expanded(
                child: FilledButton.tonalIcon(
                  onPressed: _toggleClock,
                  icon: Icon(
                    _ov.clockRunning ? Icons.pause : Icons.play_arrow,
                    size: 18,
                  ),
                  label: Text(
                    _ov.clockRunning ? 'Tạm dừng' : 'Bắt đầu',
                    style: const TextStyle(fontWeight: FontWeight.w700),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: OutlinedButton.icon(
                  onPressed: _resetClock,
                  icon: const Icon(Icons.restart_alt, size: 18),
                  label: const Text('Reset 00:00'),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _scoreAlignRow() {
    Widget alignBtn(String label, IconData icon, double targetX) {
      final active = (_ov.scoreX - targetX).abs() < 0.14;
      return Expanded(
        child: OutlinedButton.icon(
          onPressed: () => _setScoreX(targetX),
          icon: Icon(icon, size: 16),
          label: Text(label, style: const TextStyle(fontSize: 12)),
          style: OutlinedButton.styleFrom(
            visualDensity: VisualDensity.compact,
            padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 6),
            foregroundColor: active ? Colors.white : Colors.white70,
            backgroundColor:
                active ? const Color(0xFF2B3548) : Colors.transparent,
            side: BorderSide(
                color: active ? const Color(0xFF60A5FA) : Colors.white24),
          ),
        ),
      );
    }

    return Row(
      children: [
        const Text('Căn', style: TextStyle(fontSize: 12.5)),
        const SizedBox(width: 10),
        alignBtn('Trái', Icons.format_align_left, 0.08),
        const SizedBox(width: 6),
        alignBtn('Giữa', Icons.format_align_center, 0.50),
        const SizedBox(width: 6),
        alignBtn('Phải', Icons.format_align_right, 0.82),
      ],
    );
  }

  Widget _block({
    required String title,
    required bool value,
    required ValueChanged<bool> onChanged,
    required Widget child,
  }) {
    return Container(
      margin: const EdgeInsets.only(bottom: 10),
      padding: const EdgeInsets.fromLTRB(12, 6, 12, 10),
      decoration: BoxDecoration(
        color: const Color(0xFF1F232B),
        borderRadius: BorderRadius.circular(12),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  title,
                  style: const TextStyle(
                      fontSize: 13.5, fontWeight: FontWeight.w700),
                ),
              ),
              Switch(value: value, onChanged: onChanged),
            ],
          ),
          if (value) child,
        ],
      ),
    );
  }

  Widget _teamField(String label, String value, ValueChanged<String> onChange) {
    return TextFormField(
      initialValue: value,
      style: const TextStyle(fontSize: 13),
      decoration: InputDecoration(
        labelText: label,
        border: const OutlineInputBorder(),
        isDense: true,
      ),
      onChanged: (v) {
        onChange(v);
        _push();
      },
    );
  }

  Widget _scoreStepper(String label, int value, ValueChanged<int> onChange) {
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(label,
            style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w700)),
        IconButton(
          onPressed: () => onChange(value - 1),
          icon: const Icon(Icons.remove_circle_outline, size: 20),
        ),
        Text(
          '$value',
          style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w800),
        ),
        IconButton(
          onPressed: () => onChange(value + 1),
          icon: const Icon(Icons.add_circle_outline, size: 20),
        ),
      ],
    );
  }

  Widget _mediaRow({
    required String? path,
    required VoidCallback onPick,
    required double scale,
    required ValueChanged<double> onScale,
    bool video = false,
  }) {
    final name = path == null || path.isEmpty
        ? (video ? 'Chưa chọn video' : 'Chưa chọn ảnh')
        : path.split('/').last;
    return Column(
      children: [
        Row(
          children: [
            Icon(
              video ? Icons.movie_outlined : Icons.image_outlined,
              size: 16,
              color: Colors.white54,
            ),
            const SizedBox(width: 6),
            Expanded(
              child: Text(
                name,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(fontSize: 12, color: Colors.white70),
              ),
            ),
            TextButton(onPressed: onPick, child: const Text('CHỌN')),
          ],
        ),
        Row(
          children: [
            const Text('Cỡ', style: TextStyle(fontSize: 12.5)),
            Expanded(
              child: Slider(
                value: scale.clamp(0.2, 3.0),
                min: 0.2,
                max: 3.0,
                onChanged: onScale,
              ),
            ),
            Text('${scale.toStringAsFixed(1)}x',
                style: const TextStyle(fontSize: 12)),
          ],
        ),
      ],
    );
  }
}
