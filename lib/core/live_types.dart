import 'dart:convert';

/// Nguồn hình vào cho preview trực tiếp (chỉ camera máy hoặc UVC HDMI).
enum InputSource { cam, hdmi }

extension InputSourceX on InputSource {
  String get key => switch (this) {
        InputSource.cam => 'cam',
        InputSource.hdmi => 'hdmi',
      };

  String get label => switch (this) {
        InputSource.cam => 'CAM',
        InputSource.hdmi => 'HDMI',
      };

  static InputSource fromKey(String? v) => switch (v) {
        'hdmi' => InputSource.hdmi,
        _ => InputSource.cam,
      };
}

enum VideoOrientation { portrait, landscape }

class OverlayState {
  bool scoreVisible;
  String teamA;
  String teamB;
  int scoreA;
  int scoreB;
  double scoreX;
  double scoreY;
  double scoreScale;

  bool clockVisible;
  bool clockRunning;
  int clockSeconds;

  bool marqueeVisible;
  String marqueeText;
  double marqueeSpeed;
  double marqueeY;
  double marqueeScale;

  bool logoVisible;
  String? logoPath;
  double logoX;
  double logoY;
  double logoScale;

  bool imageVisible;
  String? imagePath;
  double imageX;
  double imageY;
  double imageScale;

  bool videoVisible;
  String? videoPath;
  double videoX;
  double videoY;
  double videoScale;

  OverlayState({
    this.scoreVisible = false,
    this.teamA = 'HOME',
    this.teamB = 'AWAY',
    this.scoreA = 0,
    this.scoreB = 0,
    this.scoreX = 0.08,
    this.scoreY = 0.10,
    this.scoreScale = 1.0,
    this.clockVisible = false,
    this.clockRunning = false,
    this.clockSeconds = 0,
    this.marqueeVisible = false,
    this.marqueeText = 'LIVE _SUCPRO',
    this.marqueeSpeed = 120,
    this.marqueeY = 0.90,
    this.marqueeScale = 1.0,
    this.logoVisible = false,
    this.logoPath,
    this.logoX = 0.14,
    this.logoY = 0.12,
    this.logoScale = 1.0,
    this.imageVisible = false,
    this.imagePath,
    this.imageX = 0.5,
    this.imageY = 0.5,
    this.imageScale = 1.0,
    this.videoVisible = false,
    this.videoPath,
    this.videoX = 0.80,
    this.videoY = 0.78,
    this.videoScale = 1.0,
  });

  Map<String, dynamic> toJson() => {
        'scoreVisible': scoreVisible,
        'teamA': teamA,
        'teamB': teamB,
        'scoreA': scoreA,
        'scoreB': scoreB,
        'scoreX': scoreX,
        'scoreY': scoreY,
        'scoreScale': scoreScale,
        'clockVisible': clockVisible,
        'clockRunning': clockRunning,
        'clockSeconds': clockSeconds,
        'marqueeVisible': marqueeVisible,
        'marqueeText': marqueeText,
        'marqueeSpeed': marqueeSpeed,
        'marqueeY': marqueeY,
        'marqueeScale': marqueeScale,
        'logoVisible': logoVisible,
        'logoPath': logoPath,
        'logoX': logoX,
        'logoY': logoY,
        'logoScale': logoScale,
        'imageVisible': imageVisible,
        'imagePath': imagePath,
        'imageX': imageX,
        'imageY': imageY,
        'imageScale': imageScale,
        'videoVisible': videoVisible,
        'videoPath': videoPath,
        'videoX': videoX,
        'videoY': videoY,
        'videoScale': videoScale,
      };

  String toJsonString() => jsonEncode(toJson());

