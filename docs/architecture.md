# Kiến trúc Hệ thống & Phân tách Trách nhiệm (`architecture.md`)

---

## 1. Sơ đồ Kiến trúc Client–Server

```mermaid
flowchart LR
    subgraph Client ["Swing Desktop Client (ui/)"]
        VIEW["WebMirrorFrame\n(ui/view + ui/component)"]
        CTRL["MirrorUiController\n(ui/controller - Background Executor)"]
        CL["ApiClient\n(ui/client - HttpClient + SSE Parser)"]
        VIEW --> CTRL --> CL
    end

    subgraph Server ["Java Backend Server (api/ + service/)"]
        API["WebMirrorApiServer\nHttpServer 127.0.0.1:8000\n(Virtual Threads)"]
        MGR["JobManager\n(service/)"]
        REG["JobRegistry\n(service/ - SQLite WAL)"]
        API --> MGR --> REG
    end

    subgraph Core ["Core Engine (crawl/ + net/ + parse/ + rewrite/ + storage/ + verify/)"]
        CR["WebMirrorCrawler\n(BFS theo lớp, ExecutorService)"]
        DL["HttpDownloader + RobotsChecker"]
        PR["HtmlParserUtil (jsoup)\nCssParserUtil (ph-css)\nSrcsetParser"]
        RW["LinkRewriter\n(Giai đoạn 2 từ raw_sources)"]
        CP["CheckpointStore\n(SQLite WAL + raw_sources)"]
        ST["PathMapper + FileStorage + ManifestWriter"]
        VF["OfflineVerifier\n(Tĩnh + Playwright Java)"]
        MS["MirrorServerPool + MirrorHttpServer\n127.0.0.1:<ephemeral_port>"]
    end

    CL -- "REST JSON" --> API
    API -- "SSE (text/event-stream)" --> CL
    MGR --> CR
    MGR --> VF
    MGR --> MS
    CR --> DL
    CR --> PR
    CR --> RW
    CR --> CP
    CR --> ST
```

---

## 2. Phân tách Trách nhiệm theo Package (`vn.edu.webmirror.*`)

| Package | Lớp | Trách nhiệm |
|---|---|---|
| `bootstrap` | `WebMirrorBootstrap` | Điểm vào `main`, nạp cấu hình logging và chuyển quyền điều khiển cho CLI. |
| `config` | `AppConfig`, `CrawlConfig`, `ServeConfig` | Đọc `application.properties`, chuẩn hóa đường dẫn `var/*` và kiểm tra tính hợp lệ cấu hình crawl. |
| `model` | `ManifestEntry`, `CrawlStats`, `ManifestData`, `JobModels`, `ProgressEvent`, `VerifyModels`, `JsonUtil` | Các DTO bất biến/POJO khớp schema JSON giữa Crawler, SQLite, REST API, SSE và GUI. |
| `net` | `UrlUtils`, `HttpDownloader`, `FetchResult`, `RobotsChecker` | Chuẩn hóa URL, connection reuse, TLS, manual redirect có kiểm tra scope, retry/429 `Retry-After`, rate-limit theo host, streaming giới hạn byte và `robots.txt`. |
| `parse` | `HtmlParserUtil`, `CssParserUtil`, `SrcsetParser` | Trích xuất liên kết/tài nguyên từ HTML (jsoup), CSS AST (ph-css) và `srcset`. |
| `rewrite` | `LinkRewriter` | Viết lại liên kết giai đoạn 2 sang đường dẫn tương đối cục bộ, giữ `#fragment`, gỡ `<base>`, gỡ SRI `integrity`, vô hiệu hóa Meta CSP. |
| `storage` | `PathMapper`, `FileStorage`, `ManifestWriter` | Cấp phát đường dẫn an toàn Windows, chống traversal/symlink, ghi nguyên tử `.part`, đóng gói ZIP sạch, tạo `manifest.json`. |
| `checkpoint` | `CheckpointStore` | Lưu hàng đợi BFS, ánh xạ URL, kết quả tải và bản gốc `raw_sources` trong SQLite WAL. |
| `crawl` | `WebMirrorCrawler`, `CrawlOutput`, `StartUrlRedirectError` | Điều phối BFS theo lớp đồng thời, dừng an toàn, resume, retry mục lỗi và rewrite. |
| `service` | `JobRegistry`, `JobManager`, `ApiException` | Quản lý vòng đời job bền vững, tự khám phá bản sao trong `var/mirrors`, phục hồi job bị ngắt khi restart, khóa chống xung đột (HTTP 409) và fan-out SSE. |
| `api` | `WebMirrorApiServer` | Định tuyến HTTP, chuyển đổi JSON DTO, trả mã lỗi 400/404/409 và phát luồng SSE. |
| `server` | `MirrorHttpServer`, `MirrorServerPool`, `FixtureSiteServer` | Phục vụ bản sao tĩnh cô lập origin (chặn file nội bộ) và phục vụ website nguồn demo. |
| `verify` | `OfflineVerifier` | Kiểm chứng offline Lớp 1 (tĩnh) và Lớp 2 (Playwright Java, chặn mạng ngoài). |
| `cli` | `WebMirrorCli`, `BenchmarkCommand` | Xử lý tham số dòng lệnh và chạy benchmark đo hiệu năng. |
| `ui.client` | `ApiClient` | Gửi request REST và phân tích dòng/message stream SSE kèm tự động reconnect. |
| `ui.controller` | `MirrorUiController` | Chạy tác vụ mạng trên `ExecutorService` nền, đẩy cập nhật về EDT và dọn tài nguyên khi đóng cửa sổ. |
| `ui.view` | `WebMirrorFrame` | Giao diện chính Java Swing tiếng Việt. |
| `ui.component` | `JobListCellRenderer`, `ManifestTableModel`, `StatCardPanel` | Các thành phần hiển thị bảng, danh sách và thẻ thống kê. |

