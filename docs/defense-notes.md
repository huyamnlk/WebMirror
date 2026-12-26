# Tài liệu Bảo vệ Đồ án Lập trình mạng (`defense-notes.md`)

---

## 1. Giải thích các Cơ chế Lập trình mạng cốt lõi trong WebMirror Java

### 1.1. HTTP/HTTPS, TCP Keep-Alive, TLS và Tái sử dụng kết nối
- `HttpDownloader` khởi tạo một `java.net.http.HttpClient` duy nhất cho toàn bộ phiên thu thập, tận dụng connection pool HTTP/1.1 Keep-Alive của JDK để tái sử dụng kết nối TCP và phiên TLS giữa nhiều request tới cùng origin.
- **Kiểm tra chứng chỉ TLS**: sử dụng `SSLContext` mặc định của JDK để xác thực chuỗi chứng chỉ máy chủ; **không** dùng `TrustManager` bỏ qua kiểm tra chứng chỉ (no trust-all), và **không** retry khi gặp `SSLException`.
- *Ghi chú trung thực*: Hệ thống sử dụng `java.net.http.HttpClient` và `com.sun.net.httpserver.HttpServer` chuẩn của JDK 21, không tự cài đặt parser HTTP hay TLS trên `Socket`/`ServerSocket` thuần.

### 1.2. Timeout, Retry, Exponential Backoff, `Retry-After` và Rate Limiting
- **Timeout 2 tầng**:
  1. `connectTimeout` trên `HttpClient` và `timeout` trên `HttpRequest` giới hạn thời gian thiết lập kết nối và nhận response header.
  2. Watchdog `ScheduledExecutorService` trong `HttpDownloader` giám sát quá trình đọc `InputStream` body và đóng luồng nếu vượt quá ngưỡng thời gian hữu hạn.
- **Retry có chọn lọc**: chỉ retry khi gặp `IOException` tạm thời (ngoại trừ `SSLException`) hoặc mã HTTP `429, 500, 502, 503, 504`. Với HTTP `429`, ưu tiên đọc header `Retry-After` (hỗ trợ cả dạng số giây và RFC 1123 HTTP-date, giới hạn tối đa `30s`); các lỗi khác áp dụng exponential backoff `min(0.5 * 2^attempt, 10.0)` giây.
- **Rate-limiting theo host khi chạy đa luồng**: `hostNextAllowedNanos` được đồng bộ bằng khóa riêng, tính mốc thời gian kế tiếp cho từng hostname để nhiều worker chạy song song vẫn giữ đúng khoảng nghỉ `delay` (mặc định `0.2s`).

### 1.3. Kiểm soát Redirect từng bước & Chính sách `robots.txt`
- Đặt `HttpClient.Redirect.NEVER` và tự lặp tối đa `max_redirects=5` bước.
- Ở mỗi bước `301/302/303/307/308`, phân giải `Location` theo URL hiện tại, kiểm tra `scopeChecker(nextUrl)` **trước khi gửi request kế tiếp** và kiểm tra tập `visitedInChain` để chống vòng lặp.
- Nếu URL đầu vào (`depth=0`) redirect sang hostname khác -> dừng ngay với `StartUrlRedirectError`.
- Nếu redirect trong phạm vi trỏ tới URL đã tải -> tái sử dụng tệp cũ (`status="alias"`).
- `RobotsChecker` cache theo từng origin, kiểm tra scope khi `/robots.txt` redirect, áp dụng quy tắc: `404/410` -> cho phép; `401/403` -> chặn toàn origin; `2xx` -> phân tích `User-agent`/`Allow`/`Disallow` theo quy tắc khớp dài nhất (RFC 9309); lỗi mạng/`5xx` -> cho phép kèm cảnh báo.

### 1.4. Tải Streaming, Giới hạn dung lượng & Ghi tệp nguyên tử `.part`
- Đọc body qua `HttpResponse.BodyHandlers.ofInputStream()`, tự giải nén `gzip`/`deflate`.
- Kiểm tra `Content-Length` (nếu có) **và** đếm tổng số byte thực nhận theo từng khối 16 KiB. Ngay khi vượt `max_size_bytes` (mặc định 10 MiB), hủy stream và xóa tệp tạm `.part`.
- Ghi xong hoàn toàn mới đổi tên nguyên tử `.part -> tệp đích` bằng `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`.

