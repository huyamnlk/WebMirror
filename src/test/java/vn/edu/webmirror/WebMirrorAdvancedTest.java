package vn.edu.webmirror;

import com.sun.net.httpserver.HttpServer;
import vn.edu.webmirror.api.WebMirrorApiServer;
import vn.edu.webmirror.checkpoint.CheckpointStore;
import vn.edu.webmirror.config.CrawlConfig;
import vn.edu.webmirror.crawl.CrawlOutput;
import vn.edu.webmirror.crawl.WebMirrorCrawler;
import vn.edu.webmirror.model.JobModels;
import vn.edu.webmirror.model.ProgressEvent;
import vn.edu.webmirror.server.FixtureSiteServer;
import vn.edu.webmirror.service.JobRegistry;
import vn.edu.webmirror.storage.FileStorage;
import vn.edu.webmirror.storage.ManifestWriter;
import vn.edu.webmirror.ui.client.ApiClient;
import vn.edu.webmirror.verify.OfflineVerifier;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Kiểm thử nâng cao:
 * - Concurrency BFS & max_pages chính xác
 * - SQLite Stop/Resume + không hỏng bản sao khi resume/retry nhiều lần
 * - Regression CDN allowlist + retry + rewrite + OfflineVerifier
 * - ZIP loại trừ tệp nội bộ
 * - REST API validation (400/404/409), phục hồi job running, tự động khám phá bản sao sẵn có trong var/mirrors, SSE thật
 */
class WebMirrorAdvancedTest {
    private FixtureSiteServer fixture;

    @BeforeEach
    void setUp() throws Exception {
        fixture = new FixtureSiteServer("127.0.0.1", 0);
        fixture.start();
    }

    @AfterEach
    void tearDown() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void testConcurrentBfsDedupDepthAndMaxPages(@TempDir Path tmpDir) {
        Path outDir = tmpDir.resolve("mirror_concurrent");
        CrawlConfig cfg = CrawlConfig.builder(fixture.getBaseUrl(), outDir)
                .maxDepth(2)
                .concurrency(4)
                .delaySeconds(0.0)
                .build();
        CrawlOutput res = new WebMirrorCrawler(cfg).run();
        assertFalse(res.stopped());
        assertEquals(0, fixture.getRequestCount("/level3/too-deep.html"));
        assertEquals(1, fixture.getRequestCount("/"));
        assertEquals(1, fixture.getRequestCount("/level1/about.html"));
        assertEquals(1, fixture.getRequestCount("/assets/css/main.css"));
        assertEquals(1, fixture.getRequestCount("/assets/img/logo.png"));

        Path outMax = tmpDir.resolve("mirror_maxpages");
        CrawlConfig maxCfg = CrawlConfig.builder(fixture.getBaseUrl(), outMax)
                .maxDepth(2)
                .concurrency(4)
                .maxPages(3)
                .delaySeconds(0.0)
                .build();
        CrawlOutput maxRes = new WebMirrorCrawler(maxCfg).run();
        assertEquals(3, maxRes.stats().htmlDownloaded);
    }

    @Test
    void testStopResumeAndMultipleRetriesDoNotCorruptMirror(@TempDir Path tmpDir) throws Exception {
        Path outDir = tmpDir.resolve("mirror_resume");
        AtomicBoolean stopFlag = new AtomicBoolean(false);

        CrawlConfig cfg = CrawlConfig.builder(fixture.getBaseUrl(), outDir)
                .maxDepth(2)
                .concurrency(1)
                .delaySeconds(0.0)
                .build();

        CrawlOutput first = new WebMirrorCrawler(cfg, stopFlag, ev -> {
            if ("item".equals(ev.type) && ev.htmlDownloaded != null && ev.htmlDownloaded >= 1) {
                stopFlag.set(true);
            }
        }).run();

        assertTrue(first.stopped());
        assertTrue(Files.isRegularFile(outDir.resolve(CheckpointStore.CHECKPOINT_FILENAME)));
        assertTrue(first.stats().htmlDownloaded < 5);

        CrawlOutput second = new WebMirrorCrawler(cfg).run(true, false);
        assertFalse(second.stopped());
        assertTrue(second.urlToLocal().containsKey(fixture.getBaseUrl() + "/level1/detail.html"));
        assertTrue(Files.isRegularFile(outDir.resolve("assets/css/main.css")));
        assertEquals(1, fixture.getRequestCount("/"));

        new WebMirrorCrawler(cfg).run(false, true);
        new WebMirrorCrawler(cfg).run(false, true);

        Document baseDoc = Jsoup.parse(Files.readString(outDir.resolve("level1/base-demo.html")));
        assertNull(baseDoc.selectFirst("base"));
        assertEquals("detail.html#top", baseDoc.selectFirst("a[href]").attr("href"));

        Document indexDoc = Jsoup.parse(Files.readString(outDir.resolve("index.html")));
        assertTrue(indexDoc.select("a[href]").stream().anyMatch(a -> "level1/about.html#section-2".equals(a.attr("href"))));
    }