- **Không có phụ thuộc ngược**: Tầng `crawl`, `net`, `parse`, `rewrite`, `storage`, `checkpoint`, `service` hoàn toàn không import `javax.swing.*` hay `ui.*`.
- **Tách biệt GUI và Database**: `ui.*` chỉ giao tiếp với server qua `ApiClient` (HTTP REST + SSE), không truy cập trực tiếp SQLite hay gọi `WebMirrorCrawler`.

---

## 3. Bản đồ Tìm Mã nguồn Nhanh theo Chức năng

| Bạn muốn tìm / nâng cấp khu vực nào? | File / Class phụ trách chính |
|---|---|
| Điểm vào chương trình & cấu hình UTF-8 / Logging | `src/main/java/vn/edu/webmirror/bootstrap/WebMirrorBootstrap.java` |
| Tham số CLI (`gui`, `api`, `crawl`, `serve`, `verify`, `demo-server`, `benchmark`) | `src/main/java/vn/edu/webmirror/cli/WebMirrorCli.java`, `BenchmarkCommand.java` |
| Đọc `application.properties`, đường dẫn `var/*` & kiểm tra tham số | `src/main/java/vn/edu/webmirror/config/AppConfig.java`, `CrawlConfig.java`, `ServeConfig.java` |
| Giao diện Desktop Java Swing (cửa sổ, bảng, thẻ thống kê) | `src/main/java/vn/edu/webmirror/ui/view/WebMirrorFrame.java`, `ui/component/*` |
| Điều phối GUI ngoài EDT & gọi REST/SSE | `src/main/java/vn/edu/webmirror/ui/controller/MirrorUiController.java`, `ui/client/ApiClient.java` |
| REST API endpoints & luồng SSE (`127.0.0.1:8000`) | `src/main/java/vn/edu/webmirror/api/WebMirrorApiServer.java` |
| Vòng đời tác vụ, khóa chống xung đột (HTTP 409) & lưu `jobs.sqlite` | `src/main/java/vn/edu/webmirror/service/JobManager.java`, `JobRegistry.java` |
| Vòng lặp BFS theo lớp, worker pool, stop/resume/retry | `src/main/java/vn/edu/webmirror/crawl/WebMirrorCrawler.java` |
| Tải HTTP/HTTPS, redirect, retry/backoff, rate-limit & `robots.txt` | `src/main/java/vn/edu/webmirror/net/HttpDownloader.java`, `RobotsChecker.java`, `UrlUtils.java` |
| Phân tích HTML, CSS AST và thuộc tính `srcset` | `src/main/java/vn/edu/webmirror/parse/HtmlParserUtil.java`, `CssParserUtil.java`, `SrcsetParser.java` |
| Viết lại liên kết 2 giai đoạn sang đường dẫn tương đối cục bộ | `src/main/java/vn/edu/webmirror/rewrite/LinkRewriter.java` |
| Ánh xạ đường dẫn an toàn Windows, ghi nguyên tử `.part`, ZIP & `manifest.json` | `src/main/java/vn/edu/webmirror/storage/PathMapper.java`, `FileStorage.java`, `ManifestWriter.java` |
| SQLite WAL checkpoint & bảo toàn `raw_sources` | `src/main/java/vn/edu/webmirror/checkpoint/CheckpointStore.java` |
| Phục vụ bản sao tĩnh cô lập origin & website mẫu Demo (`127.0.0.1:9000`) | `src/main/java/vn/edu/webmirror/server/MirrorHttpServer.java`, `MirrorServerPool.java`, `FixtureSiteServer.java` |
| Kiểm chứng offline 2 lớp (quét tĩnh & Playwright) | `src/main/java/vn/edu/webmirror/verify/OfflineVerifier.java` |
| Bộ kiểm thử tự động JUnit 5 | `src/test/java/vn/edu/webmirror/WebMirror*Test.java` |

