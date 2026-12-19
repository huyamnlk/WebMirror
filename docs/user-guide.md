# Hướng dẫn Sử dụng Giao diện Swing & CLI (`user-guide.md`)

---

## 1. Sử dụng Giao diện Desktop Java Swing (`WebMirrorFrame`)

Khởi chạy giao diện:
```powershell
.\scripts\run-app.ps1
```

### 1.1. Khung bên trái — Tạo tác vụ & Lịch sử tác vụ
- **URL trang chủ**: Nhập URL bắt đầu (`http://` hoặc `https://`), ví dụ `http://127.0.0.1:9000` hoặc `https://books.toscrape.com`.
- **Tên bản sao (tùy chọn)**: Tên thư mục lưu trong `var/mirrors/` (hệ thống tự lọc ký tự không hợp lệ và gắn hậu tố mã job ngắn).
- **Thông số thu thập**:
  - **Độ sâu tối đa (`0..5`)**: Mặc định `2`.
  - **Đồng thời (`1..16`)**: Số luồng tải song song, mặc định `4`.
  - **Timeout (giây)**: Mặc định `15.0`.
  - **Số lần retry**: Mặc định `3`.
  - **Delay/host (giây)**: Khoảng nghỉ tối thiểu giữa hai request tới cùng hostname, mặc định `0.2`.
  - **Giới hạn trang HTML**: Mặc định `100`.
  - **Giới hạn tệp (MiB)**: Mặc định `10` MiB.
  - **Tôn trọng `robots.txt`**: Mặc định bật.
  - **CDN allowlist**: Danh sách hostname CDN ngoài miền được phép tải tài nguyên (cách nhau dấu phẩy, ví dụ `ajax.googleapis.com`).
- **Lịch sử tác vụ**: Hiển thị toàn bộ các tác vụ đã tạo trong `var/data/jobs.sqlite` cũng như các bản sao sẵn có trong `var/mirrors/` (như `demo_mirror`, `mirror_books`).

### 1.2. Khung bên phải — Giám sát SSE, Điều khiển & Kiểm chứng
- **Thẻ thống kê thực tế**: Đã tìm thấy, Đã xử lý, Chờ/Đang tải, HTML/Tài nguyên, Trùng đã tránh, Lỗi/Bỏ qua, Dung lượng, Thời gian.
- **Nút điều khiển (tự động khóa/mở theo trạng thái job)**:
  - **Dừng an toàn**: Ngừng xếp thêm URL, hoàn tất request đang dở và lưu checkpoint SQLite.
  - **Tiếp tục (Resume)**: Khôi phục hàng đợi từ checkpoint khi tác vụ ở trạng thái `stopped`.
  - **Mở bản sao local**: Bật HTTP server cô lập origin tại `127.0.0.1:<ephemeral_port>` và mở trình duyệt mặc định.
  - **Kiểm chứng offline**: Chạy Lớp 1 (quét tĩnh HTML/CSS) và tùy chọn Lớp 2 (Playwright Java).
  - **Xuất ZIP / Lưu báo cáo MD / Lưu báo cáo JSON**: Hộp thoại lưu tệp trực tiếp ra đĩa.
- **Khung cảnh báo tài nguyên lỗi / CDN**: Khi hoàn tất mà còn tài nguyên CSS/JS/ảnh/font bị lỗi hoặc ngoài phạm vi hostname, khung cảnh báo tự điền gợi ý CDN (`suggested_allow_asset_hosts`) để bạn bấm **Thử lại mục lỗi & Viết lại liên kết**.
- **4 Tab chi tiết**:
  1. **Bảng URL / Manifest**: Tìm kiếm theo từ khóa và lọc theo trạng thái (`Tất cả`, `downloaded`, `failed`, `skipped`, `alias`).
  2. **Nhật ký thời gian thực (SSE)**: Hiển thị luồng sự kiện trực tiếp từ server.
  3. **Kiểm chứng Offline**: Kết quả chi tiết Lớp 1 & Lớp 2.
  4. **Cây BFS (Độ sâu 0–2)**: Phân nhóm các trang HTML đã tải theo từng lớp độ sâu BFS.

---

## 2. Sử dụng Giao diện Dòng lệnh (CLI)

```powershell
# Xem hướng dẫn tổng quát
.\scripts\run-cli.ps1 --help

# 1. Thu thập website từ dòng lệnh
.\scripts\run-cli.ps1 crawl http://127.0.0.1:9000 -o .\var\mirrors\cli_demo --max-depth 2 --concurrency 4 --delay 0 --zip

# 2. Tiếp tục tác vụ đã dừng từ checkpoint SQLite
.\scripts\run-cli.ps1 crawl http://127.0.0.1:9000 -o .\var\mirrors\cli_demo --resume

# 3. Thử lại mục lỗi kèm bổ sung hostname CDN và viết lại liên kết
.\scripts\run-cli.ps1 crawl https://books.toscrape.com -o .\var\mirrors\mirror_books --retry-failed --allow-asset-host ajax.googleapis.com

# 4. Kiểm chứng bản sao offline
.\scripts\run-cli.ps1 verify .\var\mirrors\cli_demo --no-browser

# 5. Mở HTTP server cục bộ duyệt bản sao
.\scripts\run-cli.ps1 serve .\var\mirrors\cli_demo --host 127.0.0.1 --port 8080

# 6. Chạy thí nghiệm đo hiệu năng (concurrency=1 vs concurrency=4)
.\scripts\run-cli.ps1 benchmark
```
