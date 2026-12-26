package vn.edu.webmirror;

import vn.edu.webmirror.config.AppConfig;
import vn.edu.webmirror.config.CrawlConfig;
import vn.edu.webmirror.model.JobModels;
import vn.edu.webmirror.net.HttpDownloader;
import vn.edu.webmirror.net.UrlUtils;
import vn.edu.webmirror.parse.CssParserUtil;
import vn.edu.webmirror.parse.HtmlParserUtil;
import vn.edu.webmirror.parse.SrcsetParser;
import vn.edu.webmirror.rewrite.LinkRewriter;
import vn.edu.webmirror.storage.FileStorage;
import vn.edu.webmirror.storage.PathMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Kiểm thử đơn vị cho chuẩn hóa URL, phân tích HTML/CSS/srcset, PathMapper an toàn Windows và AppConfig.
 */
class WebMirrorUnitTest {

    @Test
    void testUrlNormalizationRules() {
        var n0 = UrlUtils.normalizeHttpUrl("HTTPS://Example.COM:443");
        assertEquals("https://example.com/", n0.normalizedUrl());
        assertEquals("", n0.fragment());

        var nHttp = UrlUtils.normalizeHttpUrl("http://EXAMPLE.com:80/docs");
        assertEquals("http://example.com/docs", nHttp.normalizedUrl());

        var nq = UrlUtils.normalizeHttpUrl("https://example.com/search?b=2&a=1&path=a%2Fb#result-1");
        assertEquals("https://example.com/search?b=2&a=1&path=a%2Fb", nq.normalizedUrl());
        assertEquals("result-1", nq.fragment());

        var n1 = UrlUtils.normalizeHttpUrl("https://example.com/about");
        var n2 = UrlUtils.normalizeHttpUrl("https://example.com/about/");
        assertNotEquals(n1.normalizedUrl(), n2.normalizedUrl());

        // WHATWG URL Standard: tự loại bỏ ký tự xuống dòng/tab vô tình nằm giữa thuộc tính href/src
        var nl = UrlUtils.resolveReference(
                "https://cdnjs.cloudflare.com/ajax/libs/animate.\r\ncss/4.1.1/animate.min.css",
                "https://nhandan.vn/special/post/index.html"
        );
        assertEquals("http", nl.kind());
        assertEquals("https://cdnjs.cloudflare.com/ajax/libs/animate.css/4.1.1/animate.min.css", nl.normalizedUrl());
    }

    @Test
    void testResolveSpecialSchemesAndBaseHref() {
        String base = "https://example.com/dir/page.html";

        assertEquals("ignored", UrlUtils.resolveReference("mailto:test@example.com", base).kind());
        assertEquals("ignored", UrlUtils.resolveReference("tel:+84123456789", base).kind());
        assertEquals("ignored", UrlUtils.resolveReference("javascript:void(0)", base).kind());
        assertEquals("data", UrlUtils.resolveReference("data:image/png;base64,AAAA", base).kind());
        assertEquals("blob", UrlUtils.resolveReference("blob:https://example.com/1234", base).kind());

        var fragOnly = UrlUtils.resolveReference("#sec-2", base);
        assertEquals("fragment_only", fragOnly.kind());
        assertEquals("sec-2", fragOnly.fragment());

        String eff = UrlUtils.computeEffectiveBaseUrl("https://example.com/a/b.html", "/level1/");
        assertEquals("https://example.com/level1/", eff);
        var rel = UrlUtils.resolveReference("detail.html#top", eff);
        assertEquals("https://example.com/level1/detail.html", rel.normalizedUrl());
        assertEquals("top", rel.fragment());
    }