---

## 4. Thuật toán Cốt lõi & Phân tách với Thư viện Bên thứ ba

### 4.1. Các thuật toán do dự án tự cài đặt

1. **BFS theo từng lớp độ sâu (`WebMirrorCrawler`)**: Hàng đợi HTML được tách theo từng mức `depth = 0..maxDepth` (`Map<Integer, Deque<HtmlTask>>`). Toàn bộ batch ở độ sâu `d` phải xử lý xong trước khi chuyển sang `d + 1`, nhờ đó chạy song song không bao giờ làm sai độ sâu ngắn nhất từ trang chủ và đảm bảo giới hạn `maxPages` chính xác.
2. **Xử lý song song có giới hạn & khử trùng URL (`WebMirrorCrawler`)**: Dùng `Executors.newFixedThreadPool(concurrency)` kết hợp các tập đồng bộ `scheduledHtml`, `scheduledAssets` và bảng `urlToLocal`/`aliasMap` bảo vệ bằng khóa nội bộ để mỗi URL chuẩn hóa chỉ được xếp hàng và tải một lần.
3. **Chuẩn hóa URL, kiểm tra phạm vi hostname & điều khiển redirect từng bước (`UrlUtils`, `HttpDownloader`)**:
   - Đưa scheme/host về chữ thường, bỏ cổng mặc định `:80`/`:443`, tách `#fragment` khỏi khóa tải (nhưng giữ lại khi rewrite), giữ nguyên thứ tự query string và percent-encoding.
   - Kiểm tra khớp chính xác hostname cho HTML (`isSameHostname`) và mở rộng theo allowlist CDN cho tài nguyên (`isAllowedAssetHost`).
   - Đặt `HttpClient.Redirect.NEVER`, tự lặp tối đa `maxRedirects` (mặc định `5`) bước cho mã `301/302/303/307/308`, kiểm tra phạm vi trước khi gửi hop kế tiếp và dùng tập `visitedInChain` chống vòng lặp; nếu URL gốc ở `depth=0` redirect ra ngoài phạm vi sẽ ném `StartUrlRedirectError`.
