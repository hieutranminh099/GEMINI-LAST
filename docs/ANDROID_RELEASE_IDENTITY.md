# Định danh Android và ký APK

Thông tin tham chiếu dưới đây được xác minh từ APK sửa phim dài trên **BlueStacks App Player 2**, dựng từ commit `145fe45c530ff73d4038527afaefb2fe1be84d62` của PR #2. SHA-256 của APK cài trên máy ảo khớp với tệp đã dựng.

| Thuộc tính | Giá trị |
| --- | --- |
| applicationId bản release | `com.gemini.ocr` |
| versionName tham chiếu | `1.8.18` |
| versionCode tham chiếu | `43` |
| SHA-1 chứng chỉ ký, dùng để đối chiếu OAuth Android | `72:1B:8E:F2:95:19:BB:BA:22:B9:3A:79:CE:26:82:8D:8F:8D:4F:7B` |
| SHA-256 chứng chỉ ký | `2a9adb35393a3dd3019fa14ace25725fe43513aa32162d760b3c6ce200ff423e` |
| SHA-256 tệp APK tham chiếu | `d27338574acbc23c552c37b8ac7eb64f293c9ca657299c3ce94d13e2d29a60c2` |

SHA-1 và SHA-256 của **chứng chỉ** nhận diện người ký. SHA-256 của **tệp APK** dùng để kiểm tra tính toàn vẹn của đúng bản dựng. APK mới sẽ có mã băm tệp riêng. Các dấu vân tay công khai không thể dùng để ký APK.

## Codex Cloud

- Dựng APK release chưa ký với `applicationId = "com.gemini.ocr"` và không thêm hậu tố vào bản bàn giao.
- Giữ quyền Internet, luồng xác thực và phạm vi Drive hiện có. OAuth Android hiện được đăng ký theo cặp tên gói và SHA-1 chứng chỉ. APK debug cài song song có định danh khác chỉ dùng để kiểm thử ngoại tuyến khi chưa có cấu hình OAuth tương ứng.
- Bàn giao commit, versionName, versionCode, lệnh build và SHA-256 của APK chưa ký. Nếu có artifact phù hợp, đính kèm APK và tệp kiểm tra SHA-256. Khóa ký và mật khẩu ký được quản lý trên máy local.

## Máy local

1. Đối chiếu package, versionCode và chứng chỉ của ứng dụng thực cài. Nếu máy đã cài bản mới hơn mốc trên, dựa vào phiên bản thực tế để giữ đường cập nhật hợp lệ.
2. Ký APK release bằng khóa ký hiện có của dự án. Xác minh với `apksigner verify --print-certs <apk>` và kiểm tra tên gói, versionCode bằng `aapt dump badging <apk>`.
3. Chỉ cài cập nhật tại chỗ khi tên gói và cả hai dấu vân tay chứng chỉ khớp. Đối chiếu SHA-256 APK sau ký với APK thực cài, rồi xác minh dữ liệu cũ và kết nối Drive trên đúng máy ảo.
