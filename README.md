# WebMirror 2.0 — Hệ thống Thu thập & Lưu trữ Website Tĩnh (Java 21)

Đồ án môn **Lập trình mạng** triển khai **100% bằng Java 21**: xây dựng hệ thống Client–Server gồm REST API/SSE Server, Crawler BFS đồng thời theo lớp, SQLite WAL Checkpoint/Resume, HTTP Server duyệt bản sao cô lập origin, Kiểm chứng Offline 2 lớp, CLI đầy đủ và Giao diện desktop **Java Swing**.

---

## 1. Công nghệ & Phiên bản (`pom.xml`)

| Nhóm | Công nghệ / Thư viện | Phiên bản | Vai trò |
|---|---|---|---|
| Nền tảng & Build | Java (JDK 21+, `--release 21`) & Maven Wrapper (`mvnw.cmd`) | Java 21 / Shade 3.6.0 | Biên dịch và đóng gói runnable JAR `target\webmirror-2.0.0.jar` |
| HTTP Client / Server | `java.net.http.HttpClient` & `com.sun.net.httpserver.HttpServer` + Virtual Threads | Tích hợp JDK 21 | Tải HTTP/HTTPS Keep-Alive/TLS, phục vụ REST API/SSE và máy chủ mirror |
| Giao diện Desktop | Java Swing (MVC: `ui/client`, `ui/controller`, `ui/view`, `ui/component`) | Tích hợp JDK 21 | Giao diện đồ họa tiếng Việt kết nối REST + SSE |
| Phân tích HTML | `org.jsoup:jsoup` | `1.18.3` | Parse HTML5 DOM để trích xuất và viết lại liên kết |
| Phân tích CSS | `com.helger:ph-css` | `7.0.3` | Parse/serialize W3C CSS3 AST (`@import`, `url()`, inline `style`) |
| JSON | `jackson-databind` & `jackson-datatype-jsr310` | `2.18.2` | Tuần tự hóa DTO cho REST API, SSE, `manifest.json` và báo cáo |
| Lưu trữ & Checkpoint | `org.xerial:sqlite-jdbc` | `3.47.1.0` | SQLite WAL cho `jobs.sqlite` và `.webmirror_checkpoint.sqlite` (`raw_sources`) |
| Nhật ký (Logging) | `org.slf4j:slf4j-api` & `slf4j-simple` | `2.0.16` | Ghi log thống nhất trên console/ứng dụng |
| Kiểm chứng Lớp 2 | `com.microsoft.playwright:playwright` | `1.49.0` | Kiểm chứng trình duyệt headless cô lập origin (tùy chọn) |
| Kiểm thử tự động | `org.junit.jupiter:junit-jupiter` | `5.11.4` | 23 bài kiểm thử Unit, Integration, Advanced, Resilience & GUI |

> **Ghi chú kỹ thuật trung thực**: Ứng dụng sử dụng `java.net.http.HttpClient` và `com.sun.net.httpserver.HttpServer` chuẩn của JDK 21, không tự cài đặt giao thức HTTP/TCP/TLS trên `Socket`/`ServerSocket` thuần. Chi tiết phân tách giữa thuật toán tự xây dựng và thư viện bên thứ ba xem tại [docs/architecture.md](docs/architecture.md).

---

## 2. Hướng dẫn Chạy thủ công trên Windows (PowerShell)

Mở PowerShell tại thư mục gốc của dự án `WebMirror` và thực hiện theo nhu cầu:

1. **Kiểm tra môi trường JDK 21+**:
   ```powershell
   java -version
   ```
   *(Không cần cài Maven vì đã có sẵn `mvnw.cmd` và `.mvn/wrapper/`.)*

2. **Biên dịch và đóng gói runnable JAR** (`target\webmirror-2.0.0.jar`):
   ```powershell
   .\scripts\build.ps1
   # Hoặc dùng trực tiếp Maven Wrapper:
   .\mvnw.cmd package
   ```

3. **Chạy ứng dụng Desktop Java Swing** (tự khởi chạy REST API/SSE Server tại `127.0.0.1:8000` nếu chưa có):
   ```powershell
   .\scripts\run-app.ps1
   ```

4. **Chạy tách riêng Server và GUI Client** (mở 2 cửa sổ PowerShell):
   ```powershell
   # Cửa sổ 1 — REST API + SSE Server độc lập
   .\scripts\run-server.ps1

   # Cửa sổ 2 — Swing GUI kết nối tới Server đang chạy
   .\scripts\run-app.ps1 --api-url http://127.0.0.1:8000
   ```

5. **Chạy Website nguồn Fixture Demo** (`http://127.0.0.1:9000/`, phục vụ test/demo cục bộ không cần Internet):
   ```powershell
   .\scripts\run-demo.ps1
   ```

6. **Chạy các lệnh CLI** (`crawl`, `verify`, `serve`, `benchmark`):
   ```powershell
   .\scripts\run-cli.ps1 --help
   .\scripts\run-cli.ps1 crawl http://127.0.0.1:9000 -o .\var\mirrors\demo_cli --max-depth 2 --delay 0 --zip
   .\scripts\run-cli.ps1 verify .\var\mirrors\demo_cli --no-browser
   .\scripts\run-cli.ps1 serve .\var\mirrors\demo_cli --port 8080
   .\scripts\run-cli.ps1 benchmark
   ```

7. **Chạy toàn bộ 23 bài kiểm thử JUnit 5**:
   ```powershell
   .\scripts\test.ps1
   ```

