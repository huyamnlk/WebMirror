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
}
