package vn.edu.webmirror;

import vn.edu.webmirror.config.CrawlConfig;
import vn.edu.webmirror.config.ServeConfig;
import vn.edu.webmirror.crawl.CrawlOutput;
import vn.edu.webmirror.crawl.StartUrlRedirectError;
import vn.edu.webmirror.crawl.WebMirrorCrawler;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.model.ManifestData;
import vn.edu.webmirror.model.ManifestEntry;
import vn.edu.webmirror.server.FixtureSiteServer;
import vn.edu.webmirror.server.MirrorHttpServer;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Kiểm thử tích hợp đầy đủ 10+ kịch bản cốt lõi trên website fixture cục bộ.
 */
class WebMirrorIntegrationTest {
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
    void testFullCrawlAndOfflineServing(@TempDir Path tmpDir) throws Exception {
        Path outputDir = tmpDir.resolve("mirror");
        CrawlConfig config = CrawlConfig.builder(fixture.getBaseUrl(), outputDir)
                .maxDepth(2)
                .delaySeconds(0.0)
                .timeoutSeconds(5.0)
                .retries(2)
                .build();

        CrawlOutput result = new WebMirrorCrawler(config).run();

        ManifestData manifest = JsonUtil.MAPPER.readValue(
                Files.readString(outputDir.resolve("manifest.json"), StandardCharsets.UTF_8),
                ManifestData.class
        );
        Map<String, ManifestEntry> byNorm = new HashMap<>();
        for (ManifestEntry e : manifest.entries) {
            byNorm.put(e.getNormalizedUrl(), e);
        }

        // 1. Tải đúng các trang đến độ sâu 2, KHÔNG tải HTML cấp 3
        assertTrue(result.urlToLocal().containsKey(fixture.getBaseUrl() + "/"));
        assertTrue(result.urlToLocal().containsKey(fixture.getBaseUrl() + "/level1/about.html"));
        assertTrue(result.urlToLocal().containsKey(fixture.getBaseUrl() + "/level1/base-demo.html"));
        assertTrue(result.urlToLocal().containsKey(fixture.getBaseUrl() + "/level1/detail.html"));
        assertTrue(result.urlToLocal().containsKey(fixture.getBaseUrl() + "/conflict"));
        assertTrue(result.urlToLocal().containsKey(fixture.getBaseUrl() + "/conflict/child.html"));

        String tooDeepUrl = fixture.getBaseUrl() + "/level3/too-deep.html";
        assertFalse(result.urlToLocal().containsKey(tooDeepUrl));
        assertEquals(0, fixture.getRequestCount("/level3/too-deep.html"));

        // 2. Chống tải lặp theo URL chuẩn hóa
        assertEquals(1, fixture.getRequestCount("/"));
        assertEquals(1, fixture.getRequestCount("/level1/about.html"));
        assertEquals(1, fixture.getRequestCount("/level1/detail.html"));
        assertEquals(1, fixture.getRequestCount("/assets/css/main.css"));
        assertEquals(1, fixture.getRequestCount("/assets/css/theme.css"));
        assertEquals(1, fixture.getRequestCount("/assets/css/cycle.css"));
        assertEquals(1, fixture.getRequestCount("/assets/img/logo.png"));

        // 3. Redirect ngoài phạm vi bị bỏ qua; redirect trong phạm vi thành alias
        ManifestEntry extRedir = byNorm.get(fixture.getBaseUrl() + "/external-redir");
        assertNotNull(extRedir);
        assertEquals("skipped", extRedir.getStatus());
        assertNull(extRedir.getLocalPath());
        assertTrue(extRedir.getError() != null && extRedir.getError().contains("external-host.invalid"));

        ManifestEntry oldPage = byNorm.get(fixture.getBaseUrl() + "/old-page");
        assertNotNull(oldPage);
        assertEquals("alias", oldPage.getStatus());
        assertEquals(result.urlToLocal().get(fixture.getBaseUrl() + "/level1/about.html"), oldPage.getLocalPath());

        // 4. Query khác nhau không ghi đè tệp
        String q1Local = result.urlToLocal().get(fixture.getBaseUrl() + "/search?page=1");
        String q2Local = result.urlToLocal().get(fixture.getBaseUrl() + "/search?page=2");
        assertNotEquals(q1Local, q2Local);
        assertTrue(Files.readString(outputDir.resolve(q1Local)).contains("page=1"));
        assertTrue(Files.readString(outputDir.resolve(q2Local)).contains("page=2"));

        // 5. CSS phụ thuộc (@import, ảnh nền, font) tải và sửa URL đúng
        String mainCssRel = result.urlToLocal().get(fixture.getBaseUrl() + "/assets/css/main.css");
        String themeCssRel = result.urlToLocal().get(fixture.getBaseUrl() + "/assets/css/theme.css");
        String fontRel = result.urlToLocal().get(fixture.getBaseUrl() + "/assets/fonts/demo.woff2");
        String bgRel = result.urlToLocal().get(fixture.getBaseUrl() + "/assets/img/bg.png");
        String cardBgRel = result.urlToLocal().get(fixture.getBaseUrl() + "/assets/img/card-bg.png");
        for (String rel : List.of(mainCssRel, themeCssRel, fontRel, bgRel, cardBgRel)) {
            assertTrue(Files.isRegularFile(outputDir.resolve(rel)), "Thiếu tệp: " + rel);
        }
        String mainCssText = Files.readString(outputDir.resolve(mainCssRel));
        assertTrue(mainCssText.contains("theme.css"));
        assertTrue(mainCssText.contains("../fonts/demo.woff2"));
        assertTrue(mainCssText.contains("../img/bg.png"));

        // 6 & 7. Link local, fragment, ngoài phạm vi, integrity, CSP, srcset, <base href>
        Document indexDoc = Jsoup.parse(Files.readString(outputDir.resolve("index.html")));
        List<String> hrefs = indexDoc.select("a[href]").stream().map(e -> e.attr("href")).toList();
        assertTrue(hrefs.contains("level1/about.html"));
        assertTrue(hrefs.contains("level1/about.html#section-2"));
        assertTrue(hrefs.contains("level1/about.html#section-3"));
        assertTrue(hrefs.contains("mailto:demo@example.com"));
        assertTrue(hrefs.contains("https://outside.invalid/news"));
        assertTrue(hrefs.contains(fixture.getBaseUrl() + "/external-redir"));

        Element cssLink = indexDoc.selectFirst("link[rel=stylesheet]");
        assertNotNull(cssLink);
        assertFalse(cssLink.hasAttr("integrity"));
        assertNull(indexDoc.selectFirst("meta[http-equiv=Content-Security-Policy]"));

        Element sourceTag = indexDoc.selectFirst("source");
        assertNotNull(sourceTag);
        String srcsetVal = sourceTag.attr("srcset");
        assertTrue(srcsetVal.contains("400w") && srcsetVal.contains("800w"));
        assertTrue(Files.isRegularFile(outputDir.resolve("assets/img/banner-400,w.png")));
        assertTrue(Files.isRegularFile(outputDir.resolve("assets/img/banner-800,w.png")));

        String baseDemoRel = result.urlToLocal().get(fixture.getBaseUrl() + "/level1/base-demo.html");
        Document baseDoc = Jsoup.parse(Files.readString(outputDir.resolve(baseDemoRel)));
        assertNull(baseDoc.selectFirst("base"));
        Element baseA = baseDoc.selectFirst("a[href]");
        assertNotNull(baseA);
        assertEquals("detail.html#top", baseA.attr("href"));

        String detailRel = result.urlToLocal().get(fixture.getBaseUrl() + "/level1/detail.html");
        Document detailDoc = Jsoup.parse(Files.readString(outputDir.resolve(detailRel)));
        List<String> detailHrefs = detailDoc.select("a[href]").stream().map(e -> e.attr("href")).toList();
        assertTrue(detailHrefs.contains("../index.html"));
        assertTrue(detailHrefs.contains("about.html"));
        assertTrue(detailHrefs.contains(tooDeepUrl));

        // 8. 404, binary, robots
        ManifestEntry missing = byNorm.get(fixture.getBaseUrl() + "/assets/missing.png");
        assertEquals("failed", missing.getStatus());
        assertEquals(404, missing.getHttpStatus());

        ManifestEntry bin = byNorm.get(fixture.getBaseUrl() + "/download/sample.bin");
        assertEquals("skipped", bin.getStatus());
        assertNull(bin.getLocalPath());

        ManifestEntry robots = byNorm.get(fixture.getBaseUrl() + "/blocked-by-robots.html");
        assertEquals("skipped", robots.getStatus());
        assertEquals(0, fixture.getRequestCount("/blocked-by-robots.html"));

        // 9. Tắt server nguồn, khởi chạy server bản sao -> vẫn phục vụ 200 OK và chặn tệp nội bộ
        fixture.close();

        try (MirrorHttpServer mirrorSrv = new MirrorHttpServer(new ServeConfig(outputDir, "127.0.0.1", 0));
             HttpClient client = HttpClient.newHttpClient()) {
            mirrorSrv.start();
            String mirrorBase = mirrorSrv.getOrigin();

            for (String p : List.of(
                    "/", "/level1/about.html", "/level1/detail.html",
                    "/assets/css/main.css", "/assets/css/theme.css",
                    "/assets/fonts/demo.woff2", "/assets/js/app.js",
                    "/assets/img/logo.png", "/" + q1Local, "/" + q2Local
            )) {
                HttpResponse<byte[]> r = client.send(
                        HttpRequest.newBuilder(URI.create(mirrorBase + p)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray()
                );
                assertEquals(200, r.statusCode(), "Mirror trả " + r.statusCode() + " cho " + p);
            }

            HttpResponse<String> cpResp = client.send(
                    HttpRequest.newBuilder(URI.create(mirrorBase + "/.webmirror_checkpoint.sqlite")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(403, cpResp.statusCode());

            HttpResponse<String> travResp = client.send(
                    HttpRequest.newBuilder(URI.create(mirrorBase + "/%2e%2e/secret")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(403, travResp.statusCode());
        }
    }

    @Test
    void testStartUrlRedirectOutOfScopeFailsClearly(@TempDir Path tmpDir) {
        CrawlConfig cfg = CrawlConfig.builder(fixture.getBaseUrl() + "/external-redir", tmpDir.resolve("m_fail"))
                .delaySeconds(0.0)
                .build();
        StartUrlRedirectError ex = assertThrows(StartUrlRedirectError.class, () -> new WebMirrorCrawler(cfg).run());
        assertTrue(ex.getMessage().contains("external-host.invalid"));
    }

    @Test
    void testRetryOn429RetryAfter(@TempDir Path tmpDir) {
        CrawlConfig cfg = CrawlConfig.builder(fixture.getBaseUrl() + "/flaky-retry", tmpDir.resolve("m_retry"))
                .maxDepth(0)
                .delaySeconds(0.0)
                .retries(2)
                .build();
        CrawlOutput out = new WebMirrorCrawler(cfg).run();
        assertEquals(1, out.stats().htmlDownloaded);
        assertEquals(2, fixture.getRequestCount("/flaky-retry"));
    }

    @Test
    void testStreamingSizeLimitCleansUpPartFiles(@TempDir Path tmpDir) throws Exception {
        Path outDir = tmpDir.resolve("m_small");
        CrawlConfig cfg = CrawlConfig.builder(fixture.getBaseUrl(), outDir)
                .maxDepth(0)
                .delaySeconds(0.0)
                .maxSizeBytes(500)
                .build();
        CrawlOutput out = new WebMirrorCrawler(cfg).run();
        assertEquals(0, out.stats().htmlDownloaded);
        assertTrue(out.stats().skippedCount >= 1);

        try (Stream<Path> walk = Files.walk(outDir)) {
            long partCount = walk.filter(p -> p.getFileName().toString().endsWith(".part")).count();
            assertEquals(0, partCount);
        }
    }
}
