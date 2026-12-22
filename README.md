# Live _Sucpro — LiveCast Pro (Flutter, APK + IPA)

Ứng dụng livestream: camera / HDMI (UVC) / nhận RTMP từ máy khác → lớp phủ (bàn tỉ số, chữ chạy,
logo, ảnh chèn, video PiP) → đẩy RTMP ra Facebook / YouTube / TikTok / server riêng.

- Package Android: `com.zaka.livecast`
- Bundle id iOS: `com.zaka.livecast`
- Tên hiển thị: `Live _Sucpro`
- Phiên bản: 1.2.0 (build 3)
- Không dùng plugin bên thứ ba: phần cứng (camera, encoder, RTMP) viết trực tiếp bằng
  Camera2/MediaCodec (Android) và AVFoundation/VideoToolbox (iOS).

## Cấu trúc

```
lib/                     Giao diện Flutter (màn hình chính + cài đặt + lớp phủ)
  core/live_types.dart   Model cấu hình & trạng thái
  core/live_bridge.dart  Cầu nối MethodChannel/EventChannel
  screens/               home_screen, settings_page, overlay_sheet
android/.../kotlin/com/zaka/livecast/
  rtmp/                  AMF0, chunk, publisher (đẩy đi), ingest server (nhận vào)
  media/                 Mã hoá/giải mã H.264 + AAC (MediaCodec)
  gl/                    OpenGL ES compose camera + lớp phủ + video PiP
  overlay/               Vẽ bàn tỉ số / chữ chạy / logo / ảnh
  camera/                Camera2 (tự nhận camera ngoài UVC nếu máy có driver)
  engine/                LiveEngine điều phối toàn bộ + ghi MP4
ios/Runner/
  Rtmp.swift             AMF0, chunk, publisher RTMP
  RtmpServer.swift       Nhận luồng RTMP vào (H.264/AAC)
  LiveCastEngine.swift   AVCapture → overlay → VTCompressionSession → RTMP
  OverlaySpec.swift      Vẽ lớp phủ bằng CoreGraphics
  LiveCastPlugin.swift   Flutter channel + PlatformView
```

## Build trên Codemagic (M2)

1. Đẩy toàn bộ thư mục này lên một repo GitHub (nhánh bất kỳ).
2. Trên Codemagic: **Add application** → chọn repo → chọn file `codemagic.yaml` có sẵn.
3. Chọn workflow:
   - `live-sucpro-both` → **APK + IPA** (cần Apple Developer + keystore Android)
   - `live-sucpro-unsigned-ipa` → IPA **không cần** tài khoản Apple (ký lại bằng Sideloadly/AltStore)
   - `live-sucpro-apk` → chỉ APK
4. Bấm **Start new build**.

### Ký ứng dụng

- **Android**: Codemagic → *Team settings → Code signing identities → Android keystore*,
  upload file `.keystore`, đặt reference name là `livecast_keystore` (khớp `android_signing`).
  Nếu chưa có: `keytool -genkey -v -keystore livecast.keystore -alias livecast -keyalg RSA -keysize 2048 -validity 10000`
- **iOS**: Codemagic → *Code signing identities → iOS certificates* + thêm App Store Connect API key,
  và tạo bundle id `com.zaka.livecast` trong Apple Developer. Workflow dùng `ad_hoc`; muốn đưa lên
  TestFlight/App Store thì đổi `distribution_type: app_store`.

## Build trên máy Mac của bạn

```bash
flutter pub get
flutter build apk --release          # ra build/app/outputs/flutter-apk/app-release.apk
cd ios && pod install && cd ..
flutter build ipa --release          # ra build/ios/ipa/*.ipa (cần signing)
```

Máy không có tài khoản Apple vẫn xuất được IPA chưa ký:

```bash
flutter build ios --release --no-codesign
cd build/ios/iphoneos && mkdir -p Payload && cp -r Runner.app Payload/ \
  && zip -qry Live_Sucpro_unsigned.ipa Payload
```

## Chức năng

| Nhóm | Nội dung |
|---|---|
| Màn hình chính | Mở app là thấy ngay khung hình full màn hình; trên/dưới chỉ 2 hàng nút |
| Hàng trên | trạng thái + kbps + thời gian, chip nguồn (CAM/HDMI/RTMP), ⚙ cài đặt, ✕ thoát |
| Hàng dưới | đổi camera, micro, LIVE/STOP, lớp phủ, ghi MP4 |
| Cài đặt (⚙) | URL RTMP, độ phân giải, fps, bitrate, hướng khung, âm thanh, tự kết nối lại, ghi bản sao, cổng nhận RTMP |
| Lớp phủ | bàn tỉ số (kéo + chụm 2 ngón để dời/phóng to), chữ chạy, logo, ảnh chèn, video PiP — mỗi thứ bật/tắt riêng |
| Nhận luồng | máy khác đẩy vào `rtmp://<IP-máy-này>:1935/live` (H.264 + AAC) |

## Giới hạn cần biết (nói thẳng)

1. **iOS không dùng được capture card HDMI/UVC** — iOS không hỗ trợ thiết bị USB video ngoài
   (trừ phần cứng MFi). Trên iOS chỉ có camera trong máy.
2. **Android + HDMI**: cần bộ UVC mà hệ điều hành nhận như camera ngoài (LENS_FACING_EXTERNAL).
   Máy không có driver UVC thì chip HDMI sẽ không lên hình.
3. **Nhận RTMP trên iOS**: luồng vào được giải mã và hiển thị, nhưng lớp phủ hiển thị dạng
   CALayer (không nung vào luồng đẩy ra). Trên Android lớp phủ được nung vào cả preview và luồng đẩy.
4. Mã này **chưa được build/ chạy thử trên máy thật** ở phía iOS (môi trường viết code không có
   Xcode). Phần lõi Android đã được biên dịch kiểm tra bằng kotlinc + android.jar. Lần build đầu
   trên Codemagic nếu báo lỗi, gửi log để sửa đúng chỗ.
5. RTMP vào chỉ nhận **H.264 + AAC**; nguồn HEVC/H.265 sẽ không giải mã được.