  factory OverlayState.fromJson(Map<String, dynamic> j) => OverlayState(
        scoreVisible: j['scoreVisible'] as bool? ?? false,
        teamA: j['teamA'] as String? ?? 'HOME',
        teamB: j['teamB'] as String? ?? 'AWAY',
        scoreA: (j['scoreA'] as num?)?.toInt() ?? 0,
        scoreB: (j['scoreB'] as num?)?.toInt() ?? 0,
        scoreX: (j['scoreX'] as num?)?.toDouble() ?? 0.08,
        scoreY: (j['scoreY'] as num?)?.toDouble() ?? 0.10,
        scoreScale: (j['scoreScale'] as num?)?.toDouble() ?? 1.0,
        clockVisible: j['clockVisible'] as bool? ?? false,
        clockRunning: j['clockRunning'] as bool? ?? false,
        clockSeconds: ((j['clockSeconds'] as num?)?.toInt() ?? 0).clamp(0, 1 << 30),
        marqueeVisible: j['marqueeVisible'] as bool? ?? false,
        marqueeText: j['marqueeText'] as String? ?? '',
        marqueeSpeed: (j['marqueeSpeed'] as num?)?.toDouble() ?? 120,
        marqueeY: (j['marqueeY'] as num?)?.toDouble() ?? 0.90,
        marqueeScale: (j['marqueeScale'] as num?)?.toDouble() ?? 1.0,
        logoVisible: j['logoVisible'] as bool? ?? false,
        logoPath: j['logoPath'] as String?,
        logoX: (j['logoX'] as num?)?.toDouble() ?? 0.14,
        logoY: (j['logoY'] as num?)?.toDouble() ?? 0.12,
        logoScale: (j['logoScale'] as num?)?.toDouble() ?? 1.0,
        imageVisible: j['imageVisible'] as bool? ?? false,
        imagePath: j['imagePath'] as String?,
        imageX: (j['imageX'] as num?)?.toDouble() ?? 0.5,
        imageY: (j['imageY'] as num?)?.toDouble() ?? 0.5,
        imageScale: (j['imageScale'] as num?)?.toDouble() ?? 1.0,
        videoVisible: j['videoVisible'] as bool? ?? false,
        videoPath: j['videoPath'] as String?,
        videoX: (j['videoX'] as num?)?.toDouble() ?? 0.80,
        videoY: (j['videoY'] as num?)?.toDouble() ?? 0.78,
        videoScale: (j['videoScale'] as num?)?.toDouble() ?? 1.0,
      );
}

class LiveConfig {
  String streamUrl;
  int videoBitrate;
  int audioBitrate;
  int width;
  int height;
  int fps;
  VideoOrientation orientation;
  bool audioEnabled;
  bool autoReconnect;
  bool recordLocal;
  InputSource source;
  int rtmpInPort;
  bool ingestViewEnabled;

  LiveConfig({
    this.streamUrl = '',
    this.videoBitrate = 2500000,
    this.audioBitrate = 128000,
    this.width = 1280,
    this.height = 720,
    this.fps = 30,
    this.orientation = VideoOrientation.portrait,
    this.audioEnabled = true,
    this.autoReconnect = true,
    this.recordLocal = false,
    this.source = InputSource.cam,
    this.rtmpInPort = 1935,
    this.ingestViewEnabled = false,
  });

  Map<String, dynamic> toJson() => {
        'streamUrl': streamUrl,
        'videoBitrate': videoBitrate,
        'audioBitrate': audioBitrate,
        'width': width,
        'height': height,
        'fps': fps,
        'orientation': orientation == VideoOrientation.portrait ? 'portrait' : 'landscape',
        'audioEnabled': audioEnabled,
        'autoReconnect': autoReconnect,
        'recordLocal': recordLocal,
        'source': source.key,
        'rtmpInPort': rtmpInPort,
        'ingestViewEnabled': ingestViewEnabled,
      };

  static const List<String> resolutions = ['1920x1080', '1280x720', '854x480', '640x360'];
  static const List<int> fpsOptions = [15, 25, 30, 60];

  String get resolutionLabel => '${width}x$height';
}

class LiveStats {
  final bool previewing;
  final bool streaming;
  final bool recording;
  final bool serverRunning;
  final bool ingestActive;
  final int serverClients;
  final int bitrateKbps;
  final int seconds;
  final String? error;
  final int framesIn;
  final String source;

  const LiveStats({
    this.previewing = false,
    this.streaming = false,
    this.recording = false,
    this.serverRunning = false,
    this.ingestActive = false,
    this.serverClients = 0,
    this.bitrateKbps = 0,
    this.seconds = 0,
    this.error,
    this.framesIn = 0,
    this.source = 'cam',
  });

  factory LiveStats.fromMap(Map<dynamic, dynamic> m) {
    final rawSource = m['source'] as String? ?? 'cam';
    return LiveStats(
      previewing: m['previewing'] as bool? ?? false,
      streaming: m['streaming'] as bool? ?? false,
      recording: m['recording'] as bool? ?? false,
      serverRunning: m['serverRunning'] as bool? ?? false,
      ingestActive: m['ingestActive'] as bool? ?? (rawSource == 'rtmp'),
      serverClients: (m['serverClients'] as num?)?.toInt() ?? 0,
      bitrateKbps: (m['bitrateKbps'] as num?)?.toInt() ?? 0,
      seconds: (m['seconds'] as num?)?.toInt() ?? 0,
      error: m['error'] as String?,
      framesIn: (m['framesIn'] as num?)?.toInt() ?? 0,
      source: rawSource == 'hdmi' ? 'hdmi' : 'cam',
    );
  }

  static const LiveStats empty = LiveStats();
}

String formatDuration(int seconds) {
  final h = seconds ~/ 3600;
  final m = (seconds % 3600) ~/ 60;
  final s = seconds % 60;
  String two(int v) => v.toString().padLeft(2, '0');
  return h > 0 ? '${two(h)}:${two(m)}:${two(s)}' : '${two(m)}:${two(s)}';
}