4. **Retry có chọn lọc, `Retry-After` & Exponential Backoff (`HttpDownloader`)**: Chỉ retry cho lỗi mạng tạm thời (`IOException`, trừ `SSLException`) hoặc mã HTTP `429, 500, 502, 503, 504`. Khi gặp `429`, ưu tiên đọc header `Retry-After` (hỗ trợ số giây và HTTP-date, trần tối đa `30s`); các trường hợp khác chờ theo hàm mũ `min(0.5 * 2^attempt, 10.0)` giây. Kèm watchdog `ScheduledExecutorService` giám sát timeout đọc body stream.
5. **Giới hạn tốc độ theo hostname & kiểm tra `robots.txt` (`HttpDownloader`, `RobotsChecker`)**:
   - Đồng bộ mốc thời gian `hostNextAllowedNanos` theo từng hostname để nhiều worker chạy song song vẫn giữ khoảng nghỉ `delaySeconds` tối thiểu giữa 2 request cùng host.
   - Cache chính sách `robots.txt` theo từng origin, kiểm tra phạm vi khi `robots.txt` redirect và áp dụng quy tắc: `404/410` cho phép, `401/403` chặn toàn origin, `2xx` phân tích `User-agent`/`Allow`/`Disallow` theo khớp tiền tố dài nhất, lỗi mạng/`5xx` cho phép kèm cảnh báo.
6. **Phân tích `srcset` & Viết lại liên kết 2 giai đoạn (`SrcsetParser`, `LinkRewriter`)**:
   - `SrcsetParser` tự cài đặt bộ quét ký tự theo đặc tả HTML để xử lý an toàn cả URL có chứa dấu phẩy (ví dụ `banner-400,w.png 400w`) và bảo toàn descriptor.
   - Giai đoạn 1 tải HTML/CSS (bao gồm cả trích xuất ảnh/font/CSS từ dữ liệu trạng thái JSON SSR như `<script id="__NEXT_DATA__">`) và lưu bản gốc vào bảng `raw_sources`; Giai đoạn 2 (`LinkRewriter`) tính đường dẫn tương đối POSIX (`computeRelativeLink`), chỉ trỏ cục bộ tới URL có trong `urlToLocal`, giữ `#fragment`, giữ URL ngoài phạm vi bị bỏ qua (`skipped`) ở dạng tuyệt đối để kiểm chứng phát hiện đúng, trung hòa an toàn tài nguyên trong phạm vi nhưng chết từ máy chủ nguồn (`failed`: HTTP 404/ConnectException) bằng data URI / thuộc tính đánh dấu để không rò rỉ request ra Internet, khôi phục tĩnh ảnh SSR lazy-load, đóng băng gói JS Hydration/Tracker gây ghi đè DOM cục bộ, tiêm lớp bảo vệ `Offline Runtime Guard`, gỡ `<base href>`, gỡ `integrity` (SRI) trên `<link>` CSS nội bộ và vô hiệu hóa `<meta http-equiv="Content-Security-Policy">`.
7. **Ánh xạ đường dẫn an toàn Windows, phát hiện xung đột & ghi tệp nguyên tử (`PathMapper`, `FileStorage`)**:
   - Lọc ký tự cấm Windows, đổi tên thiết bị dành riêng (`CON`, `NUL`, `COM1..9`, `LPT1..9`), cắt ngắn đoạn quá `100` ký tự kèm mã băm SHA-256 rút gọn, tách namespace `_external/<host>` cho CDN, chống xung đột hoa/thường (`usedFilesLower`/`usedDirsLower`), xung đột query (`__q_<hash>`), xung đột tệp–thư mục và chặn path traversal.
   - Ghi dữ liệu qua tệp tạm `*.part` rồi đổi tên nguyên tử (`ATOMIC_MOVE` + `REPLACE_EXISTING`), dọn `.part` ngay khi lỗi hoặc vượt `maxSizeBytes`; đóng gói ZIP loại trừ tệp nội bộ (`.webmirror_checkpoint.sqlite*`, `.part`, `.env`, `.git`).