    @Test
    void testRegressionExternalCdnReportRetryAndOfflineVerify(@TempDir Path tmpDir) throws Exception {
        HttpServer cdnSrv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cdnSrv.createContext("/", ex -> {
            try {
                if ("/lib/jquery.min.js".equals(ex.getRequestURI().getPath())) {
                    ex.getResponseHeaders().set("Content-Type", "application/javascript");
                    ex.sendResponseHeaders(200, FixtureSiteServer.SAMPLE_JS.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(FixtureSiteServer.SAMPLE_JS); }
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
            } finally {
                ex.close();
            }
        });
        cdnSrv.start();
        int cdnPort = cdnSrv.getAddress().getPort();
        String cdnJsUrl = "http://localhost:" + cdnPort + "/lib/jquery.min.js";

        HttpServer originSrv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originSrv.createContext("/", ex -> {
            try {
                String p = ex.getRequestURI().getPath();
                if ("/".equals(p)) {
                    byte[] html = ("<!DOCTYPE html><html><head><meta charset='utf-8'><title>CDN Test</title></head>"
                            + "<body><h1>Demo</h1><img src='/logo.png'>"
                            + "<a href='https://outside.invalid/page'>Link ngoài</a>"
                            + "<script src='" + cdnJsUrl + "'></script></body></html>").getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                    ex.sendResponseHeaders(200, html.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(html); }
                } else if ("/logo.png".equals(p)) {
                    ex.getResponseHeaders().set("Content-Type", "image/png");
                    ex.sendResponseHeaders(200, FixtureSiteServer.SAMPLE_PNG.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(FixtureSiteServer.SAMPLE_PNG); }
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
            } finally {
                ex.close();
            }
        });
        originSrv.start();
        int originPort = originSrv.getAddress().getPort();

        try {
            Path outDir = tmpDir.resolve("mirror_cdn");
            CrawlConfig cfg1 = CrawlConfig.builder("http://127.0.0.1:" + originPort + "/", outDir)
                    .maxDepth(0)
                    .concurrency(2)
                    .delaySeconds(0.0)
                    .build();
            CrawlOutput res1 = new WebMirrorCrawler(cfg1).run();
            assertEquals(List.of("localhost"), ManifestWriter.collectSuggestedCdnHosts(res1.entries(), "127.0.0.1"));

            String reportText = ManifestWriter.formatSummaryReport(res1.startUrl(), outDir, res1.stats(), res1.entries());
            assertTrue(reportText.contains(cdnJsUrl));
            assertTrue(reportText.contains("--allow-asset-host localhost"));

            OfflineVerifier.VerifyOutput v1 = OfflineVerifier.verifyMirrorOffline(outDir, false, 5, 10000);
            assertTrue(Files.isRegularFile(v1.jsonPath()) && Files.isRegularFile(v1.mdPath()));
            assertFalse(v1.report().passedOfflineAssets);
            assertEquals(1, v1.report().staticResult.externalAssetUrls.size());
            assertEquals(cdnJsUrl, v1.report().staticResult.externalAssetUrls.get(0).reference);
            assertEquals(1, v1.report().staticResult.externalNavigationLinks.size());

            CrawlConfig cfg2 = CrawlConfig.builder("http://127.0.0.1:" + originPort + "/", outDir)
                    .maxDepth(0)
                    .concurrency(2)
                    .delaySeconds(0.0)
                    .allowedAssetHosts(Set.of("localhost"))
                    .build();
            CrawlOutput res2 = new WebMirrorCrawler(cfg2).run(false, true);
            assertTrue(res2.urlToLocal().containsKey(cdnJsUrl));
            assertTrue(res2.urlToLocal().get(cdnJsUrl).startsWith("_external/localhost"));

            originSrv.stop(0);
            cdnSrv.stop(0);

            OfflineVerifier.VerifyOutput v2 = OfflineVerifier.verifyMirrorOffline(outDir, false, 5, 10000);
            assertTrue(v2.report().passedOfflineAssets);
            assertEquals(0, v2.report().staticResult.externalAssetUrls.size());
            assertEquals(0, v2.report().staticResult.missingLocalAssets.size());
        } finally {
            originSrv.stop(0);
            cdnSrv.stop(0);
        }
    }

    @Test
    void testFixtureSiteWithUpstream404PassesFullTwoLayerOfflineVerification(@TempDir Path tmpDir) throws Exception {
        Path outDir = tmpDir.resolve("fixture_verified");
        CrawlConfig cfg = CrawlConfig.builder(fixture.getBaseUrl(), outDir)
                .maxDepth(2)
                .concurrency(4)
                .delaySeconds(0.0)
                .build();
        CrawlOutput crawlOut = new WebMirrorCrawler(cfg).run();
        assertFalse(crawlOut.stopped());

        // Kiểm chứng cả Lớp 1 (Static) và Lớp 2 (Playwright nếu Chromium khả dụng) ngay cả khi nguồn có /assets/missing.png (HTTP 404)
        OfflineVerifier.VerifyOutput verifyOut = OfflineVerifier.verifyMirrorOffline(outDir, true, 10, 10000);
        assertEquals(0, verifyOut.report().staticResult.missingLocalAssets.size());
        assertEquals(0, verifyOut.report().staticResult.externalAssetUrls.size());
        assertEquals(0, verifyOut.report().staticResult.brokenLocalNavLinks.size());
        if (verifyOut.report().browser.executed) {
            assertEquals(0, verifyOut.report().browser.totalBlockedExternal);
            assertEquals(0, verifyOut.report().browser.totalLocalHttpErrors);
        }
        assertTrue(verifyOut.report().passedOfflineAssets, verifyOut.report().summaryMessage);
    }

    @Test
    void testZipExportExcludesCheckpointAndSensitiveFiles(@TempDir Path tmpDir) throws Exception {
        Path mirrorDir = tmpDir.resolve("mirror");
        Files.createDirectories(mirrorDir);
        Files.writeString(mirrorDir.resolve("index.html"), "<html>ok</html>");
        Files.write(mirrorDir.resolve(".webmirror_checkpoint.sqlite"), "sqlite".getBytes());
        Files.writeString(mirrorDir.resolve(".env"), "SECRET=1");
        Files.write(mirrorDir.resolve("temp.part"), "partial".getBytes());

        Path zipPath = tmpDir.resolve("mirror.zip");
        FileStorage.createMirrorZip(mirrorDir, zipPath);

        Set<String> names = new HashSet<>();
        try (ZipFile zf = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                names.add(entries.nextElement().getName());
            }
        }
        assertTrue(names.contains("index.html"));
        assertFalse(names.contains(".webmirror_checkpoint.sqlite"));
        assertFalse(names.contains(".env"));
        assertFalse(names.contains("temp.part"));
    }

    @Test
    void testApiEndpointsSseValidationPersistenceAndMigratedMirrorDiscovery(@TempDir Path tmpDir) throws Exception {
        Path dataDir = tmpDir.resolve("var/data");
        Path mirrorsDir = tmpDir.resolve("var/mirrors");

        // 1. Tạo sẵn 1 thư mục bản sao có manifest.json trong var/mirrors (giống demo_mirror / mirror_books đã di chuyển)
        Path preMirror = mirrorsDir.resolve("preexisting_mirror");
        Files.createDirectories(preMirror);
        Files.writeString(preMirror.resolve("index.html"), "<html><body>Migrated Mirror</body></html>");
        Files.writeString(preMirror.resolve("manifest.json"), """
                {
                  "generated_at": "2026-11-23T07:00:00Z",
                  "start_url": "https://example.com/",
                  "max_depth": 2,
                  "summary": {
                    "html_downloaded": 1,
                    "assets_downloaded": 0,
                    "duplicates_skipped": 0,
                    "failed_count": 0,
                    "skipped_count": 0,
                    "total_bytes": 42,
                    "elapsed_seconds": 0.1
                  },
                  "entries": []
                }
                """);

        // 2. Giả lập 1 job từng bị kẹt ở trạng thái 'running' trước khi server khởi động lại
        try (JobRegistry preReg = new JobRegistry(dataDir.resolve("jobs.sqlite"))) {
            JobModels.JobRecord stuck = new JobModels.JobRecord();
            stuck.jobId = "stuck00001";
            stuck.startUrl = fixture.getBaseUrl() + "/";
            stuck.mirrorName = "stuck_demo";
            stuck.outputDir = mirrorsDir.resolve("stuck_demo").toString();
            stuck.config = new JobModels.JobConfigDto();
            stuck.config.url = stuck.startUrl;
            stuck.status = "running";
            stuck.phase = "crawl_html";
            stuck.createdAt = "2026-01-01T00:00:00Z";
            stuck.updatedAt = "2026-01-01T00:00:00Z";
            preReg.create(stuck);
        }

        try (WebMirrorApiServer api = new WebMirrorApiServer("127.0.0.1", 0, dataDir, mirrorsDir);
             ApiClient client = new ApiClient(api.getBaseUrl());
             HttpClient rawHttp = HttpClient.newHttpClient()) {
            api.start();

            assertTrue(client.isHealthy());

            // Kiểm tra tự động phát hiện preexisting_mirror & phục hồi stuck00001
            List<JobModels.JobRecord> jobs = client.listJobs();
            assertTrue(jobs.stream().anyMatch(j -> "preexisting_mirror".equals(j.mirrorName)));
            JobModels.JobDetailDto recovered = client.getJobDetail("stuck00001");
            assertEquals("stopped", recovered.status);

            // Kiểm tra 404 & 400 validation
            HttpResponse<String> notFound = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(api.getBaseUrl() + "/api/jobs/nonexistent")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(404, notFound.statusCode());

            HttpResponse<String> badReq = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(api.getBaseUrl() + "/api/jobs"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"http://127.0.0.1/\",\"max_depth\":99}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(400, badReq.statusCode());

            // Tạo job hợp lệ + lắng nghe SSE thực sự
            JobModels.CreateJobRequest createReq = new JobModels.CreateJobRequest();
            createReq.url = fixture.getBaseUrl();
            createReq.mirrorName = "api_demo";
            createReq.maxDepth = 1;
            createReq.concurrency = 3;
            createReq.delay = 0.0;
            createReq.maxPages = 10;

            JobModels.JobRecord created = client.createJob(createReq);
            assertNotNull(created.jobId);

            CountDownLatch sseReceived = new CountDownLatch(1);
            List<ProgressEvent> receivedEvents = new CopyOnWriteArrayList<>();
            try (ApiClient.SseHandle sse = client.subscribeEvents(
                    created.jobId,
                    ev -> {
                        receivedEvents.add(ev);
                        if ("completed".equals(ev.type) || "item".equals(ev.type) || "phase".equals(ev.type)) {
                            sseReceived.countDown();
                        }
                    },
                    state -> {}
            )) {
                JobModels.JobDetailDto detail = null;
                for (int i = 0; i < 60; i++) {
                    detail = client.getJobDetail(created.jobId);
                    if ("completed".equals(detail.status) || "failed".equals(detail.status)) {
                        break;
                    }
                    Thread.sleep(100);
                }
                assertNotNull(detail);
                assertEquals("completed", detail.status);
                assertNotNull(detail.manifest);
                assertTrue(detail.manifest.summary.htmlDownloaded >= 2);
                assertTrue(sseReceived.await(5, TimeUnit.SECONDS), "Phải nhận được sự kiện SSE thực sự");
                assertFalse(receivedEvents.isEmpty());
            }

            String mirrorUrl = client.openMirror(created.jobId);
            assertTrue(mirrorUrl.startsWith("http://127.0.0.1:"));
            assertNotEquals(api.getPort(), URI.create(mirrorUrl).getPort());

            Path zipDest = tmpDir.resolve("exported.zip");
            client.downloadZip(created.jobId, zipDest);
            assertTrue(Files.size(zipDest) > 0);

            String md = client.downloadReport(created.jobId, "md");
            assertTrue(md.contains("WebMirror"));
            String json = client.downloadReport(created.jobId, "json");
            assertTrue(json.contains(created.jobId));

            // Kiểm tra xóa chọn lọc tận gốc (xóa api_demo, giữ nguyên preexisting_mirror & stuck00001)
            Path createdDir = Path.of(created.outputDir);
            assertTrue(Files.isDirectory(createdDir));
            Map<String, Object> delOne = client.deleteJobsBatch(List.of(created.jobId), false);
            assertEquals(1, ((Number) delOne.get("deleted_count")).intValue());
            assertTrue(((Number) delOne.get("freed_bytes")).longValue() > 0);
            assertFalse(Files.exists(createdDir));
            List<JobModels.JobRecord> afterDelOne = client.listJobs();
            assertFalse(afterDelOne.stream().anyMatch(j -> created.jobId.equals(j.jobId)));
            assertTrue(afterDelOne.stream().anyMatch(j -> "preexisting_mirror".equals(j.mirrorName)));

            // Kiểm tra xóa sạch tất cả (delete_all=true)
            Map<String, Object> delAll = client.deleteJobsBatch(List.of(), true);
            assertTrue(((Number) delAll.get("deleted_count")).intValue() >= 2);
            assertTrue(client.listJobs().isEmpty());
            assertFalse(Files.exists(preMirror));
        }
    }
}
