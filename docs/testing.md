# Tài liệu Kiểm thử & Kết quả Benchmark (`testing.md`)

Toàn bộ bộ kiểm thử của WebMirror sử dụng **JUnit 5** và chạy trên các HTTP server cục bộ (`FixtureSiteServer`, `MirrorHttpServer`, `WebMirrorApiServer`), không phụ thuộc kết nối Internet.

---

## 1. Cách chạy bộ kiểm thử

```powershell
.\scripts\test.ps1
# Hoặc trực tiếp bằng Maven Wrapper:
.\mvnw.cmd test
```

---

## 2. Danh mục 23 bài kiểm thử JUnit 5 đã thực thi

### 2.1. `WebMirrorUnitTest` (10 tests)
1. `testUrlNormalizationRules`: Chuẩn hóa scheme/host chữ thường, bỏ cổng mặc định `:80`/`:443`, giữ nguyên thứ tự query & percent-encoding, phân biệt trailing slash, tách `#fragment`.
2. `testResolveSpecialSchemesAndBaseHref`: Phân loại `mailto:`, `tel:`, `javascript:`, `data:`, `blob:`, `#fragment` và phân giải theo `<base href>`.
3. `testHostnameScopeAndAllowlist`: Kiểm tra chính xác hostname (không tự mở rộng sang subdomain) và allowlist CDN (kể cả wildcard `*` và `*.domain.com`).
4. `testLazyLoadedImagesParseAndRewrite`: Trích xuất và viết lại thuộc tính ảnh lazy-load (`data-src`, `data-original`, `data-lazy-src`, `data-srcset`).
5. `testParseSrcsetWithCommasInUrls`: Phân tích `srcset` chứa dấu phẩy trong URL (`/img/w_400,h_300/banner.png 400w`) và giữ descriptor.
6. `testPathMapperWindowsSafetyAndCollisions`: Kiểm tra ký tự cấm Windows, tên thiết bị dành riêng (`CON`, `nul.txt`), xung đột hoa/thường, xung đột query (`__q_<hash>`), xung đột tệp-thư mục, namespace `_external/<host>` và chặn path traversal.
7. `testCssParserRewriterAndClasspathFixtureResource`: Kiểm tra `ph-css` trích xuất & viết lại `@import`, `url(...)` trong `@media`, nạp `/fixtures/sample-page.html` từ test resources và đọc `AppConfig` (`application.properties`).
8. `testRetryAfterParsingAndConfigValidation`: Kiểm tra parse `Retry-After` và khác biệt validation giữa `CrawlConfig` (core `concurrency 1..32`) với API (`concurrency 1..16`).
9. `testMirrorHttpServerManifestRouteFallback`: Kiểm tra định tuyến fallback theo `manifest.json` (ánh xạ route sạch `.epi` / `-r12345.epi` sang tệp `.html` cục bộ và trang 404 thân thiện).
10. `testNextJsSsrJsonAssetExtractionHydrationAndFailedAssetNeutralization`: Kiểm tra trích xuất tài nguyên ảnh từ JSON SSR (`__NEXT_DATA__`), khôi phục ảnh placeholder `data:image/gif` + `opacity-0`, trung hòa tài nguyên chết từ nguồn gốc (`HTTP 404` trong HTML/CSS `@font-face`), đóng băng gói JS Hydration/Tracker và tiêm `Offline Runtime Guard`.

### 2.2. `WebMirrorIntegrationTest` (4 tests)
11. `testFullCrawlAndOfflineServing`: Kiểm thử end-to-end 10 yêu cầu cốt lõi trên `FixtureSiteServer` (BFS độ sâu 2 không tải cấp 3, chống trùng kiểm chứng qua bộ đếm request, redirect trong/ngoài phạm vi, query string, CSS `@import` + vòng lặp + font + ảnh, `srcset`, `<base href>`, gỡ SRI `integrity`, vô hiệu hóa Meta CSP, xử lý 404/binary/`robots.txt`, tắt server nguồn rồi phục vụ HTTP 200 qua `MirrorHttpServer`, chặn `403` cho `.webmirror_checkpoint.sqlite` và `%2e%2e`).
12. `testStartUrlRedirectOutOfScopeFailsClearly`: URL đầu vào redirect sang hostname khác phải ném `StartUrlRedirectError` rõ ràng.
13. `testRetryOn429RetryAfter`: Tự động retry thành công khi gặp HTTP `429` + `Retry-After`.
14. `testStreamingSizeLimitCleansUpPartFiles`: Ngắt stream khi vượt `max_size_bytes` và xóa sạch tệp tạm `.part`.

