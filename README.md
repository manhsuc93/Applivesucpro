# Live _Sucpro — LiveCast Pro

Ứng dụng Flutter livestream. Package Android và Bundle ID iOS: `com.zaka.livecast`.
Phiên bản hiện tại: `1.2.0+3`.

## Build trên Codemagic

Đưa **toàn bộ nội dung bên trong thư mục `livecast_sucpro`** lên thư mục gốc (root) của repository GitHub. File `codemagic.yaml` phải nằm ngay ở root.

### Workflow nên chạy lần đầu

Chọn `live-sucpro-both-test`:

- Build APK Android để thử nghiệm (dùng debug signing nếu chưa có keystore).
- Build iOS và đóng gói IPA chưa ký.
- Không tham chiếu `livecast_keystore`, vì vậy không còn lỗi thiếu keystore trong workflow này.

### Các workflow còn lại

- `live-sucpro-apk`: chỉ build APK thử nghiệm, không yêu cầu keystore.
- `live-sucpro-apk-signed`: chỉ dùng sau khi đã upload keystore lên Codemagic với Reference name chính xác là `livecast_keystore`.
- `live-sucpro-ios-unsigned`: chỉ build IPA chưa ký.

## Android signing

APK từ workflow thử nghiệm có thể cài để kiểm tra, nhưng đang dùng debug signing. Không dùng debug key để phát hành lâu dài hoặc cập nhật bản đã phát hành bằng một khóa khác.

Muốn có APK release ký ổn định:
1. Tạo hoặc dùng lại keystore Android mà bạn sở hữu.
2. Giữ một bản sao an toàn của keystore và mật khẩu.
3. Upload keystore trong Codemagic → Team settings → Code signing identities → Android keystores.
4. Đặt Reference name là `livecast_keystore`.
5. Chạy workflow `live-sucpro-apk-signed`.

Không đưa keystore, mật khẩu hoặc `key.properties` vào repository công khai.

## iOS và Apple ID miễn phí

Workflow iOS hiện tạo **IPA chưa ký**. Đây là gói build để lưu trữ/xử lý ký tiếp, không thể cài trực tiếp lên iPhone.

Để cài trên iPhone thật, ứng dụng cần được ký bằng chứng chỉ và provisioning profile hợp lệ. Apple Developer Program trả phí là yêu cầu cho quy trình ký/phân phối tiêu chuẩn của Codemagic (ví dụ Ad Hoc, TestFlight hoặc App Store). Apple ID miễn phí không biến IPA chưa ký thành IPA cài trực tiếp được; giới hạn Personal Team cần được xử lý riêng qua Xcode trên máy Mac và việc ký thử nghiệm có thời hạn.

## Những chỉnh sửa trong bản này

- Bỏ tham chiếu keystore bắt buộc khỏi workflow build thử nghiệm.
- Sửa thứ tự khai báo `plugins` trong `android/app/build.gradle`.
- Thêm `scripts/ensure_gradle_wrapper.sh` để tạo Gradle Wrapper 8.12 trên máy Codemagic khi source ZIP bị thiếu `gradlew` và `gradle-wrapper.jar`.
- Gradle tự chọn debug signing nếu chưa có release keystore; tự dùng biến `CM_KEYSTORE_*` khi workflow ký Android được bật.
- Bỏ yêu cầu ký Ad Hoc và App Store Connect API key khỏi workflow iOS thử nghiệm.
- Nâng iOS Deployment Target từ 12.0 lên 13.0 để phù hợp Flutter 3.35.5.

## Lưu ý kiểm thử

Tôi đã kiểm tra cấu trúc file và tính hợp lệ cú pháp YAML. Môi trường hiện tại không có Flutter SDK, Android SDK hoặc Xcode, vì vậy chưa thể chạy build thực tế. Nếu Codemagic báo lỗi tiếp theo, gửi toàn bộ log build (đặc biệt phần đầu tiên có `[!]`, `FAILURE` hoặc `error:`) để xác định lỗi compile/native cụ thể.