8. ***(Tùy chọn)* Cài đặt Chromium cho Kiểm chứng Offline Lớp 2 (Playwright Java)**:
   ```powershell
   .\mvnw.cmd exec:java -e "-Dexec.mainClass=com.microsoft.playwright.CLI" "-Dexec.args=install chromium"
   ```
   > Nếu chưa cài Chromium, Kiểm chứng Lớp 1 (quét tĩnh HTML/CSS) vẫn chạy đầy đủ và báo cáo Lớp 2 sẽ ghi rõ trạng thái bỏ qua.

---

## 3. Phân biệt Mã nguồn, Dữ liệu Runtime (`var/`) và Sản phẩm Build (`target/`)

- **`src/`, `scripts/`, `docs/`, `examples/`, `pom.xml`, `mvnw*`**: Mã nguồn, cấu hình, script vận hành và tài liệu chính của dự án.
- **`var/` (Dữ liệu runtime — không phải mã nguồn)**: Lưu cơ sở dữ liệu tác vụ (`var/data/jobs.sqlite`), các bản sao website đã thu thập (`var/mirrors/`), tệp xuất ZIP (`var/exports/`) và log (`var/logs/`). **Không cần xóa thư mục này trong quy trình chạy thông thường** để giữ lại lịch sử tác vụ và bản sao đã thu thập.
- **`target/` (Sản phẩm build Maven — không phải mã nguồn)**: Chứa kết quả biên dịch và tệp thực thi `target/webmirror-2.0.0.jar` do Maven tạo ra. Không đặt tài liệu hoặc mã nguồn thủ công vào đây và không cần xóa thủ công khi chạy ứng dụng.

---

## 4. Cấu trúc thư mục dự án

```text
WebMirror/
├── pom.xml                           # Cấu hình Maven (Java 21, Shade runnable JAR)
├── mvnw, mvnw.cmd, .mvn/wrapper/     # Maven Wrapper
├── .gitignore, .editorconfig
├── README.md
├── src/
│   ├── main/
│   │   ├── java/vn/edu/webmirror/
│   │   │   ├── bootstrap/            # WebMirrorBootstrap (Entry point & lifecycle)
│   │   │   ├── config/               # AppConfig, CrawlConfig, ServeConfig
│   │   │   ├── model/                # ManifestEntry, CrawlStats, ManifestData, JobModels, ProgressEvent, VerifyModels, JsonUtil
│   │   │   ├── net/                  # UrlUtils, HttpDownloader, FetchResult, RobotsChecker
│   │   │   ├── crawl/                # WebMirrorCrawler, CrawlOutput, StartUrlRedirectError
│   │   │   ├── parse/                # HtmlParserUtil (jsoup), CssParserUtil (ph-css), SrcsetParser
│   │   │   ├── rewrite/              # LinkRewriter (2-phase CSS/HTML rewriter)
│   │   │   ├── storage/              # PathMapper (Windows-safe), FileStorage (.part + ZIP), ManifestWriter
│   │   │   ├── checkpoint/           # CheckpointStore (SQLite WAL + raw_sources)
│   │   │   ├── service/              # JobRegistry (SQLite WAL), JobManager, ApiException
│   │   │   ├── api/                  # WebMirrorApiServer (12 REST endpoints + SSE)
│   │   │   ├── server/               # MirrorHttpServer, MirrorServerPool, FixtureSiteServer
│   │   │   ├── verify/               # OfflineVerifier (Layer 1 Static + Layer 2 Playwright Java)
│   │   │   ├── cli/                  # WebMirrorCli, BenchmarkCommand
│   │   │   └── ui/
│   │   │       ├── client/           # ApiClient (REST + SSE client)
│   │   │       ├── controller/       # MirrorUiController (điều phối ngoài EDT)
│   │   │       ├── view/             # WebMirrorFrame (cửa sổ chính Java Swing)
│   │   │       └── component/        # JobListCellRenderer, ManifestTableModel, StatCardPanel
│   │   └── resources/
│   │       ├── application.properties
│   │       ├── logging.properties
│   │       └── simplelogger.properties
│   └── test/
│       ├── java/vn/edu/webmirror/    # 23 bài kiểm thử JUnit 5 (Unit, Integration, Advanced, Resilience & GUI)
│       └── resources/fixtures/       # sample-page.html
├── scripts/                          # build.ps1, test.ps1, run-app.ps1, run-server.ps1, run-cli.ps1, run-demo.ps1
├── docs/                             # Tài liệu cài đặt, kiến trúc, API, hướng dẫn, kiểm thử, demo, bảo vệ, chuyển đổi
├── examples/                         # application-example.properties
├── var/                              # Dữ liệu runtime (var/data, var/mirrors, var/exports, var/logs)
└── target/                           # Sản phẩm build Maven (webmirror-2.0.0.jar)
```

---

## 5. Tài liệu chi tiết trong `docs/`

- [Hướng dẫn cài đặt & chạy trên Windows](docs/setup-windows.md)
- [Kiến trúc hệ thống, Bản đồ tìm mã & Thuật toán cốt lõi](docs/architecture.md)
- [Đặc tả REST API & Server-Sent Events (SSE)](docs/api.md)
- [Hướng dẫn sử dụng Giao diện Swing & CLI](docs/user-guide.md)
- [Tài liệu Kiểm thử & Kết quả Benchmark](docs/testing.md)
- [Kịch bản Demo 5–10 phút](docs/demo-script.md)
- [Tài liệu Bảo vệ Đồ án Lập trình mạng](docs/defense-notes.md)
- [Bảng đối chiếu chuyển đổi sang Java & Di chuyển dữ liệu](docs/migration-java.md)