    @Test
    void testHostnameScopeAndAllowlist() {
        assertTrue(UrlUtils.isSameHostname("https://example.com/a", "example.com"));
        assertFalse(UrlUtils.isSameHostname("https://sub.example.com/a", "example.com"));
        assertTrue(UrlUtils.isAllowedAssetHost("https://cdn.example.net/app.css", "example.com", Set.of("cdn.example.net")));
        assertFalse(UrlUtils.isAllowedAssetHost("https://other.net/app.css", "example.com", Set.of("cdn.example.net")));

        // Wildcard CDN allowlist
        assertTrue(UrlUtils.isAllowedAssetHost("https://photo-baomoi.bmcdn.me/a.jpg", "baomoi.com", Set.of("*")));
        assertTrue(UrlUtils.isAllowedAssetHost("https://photo-baomoi.bmcdn.me/a.jpg", "baomoi.com", Set.of("*.bmcdn.me")));
        assertTrue(UrlUtils.isAllowedAssetHost("https://bmcdn.me/a.jpg", "baomoi.com", Set.of("*.bmcdn.me")));
        assertFalse(UrlUtils.isAllowedAssetHost("https://evilbmcdn.me/a.jpg", "baomoi.com", Set.of("*.bmcdn.me")));
    }

    @Test
    void testLazyLoadedImagesParseAndRewrite() {
        String html = """
                <!DOCTYPE html>
                <html><body>
                  <img src="data:image/gif;base64,R0lGODlhAQABAIAAAP///wAAACH5BAEAAAAALAAAAAABAAEAAAICRAEAOw=="
                       data-src="https://cdn.example.net/img/photo1.jpg"
                       data-srcset="https://cdn.example.net/img/photo1.jpg 1x, https://cdn.example.net/img/photo2.jpg 2x">
                  <img data-original="/images/lazy.png">
                </body></html>
                """;
        var parsed = HtmlParserUtil.parseHtml(html, "https://example.com/index.html");
        List<String> assetUrls = parsed.assets.stream().map(HtmlParserUtil.ExtractedAsset::normalizedUrl).toList();
        assertTrue(assetUrls.contains("https://cdn.example.net/img/photo1.jpg"));
        assertTrue(assetUrls.contains("https://cdn.example.net/img/photo2.jpg"));
        assertTrue(assetUrls.contains("https://example.com/images/lazy.png"));

        Map<String, String> urlToLocal = Map.of(
                "https://cdn.example.net/img/photo1.jpg", "_external/cdn.example.net/img/photo1.jpg",
                "https://cdn.example.net/img/photo2.jpg", "_external/cdn.example.net/img/photo2.jpg",
                "https://example.com/images/lazy.png", "images/lazy.png"
        );
        var rewritten = LinkRewriter.rewriteHtmlContent(
                html, "https://example.com/index.html", "index.html", urlToLocal, Set.of()
        );
        assertTrue(rewritten.html().contains("src=\"_external/cdn.example.net/img/photo1.jpg\""));
        assertTrue(rewritten.html().contains("data-src=\"_external/cdn.example.net/img/photo1.jpg\""));
        assertTrue(rewritten.html().contains("srcset=\"_external/cdn.example.net/img/photo1.jpg 1x, _external/cdn.example.net/img/photo2.jpg 2x\""));
        assertTrue(rewritten.html().contains("src=\"images/lazy.png\""));
    }

    @Test
    void testParseSrcsetWithCommasInUrls() {
        String raw = "/img/w_400,h_300/banner.png 400w, /img/w_800,h_600/banner.png 800w, /img/plain.png";
        List<SrcsetParser.SrcsetCandidate> cands = SrcsetParser.parseSrcset(raw);
        assertEquals(3, cands.size());
        assertEquals("/img/w_400,h_300/banner.png", cands.get(0).url());
        assertEquals("400w", cands.get(0).descriptor());
        assertEquals("/img/w_800,h_600/banner.png", cands.get(1).url());
        assertEquals("800w", cands.get(1).descriptor());
        assertEquals("/img/plain.png", cands.get(2).url());
        assertEquals("", cands.get(2).descriptor());
    }

