package vn.edu.webmirror.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HTTP server fixture cục bộ (Java port từ fixtures/demo_server.py) dùng cho kiểm thử tự động và demo trực tiếp.
 */
public class FixtureSiteServer implements AutoCloseable {
    public static final byte[] SAMPLE_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    );
    public static final byte[] SAMPLE_WOFF2 = "wOF2\0\u0001\0\0DEMO_FONT_PAYLOAD_WEBMIRROR"
            .getBytes(StandardCharsets.ISO_8859_1);
    public static final byte[] SAMPLE_JS = "console.log('WebMirror demo static script loaded');\n"
            .getBytes(StandardCharsets.UTF_8);
    public static final byte[] SAMPLE_BINARY = createSampleBinary();

    private static byte[] createSampleBinary() {
        byte[] unit = new byte[]{(byte) 0x89, 'B', 'I', 'N', 0, 1, 2, 3};
        byte[] out = new byte[unit.length * 256];
        for (int i = 0; i < 256; i++) {
            System.arraycopy(unit, 0, out, i * unit.length, unit.length);
        }
        return out;
    }

    public static final String ROBOTS_TXT = """
            User-agent: *
            Disallow: /blocked-by-robots.html
            """;

    public static final String INDEX_HTML = """
            <!DOCTYPE html>
            <html lang="vi">
            <head>
              <meta charset="utf-8">
              <meta http-equiv="Content-Security-Policy" content="default-src 'self' https://example.com">
              <title>WebMirror Demo - Trang chủ (Cấp 0)</title>
              <link rel="stylesheet" href="/assets/css/main.css" integrity="sha384-fakehashvalue">
              <link rel="icon" href="/assets/img/logo.png">
              <style>
                .inline-hero { background-image: url('/assets/img/inline-bg.png'); }
              </style>
            </head>
            <body>
              <header class="inline-hero" style="background-image: url(assets/img/style-attr.png)">
                <h1>WebMirror Demo Site (Độ sâu 0)</h1>
                <img src="/assets/img/logo.png"
                     srcset="/assets/img/logo.png 1x, /assets/img/logo-2x.png 2x"
                     alt="Logo">
                <picture>
                  <source srcset="/assets/img/banner-400,w.png 400w, /assets/img/banner-800,w.png 800w">
                  <img src="/assets/img/banner-400,w.png" alt="Banner">
                </picture>
                <img src="/assets/missing.png" alt="Tài nguyên 404">
                <img src="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=" alt="Data URL">
                <video poster="/assets/img/poster.png"></video>
              </header>
              <nav>
                <ul>
                  <li><a href="/level1/about.html">Giới thiệu (Cấp 1)</a></li>
                  <li><a href="/level1/about.html#section-2">Giới thiệu mục 2 (Trùng + Fragment)</a></li>
                  <li><a href="/level1/about.html#section-3">Giới thiệu mục 3 (Trùng + Fragment)</a></li>
                  <li><a href="/level1/base-demo.html">Trang có thẻ base href (Cấp 1)</a></li>
                  <li><a href="/search?page=1">Tìm kiếm trang 1 (Query 1)</a></li>
                  <li><a href="/search?page=2">Tìm kiếm trang 2 (Query 2)</a></li>
                  <li><a href="/old-page">Liên kết redirect trong phạm vi</a></li>
                  <li><a href="/external-redir">Liên kết redirect ra ngoài phạm vi</a></li>
                  <li><a href="/conflict">Đường dẫn dễ xung đột (/conflict)</a></li>
                  <li><a href="/download/sample.bin">Tệp nhị phân trong thẻ a (bỏ qua)</a></li>
                  <li><a href="/blocked-by-robots.html">Trang bị chặn bởi robots.txt</a></li>
                  <li><a href="mailto:demo@example.com">Email (bỏ qua)</a></li>
                  <li><a href="https://outside.invalid/news">Liên kết ngoài miền</a></li>
                </ul>
              </nav>
              <script src="/assets/js/app.js"></script>
            </body>
            </html>
            """;

    public static final String ABOUT_L1_HTML = """
            <!DOCTYPE html>
            <html lang="vi">
            <head>
              <meta charset="utf-8">
              <title>Giới thiệu (Cấp 1)</title>
              <link rel="stylesheet" href="../assets/css/main.css">
            </head>
            <body>
              <h1>Trang Cấp 1 - Giới thiệu</h1>
              <section id="section-2"><h2>Mục 2</h2><p>Nội dung mục 2.</p></section>
              <section id="section-3"><h2>Mục 3</h2><p>Nội dung mục 3.</p></section>
              <ul>
                <li><a href="/">Quay về trang chủ (Liên kết vòng)</a></li>
                <li><a href="./detail.html">Trang chi tiết (Cấp 2)</a></li>
                <li><a href="/conflict/child.html">Trang con của /conflict (Cấp 2)</a></li>
              </ul>
            </body>
            </html>
            """;

    public static final String BASE_DEMO_L1_HTML = """
            <!DOCTYPE html>
            <html lang="vi">
            <head>
              <meta charset="utf-8">
              <base href="/level1/">
              <title>Base Href Demo (Cấp 1)</title>
              <link rel="stylesheet" href="../assets/css/main.css">
            </head>
            <body>
              <h1>Trang thử nghiệm thẻ &lt;base href="/level1/"&gt;</h1>
              <a href="detail.html#top">Đi tới detail.html nhờ base href (Cấp 2)</a>
              <img src="../assets/img/logo.png" alt="Logo via base">
            </body>
            </html>
            """;

    public static final String DETAIL_L2_HTML = """
            <!DOCTYPE html>
            <html lang="vi">
            <head>
              <meta charset="utf-8">
              <title>Chi tiết (Cấp 2)</title>
              <link rel="stylesheet" href="/assets/css/main.css">
            </head>
            <body>
              <h1 id="top">Trang Cấp 2 - Chi tiết</h1>
              <p>Trang này liên kết tới trang cấp 3 (không được phép tải khi max-depth=2).</p>
              <ul>
                <li><a href="/">Về trang chủ (Cấp 0 - Vòng)</a></li>
                <li><a href="/level1/about.html">Về giới thiệu (Cấp 1 - Vòng)</a></li>
                <li><a href="/level3/too-deep.html">Trang Cấp 3 (Ngoài độ sâu 2)</a></li>
              </ul>
            </body>
            </html>
            """;

    public static final String TOO_DEEP_L3_HTML = """
            <!DOCTYPE html>
            <html lang="vi">
            <head><meta charset="utf-8"><title>Trang Cấp 3</title></head>
            <body><h1>Trang Cấp 3 - Không được thu thập ở max-depth=2</h1></body>
            </html>
            """;

    public static final String CONFLICT_ROOT_HTML = """
            <!DOCTYPE html>
            <html lang="vi">
            <head><meta charset="utf-8"><title>Conflict Root</title></head>
            <body>
              <h1>Trang /conflict (không đuôi, không dấu / cuối)</h1>
              <a href="/conflict/child.html">Tới /conflict/child.html</a>
            </body>
            </html>
            """;

    public static final String CONFLICT_CHILD_HTML = """
            <!DOCTYPE html>
            <html lang="vi">
            <head><meta charset="utf-8"><title>Conflict Child</title></head>
            <body>
              <h1>Trang /conflict/child.html</h1>
              <a href="/conflict">Quay lại /conflict</a>
            </body>
            </html>
            """;

    public static final String MAIN_CSS = """
            @import "./theme.css";
            @import url("./cycle.css");

            @font-face {
              font-family: 'DemoFont';
              src: url('../fonts/demo.woff2') format('woff2');
            }

            body {
              font-family: 'DemoFont', sans-serif;
              background-image: url('../img/bg.png');
            }
            """;

    public static final String THEME_CSS = """
            .card {
              background: url("../img/card-bg.png") no-repeat;
            }
            """;

    public static final String CYCLE_CSS = """
            @import "./main.css";
            .cycle-ok { color: #222; }
            """;

    private record RoutePayload(String contentType, byte[] data) {}

    private final HttpServer server;
    private final ExecutorService executor;
    private final String host;
    private final int port;
    private final Map<String, AtomicInteger> requestCounts = new ConcurrentHashMap<>();
    private final AtomicInteger flakyCalls = new AtomicInteger(0);
    private final Map<String, RoutePayload> routes = new HashMap<>();

    public FixtureSiteServer(String host, int port) throws IOException {
        initRoutes();
        this.server = HttpServer.create(new InetSocketAddress(host, port), 0);
        this.executor = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "webmirror-fixture");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(this.executor);
        this.server.createContext("/", this::handle);
        this.host = server.getAddress().getHostString();
        this.port = server.getAddress().getPort();
    }

    private void initRoutes() {
        routes.put("/robots.txt", new RoutePayload("text/plain; charset=utf-8", ROBOTS_TXT.getBytes(StandardCharsets.UTF_8)));
        routes.put("/", new RoutePayload("text/html; charset=utf-8", INDEX_HTML.getBytes(StandardCharsets.UTF_8)));
        routes.put("/level1/about.html", new RoutePayload("text/html; charset=utf-8", ABOUT_L1_HTML.getBytes(StandardCharsets.UTF_8)));
        routes.put("/level1/base-demo.html", new RoutePayload("text/html; charset=utf-8", BASE_DEMO_L1_HTML.getBytes(StandardCharsets.UTF_8)));
        routes.put("/level1/detail.html", new RoutePayload("text/html; charset=utf-8", DETAIL_L2_HTML.getBytes(StandardCharsets.UTF_8)));
        routes.put("/level3/too-deep.html", new RoutePayload("text/html; charset=utf-8", TOO_DEEP_L3_HTML.getBytes(StandardCharsets.UTF_8)));
        routes.put("/conflict", new RoutePayload("text/html; charset=utf-8", CONFLICT_ROOT_HTML.getBytes(StandardCharsets.UTF_8)));
        routes.put("/conflict/child.html", new RoutePayload("text/html; charset=utf-8", CONFLICT_CHILD_HTML.getBytes(StandardCharsets.UTF_8)));
        routes.put("/blocked-by-robots.html", new RoutePayload("text/html; charset=utf-8", "<html><body>Blocked</body></html>".getBytes(StandardCharsets.UTF_8)));
        routes.put("/download/sample.bin", new RoutePayload("application/octet-stream", SAMPLE_BINARY));
        routes.put("/assets/css/main.css", new RoutePayload("text/css; charset=utf-8", MAIN_CSS.getBytes(StandardCharsets.UTF_8)));
        routes.put("/assets/css/theme.css", new RoutePayload("text/css; charset=utf-8", THEME_CSS.getBytes(StandardCharsets.UTF_8)));
        routes.put("/assets/css/cycle.css", new RoutePayload("text/css; charset=utf-8", CYCLE_CSS.getBytes(StandardCharsets.UTF_8)));
        routes.put("/assets/fonts/demo.woff2", new RoutePayload("font/woff2", SAMPLE_WOFF2));
        routes.put("/assets/js/app.js", new RoutePayload("application/javascript", SAMPLE_JS));
        routes.put("/assets/img/logo.png", new RoutePayload("image/png", SAMPLE_PNG));
        routes.put("/assets/img/logo-2x.png", new RoutePayload("image/png", SAMPLE_PNG));
        routes.put("/assets/img/banner-400,w.png", new RoutePayload("image/png", SAMPLE_PNG));
        routes.put("/assets/img/banner-800,w.png", new RoutePayload("image/png", SAMPLE_PNG));
        routes.put("/assets/img/bg.png", new RoutePayload("image/png", SAMPLE_PNG));
        routes.put("/assets/img/card-bg.png", new RoutePayload("image/png", SAMPLE_PNG));
        routes.put("/assets/img/inline-bg.png", new RoutePayload("image/png", SAMPLE_PNG));
        routes.put("/assets/img/style-attr.png", new RoutePayload("image/png", SAMPLE_PNG));
        routes.put("/assets/img/poster.png", new RoutePayload("image/png", SAMPLE_PNG));
    }

    public void start() {
        server.start();
    }

    public String getHost() { return host; }
    public int getPort() { return port; }
    public String getBaseUrl() { return "http://" + host + ":" + port; }

    public int getRequestCount(String path) {
        AtomicInteger c = requestCounts.get(path);
        return c != null ? c.get() : 0;
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getRawPath();
            String query = ex.getRequestURI().getRawQuery();
            String fullTarget = (query != null && !query.isEmpty()) ? path + "?" + query : path;
            requestCounts.computeIfAbsent(fullTarget, k -> new AtomicInteger()).incrementAndGet();

            if ("/old-page".equals(path)) {
                ex.getResponseHeaders().set("Location", "/level1/about.html");
                ex.sendResponseHeaders(302, -1);
                return;
            }
            if ("/external-redir".equals(path)) {
                ex.getResponseHeaders().set("Location", "http://external-host.invalid/landing");
                ex.sendResponseHeaders(302, -1);
                return;
            }
            if ("/flaky-retry".equals(path)) {
                int callNo = flakyCalls.incrementAndGet();
                if (callNo == 1) {
                    ex.getResponseHeaders().set("Retry-After", "0");
                    byte[] body = "Too Many Requests".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(429, body.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(body); }
                    return;
                }
                sendBytes(ex, 200, "text/html; charset=utf-8",
                        "<html><body>Retry OK</body></html>".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("/search".equals(path)) {
                String q = query != null ? query : "";
                String html = "<!DOCTYPE html><html><head><meta charset='utf-8'><title>Search " + q
                        + "</title></head><body><h1>Kết quả cho " + q
                        + "</h1><a href='/'>Trang chủ</a></body></html>";
                sendBytes(ex, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
                return;
            }

            RoutePayload rp = routes.get(path);
            if (rp != null) {
                sendBytes(ex, 200, rp.contentType(), rp.data());
                return;
            }
            sendBytes(ex, 404, "text/plain; charset=utf-8", "404 Not Found".getBytes(StandardCharsets.UTF_8));
        } finally {
            ex.close();
        }
    }

    private static void sendBytes(HttpExchange ex, int code, String ctype, byte[] payload) throws IOException {
        ex.getResponseHeaders().set("Content-Type", ctype);
        ex.sendResponseHeaders(code, payload.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(payload);
        }
    }
}