### 1.5. Thread Pool, BFS theo lớp & Chống Race Condition
- `WebMirrorCrawler` sử dụng `Executors.newFixedThreadPool(config.getConcurrency())`.
- Hàng đợi HTML được tổ chức theo từng lớp độ sâu `depth = 0..max_depth`: chỉ khi toàn bộ batch ở lớp `d` hoàn tất mới chuyển sang lớp `d + 1`. Nhờ vậy tải song song **không bao giờ làm sai độ sâu ngắn nhất** từ trang chủ và đảm bảo giới hạn `max_pages` chính xác.

### 1.6. Server-Sent Events (SSE) & Swing Event Dispatch Thread (EDT)
- `WebMirrorApiServer` dùng `Executors.newVirtualThreadPerTaskExecutor()` (Java 21) để phục vụ các kết nối SSE dài hạn mà không làm nghẽn các request REST.
- Mỗi SSE subscriber dùng `ArrayBlockingQueue<>(256)` hữu hạn với thao tác đẩy không chặn (`offer`), gửi kèm backlog 40 sự kiện gần nhất và heartbeat `: keepalive\n\n` mỗi 10 giây.
- Phía Swing GUI (`MirrorUiController` + `ApiClient`), mọi kết nối HTTP/SSE đều chạy trên `ExecutorService` nền, và mọi cập nhật giao diện đều đi qua `SwingUtilities.invokeLater`.

### 1.7. SQLite WAL & Bảo toàn Nội dung gốc (`raw_sources`)
- Cả `var/data/jobs.sqlite` và `.webmirror_checkpoint.sqlite` đều bật `PRAGMA journal_mode=WAL;`.
- Bảng `raw_sources` lưu nội dung HTML/CSS gốc trước khi rewrite. Khi Resume hoặc Retry nhiều lần, Giai đoạn 2 luôn viết lại từ `raw_sources`, khắc phục triệt để lỗi rewrite chồng trên tệp đã sửa.

### 1.8. Cô lập Ngoại tuyến cho Website Hiện đại (SSR Hydration, Tài nguyên Lỗi Nguồn & Offline Runtime Guard)
- **Phân tách tài nguyên ngoài phạm vi (`skipped`) và tài nguyên chết từ máy chủ nguồn (`failed`)**:
  - Tài nguyên CDN ngoài phạm vi chưa được cấp phép vẫn giữ URL `http(s)://...` để `OfflineVerifier` cảnh báo trung thực.
  - Tài nguyên đã nằm trong phạm vi tải nhưng chính máy chủ gốc trả về `HTTP 404/410` hoặc chết kết nối (`ConnectException`) sau khi đã retry sẽ được `LinkRewriter` trung hòa an toàn (thay ảnh/nền bằng ảnh GIF 1×1 `data:` nội tuyến, loại bỏ rule `@font-face` hỏng hoàn toàn, lưu vết gốc vào `data-webmirror-failed-*`), giúp trình duyệt không phát sinh kết nối rò rỉ ra Internet khi xem ngoại tuyến.
- **Trích xuất & Khôi phục tĩnh dữ liệu SSR (`__NEXT_DATA__`)**: `HtmlParserUtil` quét cây JSON trạng thái SSR để tải đầy đủ ảnh bài viết/logo nhà xuất bản ẩn dưới placeholder `data:image/gif` + `opacity-0`, sau đó `LinkRewriter` điền trực tiếp đường dẫn cục bộ vào DOM tĩnh và đóng băng các gói JS Hydration/Tracker (`type="application/x-webmirror-inactive"` vẫn giữ nguyên `src` cục bộ để kiểm chứng tệp), ngăn React Hydration ném lỗi `#418/#425` và ghi đè ngược DOM cục bộ thành URL online.
- **Offline Runtime Guard**: Một script bảo vệ nhỏ ở đầu `<head>` cô lập các lệnh gọi runtime của JS (`fetch`, `XMLHttpRequest`, `navigator.sendBeacon`, `new Image()`, chèn `<script>`/`<iframe>` động) nếu đích đến nằm ngoài `window.location.origin`, trong khi giữ nguyên 100% hoạt động của tài nguyên và script cùng origin cục bộ.