    @Test
    void testPathMapperWindowsSafetyAndCollisions(@TempDir Path tmpDir) {
        PathMapper mapper = new PathMapper(tmpDir, "example.com");

        assertEquals("index.html", mapper.allocate("https://example.com/", "text/html", true));

        String q1 = mapper.allocate("https://example.com/search?page=1", "text/html", true);
        String q2 = mapper.allocate("https://example.com/search?page=2", "text/html", true);
        assertNotEquals(q1, q2);
        assertTrue(q1.endsWith(".html") && q2.endsWith(".html"));

        String pFile = mapper.allocate("https://example.com/docs.html", "text/html", true);
        String pChild = mapper.allocate("https://example.com/docs.html/sub.html", "text/html", true);
        assertNotEquals(pFile, pChild);
        assertFalse(pChild.startsWith(pFile + "/"));

        String c1 = mapper.allocate("https://example.com/Page.html", "text/html", true);
        String c2 = mapper.allocate("https://example.com/page.html", "text/html", true);
        assertNotEquals(c1.toLowerCase(), c2.toLowerCase());

        assertNotEquals("con", PathMapper.sanitizeSegment("CON").toLowerCase());
        assertNotEquals("nul.txt", PathMapper.sanitizeSegment("nul.txt").toLowerCase());
        String bad = PathMapper.sanitizeSegment("a<b>c:d\"e|f?g*h");
        for (char ch : "<>:\"|?*".toCharArray()) {
            assertEquals(-1, bad.indexOf(ch));
        }

        String ext = mapper.allocate("https://cdn.example.net/lib/style.css", "text/css", false);
        assertTrue(ext.startsWith("_external/cdn.example.net/"));

        assertThrows(IllegalArgumentException.class, () -> mapper.toAbsolutePath("../escape.html"));
        assertThrows(IllegalArgumentException.class, () -> FileStorage.sanitizeMirrorName("CON"));
    }

    @Test
    void testCssParserRewriterAndClasspathFixtureResource() throws Exception {
        String css = """
                @import "./theme.css";
                @media screen {
                  body { background-image: url('../img/bg.png'); }
                }
                """;
        var refs = CssParserUtil.extractCssReferences(css, false);
        assertEquals(2, refs.size());
        assertEquals("import", refs.get(0).kind());
        assertEquals("./theme.css", refs.get(0).url());
        assertEquals("url", refs.get(1).kind());
        assertEquals("../img/bg.png", refs.get(1).url());

        Map<String, String> urlToLocal = Map.of(
                "http://example.com/assets/css/theme.css", "assets/css/theme.css",
                "http://example.com/assets/img/bg.png", "assets/img/bg.png"
        );
        String rewritten = LinkRewriter.rewriteCssContent(
                css,
                "http://example.com/assets/css/main.css",
                "assets/css/main.css",
                urlToLocal,
                false
        );
        assertTrue(rewritten.contains("theme.css"));
        assertTrue(rewritten.contains("../img/bg.png"));

        // Kiểm tra nạp fixture HTML từ src/test/resources/fixtures/sample-page.html và AppConfig
        try (InputStream is = getClass().getResourceAsStream("/fixtures/sample-page.html")) {
            assertNotNull(is, "Phải nạp được /fixtures/sample-page.html từ test resources");
            String html = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            var parsed = HtmlParserUtil.parseHtml(html, "https://example.com/page.html");
            assertEquals("https://example.com/docs/v1/", parsed.effectiveBaseUrl);
            assertTrue(parsed.hasMetaCsp);
            assertTrue(parsed.navigationUrls.contains("https://example.com/docs/v1/guide.html"));
            assertEquals(4, parsed.assets.size());
        }

        AppConfig appCfg = AppConfig.load();
        assertEquals("127.0.0.1", appCfg.getApiHost());
        assertEquals(8000, appCfg.getApiPort());
        assertTrue(appCfg.getDataDir().toString().replace('\\', '/').endsWith("var/data"));
        assertTrue(appCfg.getMirrorsDir().toString().replace('\\', '/').endsWith("var/mirrors"));
    }

