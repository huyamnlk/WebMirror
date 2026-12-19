# Bảng Đối chiếu Chuyển đổi sang Java & Di chuyển Dữ liệu (`migration-java.md`)

Tài liệu đối chiếu toàn bộ chức năng từ bản gốc Python/FastAPI/React sang bản **Java 21 duy nhất tại root**, cách bảo toàn dữ liệu người dùng và bằng chứng kiểm thử.

---

## 1. Bảng đối chiếu chức năng: Bản cũ → Bản Java (`vn.edu.webmirror.*`) → Kiểm thử JUnit 5

| STT | Thành phần Python / React cũ | Lớp Java thay thế (`src/main/java/vn/edu/webmirror/...`) | Kiểm thử JUnit 5 chứng minh (`src/test/java/vn/edu/webmirror/...`) |
|---|---|---|---|
| 1 | `webmirror/config.py` (`CrawlConfig`, `ServeConfig`) | `config.AppConfig`, `config.CrawlConfig`, `config.ServeConfig` | `WebMirrorUnitTest.testRetryAfterParsingAndConfigValidation`, `testCssParserRewriterAndClasspathFixtureResource` |
| 2 | `webmirror/url_utils.py` (chuẩn hóa URL, scheme, `<base href>`, scope) | `net.UrlUtils` | `WebMirrorUnitTest.testUrlNormalizationRules`, `testResolveSpecialSchemesAndBaseHref`, `testHostnameScopeAndAllowlist` |
| 3 | `webmirror/storage.py` (`PathMapper`, Windows safety, `.part` atomic, ZIP) | `storage.PathMapper`, `storage.FileStorage` | `WebMirrorUnitTest.testPathMapperWindowsSafetyAndCollisions`, `WebMirrorAdvancedTest.testZipExportExcludesCheckpointAndSensitiveFiles` |
| 4 | `webmirror/parsers.py` (BS4 HTML, `srcset`, `tinycss2` CSS) | `parse.HtmlParserUtil` (jsoup), `parse.CssParserUtil` (ph-css), `parse.SrcsetParser` | `WebMirrorUnitTest.testParseSrcsetWithCommasInUrls`, `testCssParserRewriterAndClasspathFixtureResource`, `WebMirrorIntegrationTest.testFullCrawlAndOfflineServing` |
| 5 | `webmirror/downloader.py` (`requests.Session`, manual redirect, retry/429, `Retry-After`, `robots.txt`, streaming) | `net.HttpDownloader`, `net.RobotsChecker`, `net.FetchResult` | `WebMirrorIntegrationTest.testRetryOn429RetryAfter`, `testStreamingSizeLimitCleansUpPartFiles`, `testStartUrlRedirectOutOfScopeFailsClearly`, `WebMirrorResilienceAndGuiTest.testRobots403BlocksAndRobotsOutOfScopeRedirectWarns` |
| 6 | `webmirror/rewriter.py` (2-phase rewrite CSS/HTML, fragment, `srcset`, gỡ `<base>`, gỡ SRI `integrity`, vô hiệu hóa Meta CSP) | `rewrite.LinkRewriter` | `WebMirrorIntegrationTest.testFullCrawlAndOfflineServing`, `WebMirrorAdvancedTest.testStopResumeAndMultipleRetriesDoNotCorruptMirror` |
| 7 | `webmirror/crawler.py` (BFS theo lớp đồng thời, dedup, `max_pages`, stop/resume/retry) | `crawl.WebMirrorCrawler`, `crawl.CrawlOutput`, `crawl.StartUrlRedirectError` | `WebMirrorIntegrationTest.testFullCrawlAndOfflineServing`, `WebMirrorAdvancedTest.testConcurrentBfsDedupDepthAndMaxPages`, `testStopResumeAndMultipleRetriesDoNotCorruptMirror` |
| 8 | `webmirror/manifest.py` (`manifest.json`, `link_graph`, `suggested_allow_asset_hosts`, báo cáo) | `model.ManifestData`, `model.ManifestEntry`, `model.CrawlStats`, `storage.ManifestWriter` | `WebMirrorIntegrationTest.testFullCrawlAndOfflineServing`, `WebMirrorAdvancedTest.testRegressionExternalCdnReportRetryAndOfflineVerify` |
| 9 | `webmirror/checkpoint.py` (SQLite WAL checkpoint) | `checkpoint.CheckpointStore` (SQLite JDBC WAL + `raw_sources`) | `WebMirrorAdvancedTest.testStopResumeAndMultipleRetriesDoNotCorruptMirror` |
| 10 | `webmirror/server.py` (HTTP server phục vụ bản sao) | `server.MirrorHttpServer`, `server.MirrorServerPool` | `WebMirrorIntegrationTest.testFullCrawlAndOfflineServing`, `WebMirrorAdvancedTest.testApiEndpointsSseValidationPersistenceAndMigratedMirrorDiscovery` |
| 11 | `webmirror/verifier.py` (Kiểm chứng offline Lớp 1 tĩnh + Lớp 2 Playwright) | `verify.OfflineVerifier` (jsoup + ph-css + Playwright Java) | `WebMirrorAdvancedTest.testRegressionExternalCdnReportRetryAndOfflineVerify` |
| 12 | `webmirror/api.py` (FastAPI 12 endpoint, `JobRegistry`, `JobManager`, SSE) | `service.JobRegistry`, `service.JobManager`, `service.ApiException`, `api.WebMirrorApiServer` | `WebMirrorAdvancedTest.testApiEndpointsSseValidationPersistenceAndMigratedMirrorDiscovery`, `WebMirrorResilienceAndGuiTest.testConcurrentMutationReturns409AndSseReconnectsOnDisconnect` |
| 13 | `webmirror/cli.py` & `webmirror/__main__.py` | `bootstrap.WebMirrorBootstrap`, `cli.WebMirrorCli`, `cli.BenchmarkCommand` | Đã kiểm chứng thực tế qua `target/webmirror-2.0.0.jar` |
| 14 | `frontend/src/App.tsx` (React + TypeScript + Vite) | `ui.client.ApiClient`, `ui.controller.MirrorUiController`, `ui.view.WebMirrorFrame`, `ui.component.*` | `WebMirrorResilienceAndGuiTest.testSwingGuiSmokeInstantiationAndCleanup` |
| 15 | `fixtures/demo_server.py` & `fixtures/benchmark.py` | `server.FixtureSiteServer`, `cli.BenchmarkCommand` | Dùng trực tiếp trong toàn bộ Integration/Advanced tests & lệnh `benchmark` |