8. **Checkpoint SQLite WAL để Stop / Resume / Retry (`CheckpointStore`)**: Lưu `html_queue`, `asset_queue`, `url_map`, `manifest_entries`, `edges` và `raw_sources` trong `.webmirror_checkpoint.sqlite` ở chế độ `PRAGMA journal_mode=WAL;`. Nhờ `raw_sources`, các lần `resume` hoặc `retry-failed` luôn rewrite từ nguồn gốc, không bị hỏng do rewrite chồng.
9. **Kiểm chứng Offline 2 lớp (`OfflineVerifier`)**:
   - **Lớp 1 (Tĩnh)**: Quét toàn bộ tệp HTML/CSS trong bản sao, phân loại tệp cục bộ bị thiếu, tài nguyên còn trỏ ra Internet, liên kết điều hướng gãy và liên kết ngoài phạm vi.
   - **Lớp 2 (Trình duyệt)**: Dựng `MirrorHttpServer` localhost cô lập origin, mở từng trang bằng Playwright và chặn mọi request thoát khỏi origin cục bộ để phát hiện rò rỉ mạng, lỗi HTTP cục bộ và lỗi Console/Page.

### 4.2. Phân biệt phần dự án tự viết và chức năng thư viện / JDK cung cấp

| Thành phần | Thư viện / Nền tảng (`pom.xml`) | Phần thư viện cung cấp | Phần mã nguồn WebMirror tự xây dựng |
|---|---|---|---|
| Giao tiếp HTTP/HTTPS & Server | JDK 21 (`java.net.http.HttpClient`, `com.sun.net.httpserver.HttpServer`, Virtual Threads) | Socket TCP, TLS/chứng chỉ mặc định, Keep-Alive connection pool, parse giao thức HTTP/1.1, luồng ảo | Điều khiển redirect thủ công có kiểm tra scope, retry/backoff/`Retry-After`, rate-limit theo host, streaming cắt giới hạn byte, định tuyến REST + SSE backlog/heartbeat, máy chủ mirror chặn file nội bộ |
| Phân tích HTML | `org.jsoup:jsoup:1.18.3` | Parse chuỗi HTML5 thành cây DOM và serialize lại HTML | Quy tắc trích xuất link/tài nguyên (`a`, `link[rel]`, `script`, `img`, `source`, `video`, `<base>`, `<style>`, `style="..."`), phân loại tài nguyên và logic rewrite 2 giai đoạn |
| Phân tích CSS | `com.helger:ph-css:7.0.3` | Parse CSS3 thành AST/Visitor (`CSSReader`, `CSSVisitor`, `CSSWriter`) | Thu thập đệ quy `@import` chống vòng lặp, phân giải URL theo file CSS gốc và thay thế URI cục bộ trong stylesheet & inline style |
| Tuần tự hóa JSON | `com.fasterxml.jackson.core:jackson-databind:2.18.2` + `jackson-datatype-jsr310:2.18.2` | Chuyển đổi đối tượng Java ↔ JSON và kiểu thời gian `java.time` | Định nghĩa DTO (`model/*`), schema `manifest.json`, báo cáo kiểm chứng và payload REST/SSE |
| Cơ sở dữ liệu cục bộ | `org.xerial:sqlite-jdbc:3.47.1.0` | Trình điều khiển JDBC và engine lưu trữ SQLite | Schema `jobs.sqlite` & `.webmirror_checkpoint.sqlite`, quản lý giao dịch WAL, cơ chế phục hồi job kẹt và bảo toàn `raw_sources` |
| Giao diện Desktop | JDK 21 Java Swing (`javax.swing.*`) | Hệ thống cửa sổ, widget bảng/danh sách/tab và Event Dispatch Thread | Kiến trúc MVC (`ui/view`, `ui/controller`, `ui/client`, `ui/component`), đồng bộ SSE thời gian thực ngoài EDT |
| Kiểm chứng trình duyệt | `com.microsoft.playwright:playwright:1.49.0` | Điều khiển Chromium headless và hook chặn request mạng | Kịch bản kiểm chứng cô lập origin, bộ lọc yêu cầu ngoài mạng và tổng hợp báo cáo JSON/Markdown |
| Nhật ký & Kiểm thử | `org.slf4j:slf4j-api/slf4j-simple:2.0.16`, `org.junit.jupiter:junit-jupiter:5.11.4` | API ghi log và runner chạy test | 19 kịch bản kiểm thử đơn vị, tích hợp, phục hồi lỗi và GUI smoke test trên server cục bộ |