    @Test
    void testRetryAfterParsingAndConfigValidation(@TempDir Path tmpDir) {
        assertEquals(5.0, HttpDownloader.parseRetryAfter("5"));
        assertEquals(HttpDownloader.MAX_RETRY_AFTER_SECONDS, HttpDownloader.parseRetryAfter("999"));
        assertNull(HttpDownloader.parseRetryAfter("not-a-date"));

        assertDoesNotThrow(() -> CrawlConfig.builder("http://127.0.0.1/", tmpDir).concurrency(32).build());
        assertThrows(IllegalArgumentException.class,
                () -> CrawlConfig.builder("http://127.0.0.1/", tmpDir).concurrency(33).build());

        JobModels.CreateJobRequest apiReq = new JobModels.CreateJobRequest();
        apiReq.url = "http://127.0.0.1/";
        apiReq.concurrency = 20;
        assertThrows(IllegalArgumentException.class, apiReq::validateForApi);
    }

    @Test
    void testMirrorHttpServerManifestRouteFallback(@TempDir Path tmpDir) throws Exception {
        java.nio.file.Files.writeString(tmpDir.resolve("index.html"), "<html><body>Home</body></html>");
        java.nio.file.Files.writeString(tmpDir.resolve("tin-moi.epi.html"), "<html><body>Tin moi</body></html>");
        java.nio.file.Files.writeString(tmpDir.resolve("bai-viet-dai_abc123.epi.html"), "<html><body>Bai viet</body></html>");
        java.nio.file.Files.writeString(tmpDir.resolve("manifest.json"), """
                {
                  "start_url": "https://baomoi.com/",
                  "entries": [
                    {
                      "original_url": "https://baomoi.com/bai-viet-rat-dai-c56826272.epi",
                      "normalized_url": "https://baomoi.com/bai-viet-rat-dai-c56826272.epi",
                      "final_url": "https://baomoi.com/bai-viet-rat-dai-c56826272.epi",
                      "resource_type": "html",
                      "local_path": "bai-viet-dai_abc123.epi.html",
                      "status": "downloaded"
                    }
                  ]
                }
                """);

        try (var srv = new vn.edu.webmirror.server.MirrorHttpServer(new vn.edu.webmirror.config.ServeConfig(tmpDir, "127.0.0.1", 0));
             var client = java.net.http.HttpClient.newBuilder()
                     .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                     .build()) {
            srv.start();

            var r1 = client.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(srv.getOrigin() + "/bai-viet-rat-dai-r56826272.epi")).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(302, r1.statusCode());
            assertEquals("/bai-viet-dai_abc123.epi.html", r1.headers().firstValue("Location").orElse(""));

            var r2 = client.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(srv.getOrigin() + "/tin-moi.epi")).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(302, r2.statusCode());
            assertEquals("/tin-moi.epi.html", r2.headers().firstValue("Location").orElse(""));

