# Kịch bản Demo Đồ án 5–10 Phút (`demo-script.md`)

Kịch bản sử dụng **Fixture Demo Server cục bộ** viết bằng Java tích hợp trong JAR, đảm bảo buổi bảo vệ ổn định 100%, không phụ thuộc tốc độ Wi-Fi phòng học.

---

## Chuẩn bị trước giờ demo (30 giây)
Mở sẵn 2 cửa sổ PowerShell tại thư mục gốc `WebMirror`:
- **Cửa sổ 1**: Chạy Website nguồn demo (`.\scripts\run-demo.ps1`).
- **Cửa sổ 2**: Chạy ứng dụng desktop Java Swing (`.\scripts\run-app.ps1`).

---

## Diễn biến Demo (7 phút)

### 0:00 – 1:00 | Giới thiệu bài toán & Kiến trúc Client–Server Java 21
- Trình bày mục tiêu: thu thập website tĩnh theo BFS độ sâu tối đa 2, cùng hostname, tải tài nguyên phụ thuộc và viết lại liên kết 2 giai đoạn để duyệt ngoại tuyến.
- Nhấn mạnh kiến trúc **100% Java 21**: Swing GUI Client (`ui/`) kết nối qua REST API + SSE tới `WebMirrorApiServer` (`127.0.0.1:8000`), quản lý `WebMirrorCrawler` đa luồng và SQLite WAL.
- Tại **Cửa sổ 1**, khởi chạy website nguồn fixture:
  ```powershell
  .\scripts\run-demo.ps1
  ```
- Mở nhanh `http://127.0.0.1:9000/` trên trình duyệt để giảng viên thấy website nguồn có trang cấp 0–3, CSS `@import` lồng nhau và vòng lặp, font WOFF2, `srcset` chứa dấu phẩy, `<base href>`, SRI `integrity`, Meta CSP, query string, redirect trong/ngoài phạm vi, tài nguyên 404 và `robots.txt`.

### 1:00 – 2:30 | Chạy Giao diện Java Swing & Theo dõi Tiến độ SSE
- Tại **Cửa sổ 2**, khởi chạy giao diện desktop:
  ```powershell
  .\scripts\run-app.ps1
  ```
- Chỉ cho giảng viên thấy trong **Lịch sử tác vụ** bên trái đã tự động nhận diện cả hai bản sao dữ liệu thực tế `demo_mirror` và `mirror_books` trong `var/mirrors/`.
- Nhập URL `http://127.0.0.1:9000`, tên bản sao `demo_bao_ve`, giữ `max_depth=2`, `concurrency=4`, `delay=0.0`, bấm **Bắt đầu thu thập**.
- Quan sát trực tiếp trên giao diện:
  - Nhãn `SSE: Đã kết nối` ở góc trên bên phải.
  - Các giai đoạn chuyển lần lượt: `Thu thập HTML (BFS)` -> `Tải tài nguyên` -> `Viết lại liên kết` -> `Đã tải xong`.
  - Các thẻ thống kê thực tế và tab **Nhật ký thời gian thực (SSE)**.
  - Tab **Cây BFS (Độ sâu 0–2)** xác nhận chỉ tải cấp 0, 1, 2 và không tải trang cấp 3 (`/level3/too-deep.html`).
  - Tab **Bảng URL / Manifest** với bộ lọc trạng thái (`failed` cho `missing.png`, `skipped` cho `/external-redir`, `/download/sample.bin`, `/blocked-by-robots.html`, `alias` cho `/old-page`).

### 2:30 – 4:00 | Tắt Server nguồn, Mở bản sao Cô lập Origin & Kiểm chứng Offline
- Quay lại **Cửa sổ 1** và nhấn **`Ctrl + C`** để tắt hoàn toàn website nguồn (`127.0.0.1:9000`).
- Trên giao diện Swing, bấm **Mở bản sao local**:
  - Server khởi tạo `MirrorHttpServer` tại một cổng riêng `http://127.0.0.1:<ephemeral_port>/` (tách biệt với cổng `8000` của API) và mở trình duyệt.
  - Duyệt các trang Cấp 1 (`Giới thiệu`, `Mục 2` giữ `#section-2`, `Base Href Demo`, `Tìm kiếm trang 1/2`), Cấp 2 (`Chi tiết`). Di chuột lên liên kết Cấp 3 để thấy nó giữ nguyên URL trực tuyến gốc.
- Chọn bản sao `mirror_books` trong danh sách bên trái -> chỉ ra khung cảnh báo màu vàng tự động phát hiện tệp `jquery.min.js` trên CDN `ajax.googleapis.com` bị bỏ qua và tự điền gợi ý `ajax.googleapis.com` vào ô **Bổ sung CDN allowlist**.
- Bấm **Kiểm chứng offline** (chế độ *Chỉ kiểm tra tĩnh* hoặc *Đầy đủ*) -> xem báo cáo ở tab **Kiểm chứng Offline**, sau đó bấm **Xuất ZIP** và **Lưu báo cáo MD**.

### 4:00 – 5:30 | Chạy Bộ Kiểm thử JUnit 5 & Thí nghiệm Benchmark
- Chạy lệnh:
  ```powershell
  .\scripts\test.ps1
  .\scripts\run-cli.ps1 benchmark
  ```
- Chỉ ra **19/19 kịch bản JUnit 5 pass** và kết quả benchmark `concurrency=4` nhanh hơn ~4 lần so với `concurrency=1`.

### 5:30 – 7:00 | Tổng kết & Trả lời câu hỏi vấn đáp
- Trình bày trung thực việc sử dụng `HttpClient` và `HttpServer` của JDK 21 cùng giới hạn đối với SPA/JavaScript động.