### 2.3. `WebMirrorAdvancedTest` (6 tests)
15. `testConcurrentBfsDedupDepthAndMaxPages`: Chạy song song 4 worker vẫn đảm bảo không tải trùng, giữ đúng độ sâu và giới hạn chính xác `max_pages`.
16. `testStopResumeAndMultipleRetriesDoNotCorruptMirror`: Dừng an toàn giữa chừng, Resume từ `.webmirror_checkpoint.sqlite`, sau đó chạy `retryFailed` nhiều lần liên tiếp — xác nhận bảng `raw_sources` giúp không làm hỏng liên kết hay `<base href>`.
17. `testRegressionExternalCdnReportRetryAndOfflineVerify`: Mô phỏng tài nguyên JS trên CDN ngoài miền -> báo cáo liệt kê URL + gợi ý `--allow-asset-host` + `OfflineVerifier` phát hiện tài nguyên ngoài mạng -> chạy `retryFailed` kèm allowlist CDN -> tải về `_external/localhost/...` và rewrite HTML -> tắt cả server nguồn & CDN -> `OfflineVerifier` đạt 100%.
18. `testFixtureSiteWithUpstream404PassesFullTwoLayerOfflineVerification`: Kiểm chứng đầy đủ cả 2 lớp (Lớp 1 Tĩnh + Lớp 2 Playwright Java) trên `FixtureSiteServer` có chứa tài nguyên `/assets/missing.png` (`HTTP 404`) -> đạt 100% với 0 rò rỉ mạng ngoài và 0 lỗi HTTP cục bộ.
19. `testZipExportExcludesCheckpointAndSensitiveFiles`: Xác nhận gói ZIP không chứa `.webmirror_checkpoint.sqlite`, `.env`, `.part`.
20. `testApiEndpointsSseValidationPersistenceAndMigratedMirrorDiscovery`: Kiểm chứng toàn bộ REST API, tự động phát hiện bản sao có sẵn trong `var/mirrors`, phục hồi job `running` bị kẹt khi restart, trả `400`/`404`, nhận luồng sự kiện **SSE thực tế** qua `ApiClient`, mở mirror cô lập origin và xuất ZIP/Markdown/JSON.

### 2.4. `WebMirrorResilienceAndGuiTest` (3 tests)
21. `testRobots403BlocksAndRobotsOutOfScopeRedirectWarns`: `/robots.txt` trả `403` chặn thu thập origin; `/robots.txt` redirect ra ngoài phạm vi không đi theo và ghi cảnh báo.
22. `testConcurrentMutationReturns409AndSseReconnectsOnDisconnect`: Gửi thao tác thay đổi khi job đang chạy trả HTTP `409 Conflict`; khi server ngắt đột ngột, `ApiClient` tự chuyển trạng thái `reconnecting`.
23. `testSwingGuiSmokeInstantiationAndCleanup`: Khởi tạo và đóng `WebMirrorFrame` trên Swing EDT không lỗi, đồng thời xác nhận không tắt server độc lập (`ownedServer == null`).

---

## 3. Kết quả Thí nghiệm Benchmark Thực tế (`.\scripts\run-cli.ps1 benchmark`)

- **Điều kiện đo**: 1 trang HTML + 16 ảnh PNG trên `127.0.0.1`, độ trễ giả lập `50 ms/request`, `delay=0.0s`, `respect_robots=false`.
- **Kết quả đo thực tế trên máy**:
  - `concurrency = 1` (tuần tự): **1.610 giây** (`html=1, assets=16`)
  - `concurrency = 4` (song song): **0.385 giây** (`html=1, assets=16`)
- **Nhận xét**: Tải song song 4 luồng với `ExecutorService` và connection pooling của `HttpClient` giúp tăng tốc **~4,18 lần** khi có độ trễ mạng 50 ms/request.