---

## 2. Di chuyển & Bảo toàn Dữ liệu Người dùng sang `var/`

Trước khi xóa mã nguồn Python/React cũ, toàn bộ dữ liệu người dùng hiện có đã được kiểm kê và di chuyển an toàn vào `var/`:
- `data/jobs.sqlite` -> `var/data/jobs.sqlite`
- `demo_mirror/` (bản sao `http://127.0.0.1:9000/`, 8 HTML, 14 tài nguyên) -> `var/mirrors/demo_mirror/`
- `mirror_books/` (bản sao `https://books.toscrape.com/`, 20 HTML, 306 tài nguyên) -> `var/mirrors/mirror_books/`
- `JobManager.discoverUnregisteredMirrors()` và `JobRegistry.relocateMirrorPaths()` tự động phát hiện và đăng ký cả `demo_mirror` lẫn `mirror_books` vào `var/data/jobs.sqlite` ngay khi khởi động server/GUI, đồng thời tự động tính toán `suggested_allow_asset_hosts` (`ajax.googleapis.com` cho `mirror_books`) từ `manifest.json` cũ.

---

## 3. Danh sách Thành phần Cũ Đã Xóa Triệt để

Đã xóa hoàn toàn khỏi workspace (không giữ trong thư mục tạm hay backup, giữ nguyên `.git/`):
- `webmirror/` (toàn bộ mã Python cũ)
- `tests/` (test pytest Python cũ)
- `fixtures/` (fixture/benchmark Python cũ)
- `.venv/` & `.pytest_cache/` (môi trường ảo và cache Python)
- `frontend/` (toàn bộ mã React/TypeScript/Vite và `node_modules`)
- `requirements.txt`, `pyproject.toml`, `start-backend.ps1`, `start-frontend.ps1`, `HUONG_DAN_CHAY_WINDOWS.md`
- `java/` (thư mục con tạm thời sau khi đã đưa dự án Maven chuẩn lên root)
- `docs/PROMPT_ANTIGRAVITY_JAVA.md`, `docs/bao_ve_do_an.md`, `docs/demo_script.md` (đã thay bằng bộ 8 tài liệu chuẩn trong `docs/`)
