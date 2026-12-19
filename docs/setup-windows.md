# Hướng dẫn Cài đặt & Chạy trên Windows (`setup-windows.md`)

Tài liệu hướng dẫn thiết lập và chạy **WebMirror 2.0 (Java 21)** trên một máy Windows mới chỉ có JDK.

---

## 1. Điều kiện tiên quyết

1. **JDK 21 trở lên** (đã kiểm chứng trên JDK 22.0.2, biên dịch với `--release 21`).
   Kiểm tra trong PowerShell:
   ```powershell
   java -version
   ```
2. **Không cần cài sẵn Apache Maven** — dự án đi kèm `mvnw.cmd` và `.mvn\wrapper\`.
3. **Không cần Python, Node.js, npm hay Vite** — toàn bộ hệ thống là một dự án Java duy nhất.

---

## 2. Build và Đóng gói lần đầu

Mở PowerShell tại thư mục gốc của dự án `WebMirror`:

```powershell
# Chạy kiểm thử và đóng gói runnable JAR
.\mvnw.cmd test package
# Hoặc gọi script (chạy được từ bất kỳ thư mục hiện hành nào):
.\scripts\build.ps1
```

Tệp JAR thực thi độc lập sẽ được tạo tại: `target\webmirror-2.0.0.jar`.

### Cài đặt Chromium cho Kiểm chứng Offline Lớp 2 (Tùy chọn)
Nếu muốn chạy kiểm chứng trình duyệt tự động Lớp 2 bằng Playwright Java:
```powershell
.\mvnw.cmd exec:java -e "-Dexec.mainClass=com.microsoft.playwright.CLI" "-Dexec.args=install chromium"
```
> Nếu không cài, Lớp 1 (kiểm tra tĩnh HTML/CSS) vẫn hoạt động đầy đủ và báo cáo Lớp 2 sẽ ghi rõ lý do bỏ qua.

---

## 3. Các chế độ khởi chạy

### 3.1. Chế độ tích hợp (1 lệnh mở cả Server nội bộ và Swing GUI)
```powershell
.\scripts\run-app.ps1
# Hoặc:
java "-Dfile.encoding=UTF-8" -jar target\webmirror-2.0.0.jar gui
```
- Nếu `127.0.0.1:8000` chưa có server, GUI tự bật `WebMirrorApiServer` trong cùng tiến trình.
- Khi đóng cửa sổ GUI, server do GUI bật sẽ tự dừng an toàn.

### 3.2. Chế độ tách rời Server và Client GUI
- **Cửa sổ 1 (REST API + SSE Server)**:
  ```powershell
  .\scripts\run-server.ps1
  ```
- **Cửa sổ 2 (Swing GUI kết nối vào Server độc lập)**:
  ```powershell
  .\scripts\run-app.ps1 --api-url http://127.0.0.1:8000
  ```
  > Khi đóng GUI ở chế độ này, Server độc lập ở Cửa sổ 1 vẫn giữ nguyên hoạt động.

### 3.3. Chế độ CLI & Demo Server
```powershell
# Khởi chạy website nguồn demo tại http://127.0.0.1:9000/
.\scripts\run-demo.ps1

# Thu thập website bằng CLI
.\scripts\run-cli.ps1 crawl http://127.0.0.1:9000 -o .\var\mirrors\demo_cli --max-depth 2 --delay 0 --zip
```

---

## 4. Cấu hình & Thư mục dữ liệu `var/`

Mặc định ứng dụng đọc cấu hình từ `/application.properties` (có thể ghi đè qua `-Dwebmirror.config=./examples/application-example.properties` hoặc `-Dwebmirror.api.port=8001`):
- `var/data/jobs.sqlite`: Cơ sở dữ liệu SQLite WAL lưu danh sách tác vụ.
- `var/mirrors/<tên_bản_sao>/`: Thư mục chứa từng bản sao website, `manifest.json` và `.webmirror_checkpoint.sqlite`.
- `var/exports/`: Thư mục lưu các tệp `.zip` xuất ra.
- `var/logs/`: Thư mục dành cho tệp nhật ký khi cần ghi log ra đĩa.
