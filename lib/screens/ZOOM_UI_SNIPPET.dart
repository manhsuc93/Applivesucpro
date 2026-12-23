// Chèn đoạn này vào _HomeScreenState trong lib/screens/home_screen.dart:
double _zoom = 1.0;
bool _showZoomSlider = false;

// Trong _bottomBar (hoặc Stack phía trên _bottomBar):
// Nút Zoom hiển thị mức hiện tại (1.0x .. 5.0x):
OutlinedButton.icon(
  onPressed: () => setState(() => _showZoomSlider = !_showZoomSlider),
  icon: const Icon(Icons.zoom_in, size: 18),
  label: Text('${_zoom.toStringAsFixed(1)}x'),
)

// Khi _showZoomSlider == true, hiển thị thanh trượt:
if (_showZoomSlider)
  Container(
    padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
    decoration: BoxDecoration(
      color: Colors.black87,
      borderRadius: BorderRadius.circular(12),
    ),
    child: Row(
      children: [
        const Text('1.0x', style: TextStyle(color: Colors.white70, fontSize: 12)),
        Expanded(
          child: Slider(
            value: _zoom,
            min: 1.0,
            max: 5.0,
            divisions: 40,
            label: '${_zoom.toStringAsFixed(1)}x',
            onChanged: (v) async {
              setState(() => _zoom = v);
              await _bridge.setZoom(v);
            },
          ),
        ),
        const Text('5.0x', style: TextStyle(color: Colors.white70, fontSize: 12)),
      ],
    ),
  ),