            var r404 = client.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(srv.getOrigin() + "/khong-ton-tai.epi"))
                            .header("Accept", "text/html")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(404, r404.statusCode());
            assertTrue(r404.body().contains("Quay lại trang chủ"));
        }
    }

    @Test
    void testNextJsSsrJsonAssetExtractionHydrationAndFailedAssetNeutralization() {
        String ssrHtml = """
                <!DOCTYPE html>
                <html>
                <head>
                  <link rel="dns-prefetch" href="https://log.example.net/">
                  <link rel="stylesheet" href="https://cdn.example.net/_next/static/css/app.css">
                </head>
                <body>
                  <div id="__next">
                    <a href="/bai-viet.epi" class="bm-card-source" title="Báo Demo">
                      <figure class="image lazy-image opacity-0">
                        <picture>
                          <source srcset="data:image/gif;base64,R0lGODlhAQABAAAAACw=" type="image/webp">
                          <img src="data:image/gif;base64,R0lGODlhAQABAAAAACw=" alt="Báo Demo">
                        </picture>
                      </figure>
                    </a>
                    <div class="image lazy-image opacity-0">
                      <picture>
                        <source srcset="data:image/gif;base64,R0lGODlhAQABAAAAACw=" type="image/webp">
                        <img src="data:image/gif;base64,R0lGODlhAQABAAAAACw=" alt="Ảnh bài viết">
                      </picture>
                    </div>
                    <img src="https://cdn.example.net/img/dead-404.png" alt="404">
                  </div>
                  <iframe src="https://www.googletagmanager.com/ns.html?id=GTM-123"></iframe>
                  <script src="https://sp.zalo.me/plugins/sdk.js" defer></script>
                  <script src="https://cdn.example.net/_next/static/chunks/main-123.js" defer></script>
                  <script id="__NEXT_DATA__" type="application/json">
                    {
                      "props": {
                        "pageProps": {
                          "publisher": { "name": "Báo Demo", "logo": "https://photo.example.net/pub-logo.png" },
                          "content": {
                            "bodys": [
                              { "type": "image", "content": "https://photo.example.net/article-photo.jpg", "originUrl": "https://raw-press.invalid/raw.jpg" }
                            ]
                          }
                        }
                      },
                      "assetPrefix": "https://cdn.example.net"
                    }
                  </script>
                </body>
                </html>
                """;

        var parsed = HtmlParserUtil.parseHtml(ssrHtml, "https://example.com/bai-viet.epi");
        List<String> extracted = parsed.assets.stream().map(HtmlParserUtil.ExtractedAsset::normalizedUrl).toList();
        assertTrue(extracted.contains("https://photo.example.net/pub-logo.png"));
        assertTrue(extracted.contains("https://photo.example.net/article-photo.jpg"));
        assertFalse(extracted.contains("https://raw-press.invalid/raw.jpg"));

        Map<String, String> urlToLocal = Map.of(
                "https://cdn.example.net/_next/static/css/app.css", "_external/cdn.example.net/_next/static/css/app.css",
                "https://cdn.example.net/_next/static/chunks/main-123.js", "_external/cdn.example.net/_next/static/chunks/main-123.js",
                "https://sp.zalo.me/plugins/sdk.js", "_external/sp.zalo.me/plugins/sdk.js",
                "https://photo.example.net/pub-logo.png", "_external/photo.example.net/pub-logo.png",
                "https://photo.example.net/article-photo.jpg", "_external/photo.example.net/article-photo.jpg"
        );
        Set<String> failedAssets = Set.of("https://cdn.example.net/img/dead-404.png");

        var rewritten = LinkRewriter.rewriteHtmlContent(
                ssrHtml, "https://example.com/bai-viet.epi", "bai-viet.epi.html", urlToLocal, Set.of(), failedAssets
        );
        String outHtml = rewritten.html();
        assertTrue(outHtml.contains("src=\"_external/photo.example.net/pub-logo.png\""));
        assertTrue(outHtml.contains("src=\"_external/photo.example.net/article-photo.jpg\""));
        assertFalse(outHtml.contains("opacity-0"));
        assertFalse(outHtml.contains(" src=\"https://cdn.example.net/img/dead-404.png\""));
        assertTrue(outHtml.contains("data-webmirror-failed-src=\"https://cdn.example.net/img/dead-404.png\""));
        assertTrue(outHtml.contains("type=\"application/x-webmirror-inactive\""));
        assertTrue(outHtml.contains("data-webmirror-offline-guard=\"true\""));
        assertTrue(outHtml.contains("src=\"about:blank\""));

        // CSS @font-face 404 và background url() 404 được trung hòa không còn trỏ ra Internet
        String cssWith404 = """
                @font-face {
                  font-family: 'BrokenFont';
                  src: url('https://cdn.example.net/fonts/missing.ttf') format('truetype');
                }
                .loader { background: url('https://cdn.example.net/img/dead-404.png') no-repeat; }
                """;
        String rewrittenCss = LinkRewriter.rewriteCssContent(
                cssWith404,
                "https://cdn.example.net/_next/static/css/app.css",
                "_external/cdn.example.net/_next/static/css/app.css",
                urlToLocal,
                Set.of("https://cdn.example.net/fonts/missing.ttf", "https://cdn.example.net/img/dead-404.png"),
                false
        );
        assertFalse(rewrittenCss.contains("https://cdn.example.net/fonts/missing.ttf"));
        assertFalse(rewrittenCss.contains("https://cdn.example.net/img/dead-404.png"));
        assertTrue(rewrittenCss.contains("data:image/gif;base64,"));
    }
}
