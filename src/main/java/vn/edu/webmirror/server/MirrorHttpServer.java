package vn.edu.webmirror.server;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import vn.edu.webmirror.config.ServeConfig;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.model.ManifestData;
import vn.edu.webmirror.model.ManifestEntry;
import vn.edu.webmirror.net.UrlUtils;
import vn.edu.webmirror.storage.FileStorage;
import vn.edu.webmirror.storage.PathMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP server cục bộ (com.sun.net.httpserver.HttpServer) phục vụ bản sao tĩnh ngoại tuyến.
 * - Mặc định bind tại 127.0.0.1.
 * - Trả đúng MIME type cho HTML/CSS/JS/font/ảnh.
 * - Chặn path traversal, percent-encoded traversal, symlink thoát thư mục gốc.
 * - Tuyệt đối không phục vụ tệp nội bộ (.webmirror_checkpoint.sqlite*, *.part, .env, .git...).
 */
public class MirrorHttpServer implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(MirrorHttpServer.class);

    private static final Map<String, String> MIME_TYPES = Map.ofEntries(
            Map.entry(".html", "text/html; charset=utf-8"),
            Map.entry(".htm", "text/html; charset=utf-8"),
            Map.entry(".css", "text/css; charset=utf-8"),
            Map.entry(".js", "application/javascript; charset=utf-8"),
            Map.entry(".mjs", "application/javascript; charset=utf-8"),
            Map.entry(".json", "application/json; charset=utf-8"),
            Map.entry(".xml", "application/xml; charset=utf-8"),
            Map.entry(".txt", "text/plain; charset=utf-8"),
            Map.entry(".md", "text/markdown; charset=utf-8"),
            Map.entry(".png", "image/png"),
            Map.entry(".jpg", "image/jpeg"),
            Map.entry(".jpeg", "image/jpeg"),
            Map.entry(".gif", "image/gif"),
            Map.entry(".webp", "image/webp"),
            Map.entry(".svg", "image/svg+xml"),
            Map.entry(".ico", "image/x-icon"),
            Map.entry(".woff2", "font/woff2"),
            Map.entry(".woff", "font/woff"),
            Map.entry(".ttf", "font/ttf"),
            Map.entry(".otf", "font/otf"),
            Map.entry(".eot", "application/vnd.ms-fontobject"),
            Map.entry(".mp4", "video/mp4"),
            Map.entry(".webm", "video/webm")
    );

    private static final Pattern BAOMOI_CONTENT_EPI = Pattern.compile("^(.*)-c(\\d+)\\.epi$", Pattern.CASE_INSENSITIVE);

    private final Path rootDir;
    private final Path realRootDir;
    private final HttpServer server;
    private final ExecutorService executor;
    private final String host;
    private final int port;
    private final Map<String, String> manifestPathToLocal = new HashMap<>();
    private final String manifestStartOrigin;

    public MirrorHttpServer(ServeConfig config) throws IOException {
        this.rootDir = config.directory().toAbsolutePath().normalize();
        if (!Files.isDirectory(this.rootDir)) {
            throw new NoSuchFileException("Thư mục bản sao không tồn tại: " + this.rootDir);
        }
        this.realRootDir = this.rootDir.toRealPath();
        this.manifestStartOrigin = loadManifestRoutes(this.rootDir, this.manifestPathToLocal);
        this.server = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 0);
        this.executor = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "webmirror-static-srv");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(this.executor);
        this.server.createContext("/", this::handleRequest);
        String rawHost = server.getAddress().getHostString();
        this.host = ("0:0:0:0:0:0:0:0".equals(rawHost) || "::".equals(rawHost)) ? "0.0.0.0" : rawHost;
        this.port = server.getAddress().getPort();
    }

    public void start() {
        server.start();
        logger.info("MirrorHttpServer đang phục vụ '{}' tại {}", rootDir, getBaseUrl());
    }

    public String getHost() { return host; }
    public int getPort() { return port; }
    public String getBaseUrl() { return "http://" + host + ":" + port + "/"; }
    public String getOrigin() { return "http://" + host + ":" + port; }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handleRequest(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                sendText(exchange, 405, "Method Not Allowed");
                return;
            }

            String rawPath = exchange.getRequestURI().getRawPath();
            if (rawPath == null || rawPath.isEmpty()) {
                rawPath = "/";
            }

            // Giải mã percent-encoding và kiểm tra traversal ngay từ đầu
            String decodedPath = PathMapper.decodePercentSafe(rawPath);
            if (decodedPath.contains("\\") || decodedPath.contains("\0")) {
                sendText(exchange, 403, "Forbidden");
                return;
            }

            String relStr = decodedPath.startsWith("/") ? decodedPath.substring(1) : decodedPath;
            Path candidate = rootDir;
            for (String seg : relStr.split("/")) {
                if (seg.isEmpty() || ".".equals(seg)) {
                    continue;
                }
                if ("..".equals(seg)) {
                    sendText(exchange, 403, "Forbidden");
                    return;
                }
                candidate = candidate.resolve(seg);
            }

            Path normalized = candidate.toAbsolutePath().normalize();
            if (!normalized.startsWith(rootDir)) {
                sendText(exchange, 403, "Forbidden");
                return;
            }

            if (Files.isDirectory(normalized)) {
                normalized = normalized.resolve("index.html");
            }

            if (!Files.exists(normalized) || !Files.isRegularFile(normalized)) {
                String rawQuery = exchange.getRequestURI().getRawQuery();
                String mappedRel = resolveMappedLocalPath(rawPath, rawQuery, decodedPath, relStr);
                if (mappedRel != null) {
                    Path mappedAbs = rootDir.resolve(mappedRel).toAbsolutePath().normalize();
                    if (mappedAbs.startsWith(rootDir) && Files.isRegularFile(mappedAbs)) {
                        Path mappedReal = mappedAbs.toRealPath();
                        Path relCheck = realRootDir.relativize(mappedReal);
                        if (mappedReal.startsWith(realRootDir)
                                && !FileStorage.isExcludedInternalFile(relCheck, mappedReal.getFileName().toString())) {
                            String location = "/" + encodeRedirectPath(mappedRel);
                            exchange.getResponseHeaders().set("Location", location);
                            exchange.getResponseHeaders().set("Cache-Control", "no-store");
                            exchange.sendResponseHeaders(302, -1);
                            return;
                        }
                    }
                }
                String accept = exchange.getRequestHeaders().getFirst("Accept");
                if (accept != null && accept.toLowerCase(Locale.ROOT).contains("text/html")) {
                    sendHtmlNotFound(exchange, decodedPath, rawQuery);
                } else {
                    sendText(exchange, 404, "404 Not Found");
                }
                return;
            }

            // Kiểm tra symlink escape
            Path realFile = normalized.toRealPath();
            if (!realFile.startsWith(realRootDir)) {
                sendText(exchange, 403, "Forbidden");
                return;
            }

            // Chặn phục vụ tệp nội bộ/checkpoint/tệp tạm/nhạy cảm
            Path relPath = realRootDir.relativize(realFile);
            if (FileStorage.isExcludedInternalFile(relPath, realFile.getFileName().toString())) {
                sendText(exchange, 403, "Forbidden");
                return;
            }

            String contentType = detectMimeType(realFile.getFileName().toString());
            long length = Files.size(realFile);
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", contentType);
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");

            if ("HEAD".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(200, -1);
                return;
            }

            exchange.sendResponseHeaders(200, length);
            try (InputStream in = Files.newInputStream(realFile);
                 OutputStream out = exchange.getResponseBody()) {
                in.transferTo(out);
            }
        } catch (Exception e) {
            logger.warn("Lỗi xử lý request tĩnh: {}", e.getMessage());
            try {
                sendText(exchange, 500, "Internal Server Error");
            } catch (IOException ignored) {
            }
        } finally {
            exchange.close();
        }
    }

    public static String detectMimeType(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot >= 0) {
            String ext = fileName.substring(dot).toLowerCase(Locale.ROOT);
            String mapped = MIME_TYPES.get(ext);
            if (mapped != null) return mapped;
        }
        return "application/octet-stream";
    }

    private static void sendText(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendHtmlNotFound(HttpExchange exchange, String decodedPath, String rawQuery) throws IOException {
        String escapedPath = escapeHtml(decodedPath + (rawQuery != null && !rawQuery.isBlank() ? "?" + rawQuery : ""));
        String onlineLink = "";
        if (manifestStartOrigin != null && !manifestStartOrigin.isBlank()) {
            String fullOnline = manifestStartOrigin + decodedPath
                    + (rawQuery != null && !rawQuery.isBlank() ? "?" + rawQuery : "");
            onlineLink = "<p><a href=\"" + escapeHtml(fullOnline)
                    + "\" target=\"_blank\" rel=\"noopener\">Mở trang gốc trực tuyến</a></p>";
        }
        String html = """
                <!DOCTYPE html>
                <html lang="vi">
                <head>
                  <meta charset="utf-8">
                  <title>Trang chưa có trong bản sao offline — WebMirror</title>
                  <style>
                    body { font-family: system-ui, -apple-system, sans-serif; background: #f8fafc; color: #1e293b; margin: 0; padding: 48px 20px; }
                    .card { max-width: 640px; margin: 0 auto; background: #fff; border: 1px solid #e2e8f0; border-radius: 10px; padding: 28px; box-shadow: 0 2px 8px rgba(0,0,0,0.04); }
                    h1 { margin-top: 0; font-size: 20px; color: #b91c1c; }
                    code { background: #f1f5f9; padding: 2px 6px; border-radius: 4px; word-break: break-all; }
                    .btn { display: inline-block; margin-top: 12px; padding: 10px 16px; background: #2563eb; color: #fff; text-decoration: none; border-radius: 6px; font-weight: 600; }
                    .btn:hover { background: #1d4ed8; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <h1>Trang chưa được tải trong bản sao offline (404)</h1>
                    <p>Đường dẫn <code>%s</code> không có trong bản sao cục bộ này (có thể do vượt quá giới hạn độ sâu hoặc giới hạn số trang HTML tối đa khi thu thập).</p>
                    <a class="btn" href="/">← Quay lại trang chủ bản sao</a>
                    %s
                  </div>
                </body>
                </html>
                """.formatted(escapedPath, onlineLink);
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(404, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private String resolveMappedLocalPath(String rawPath, String rawQuery, String decodedPath, String relStr) {
        if (rawQuery != null && !rawQuery.isBlank()) {
            String byRawWithQuery = manifestPathToLocal.get(rawPath + "?" + rawQuery);
            if (byRawWithQuery != null) return byRawWithQuery;
            String byDecWithQuery = manifestPathToLocal.get(decodedPath + "?" + rawQuery);
            if (byDecWithQuery != null) return byDecWithQuery;
        }
        String byRaw = manifestPathToLocal.get(rawPath);
        if (byRaw != null) return byRaw;
        String byDec = manifestPathToLocal.get(decodedPath);
        if (byDec != null) return byDec;

        // Thử thêm đuôi .html cho các đường dẫn sạch (ví dụ /tin-moi.epi -> tin-moi.epi.html)
        if (!relStr.isEmpty() && !relStr.endsWith("/") && !relStr.endsWith(".html")) {
            Path htmlCandidate = rootDir.resolve(relStr + ".html").toAbsolutePath().normalize();
            if (htmlCandidate.startsWith(rootDir) && Files.isRegularFile(htmlCandidate)) {
                return relStr + ".html";
            }
        }
        return null;
    }

    private static String loadManifestRoutes(Path rootDir, Map<String, String> pathToLocal) {
        Path manifestFile = rootDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifestFile)) {
            return null;
        }
        try {
            ManifestData manifest = JsonUtil.MAPPER.readValue(
                    Files.readString(manifestFile, StandardCharsets.UTF_8),
                    ManifestData.class
            );
            if (manifest == null) return null;

            String primaryHost = UrlUtils.extractHostname(manifest.startUrl);
            String startOrigin = null;
            if (manifest.startUrl != null && !manifest.startUrl.isBlank()) {
                try {
                    startOrigin = UrlUtils.extractOrigin(manifest.startUrl);
                } catch (Exception ignored) {
                }
            }

            if (manifest.entries != null) {
                for (ManifestEntry e : manifest.entries) {
                    if (e == null || e.getLocalPath() == null || e.getLocalPath().isBlank()) continue;
                    if (!"downloaded".equals(e.getStatus()) && !"alias".equals(e.getStatus())) continue;
                    String localRel = e.getLocalPath().replace('\\', '/');
                    registerRouteUrl(e.getNormalizedUrl(), primaryHost, localRel, pathToLocal);
                    registerRouteUrl(e.getFinalUrl(), primaryHost, localRel, pathToLocal);
                    registerRouteUrl(e.getOriginalUrl(), primaryHost, localRel, pathToLocal);
                }
            }
            return startOrigin;
        } catch (Exception ex) {
            logger.debug("Không thể nạp bảng ánh xạ route từ manifest.json: {}", ex.getMessage());
            return null;
        }
    }

    private static void registerRouteUrl(
            String url,
            String primaryHost,
            String localRel,
            Map<String, String> pathToLocal
    ) {
        if (url == null || url.isBlank()) return;
        if (primaryHost != null && !UrlUtils.isSameHostname(url, primaryHost)) return;
        try {
            URI uri = UrlUtils.parseLenientUri(url.trim());
            String rawPath = uri.getRawPath();
            if (rawPath == null || rawPath.isEmpty()) rawPath = "/";
            String decodedPath = PathMapper.decodePercentSafe(rawPath);
            String rawQuery = uri.getRawQuery();

            if (rawQuery != null && !rawQuery.isBlank()) {
                pathToLocal.putIfAbsent(rawPath + "?" + rawQuery, localRel);
                pathToLocal.putIfAbsent(decodedPath + "?" + rawQuery, localRel);
            }
            pathToLocal.putIfAbsent(rawPath, localRel);
            pathToLocal.putIfAbsent(decodedPath, localRel);

            // Hỗ trợ chuyển hướng nội bộ trang bài viết (ví dụ: -c12345.epi <-> -r12345.epi)
            Matcher m = BAOMOI_CONTENT_EPI.matcher(rawPath);
            if (m.matches()) {
                String redirectAlias = m.group(1) + "-r" + m.group(2) + ".epi";
                pathToLocal.putIfAbsent(redirectAlias, localRel);
            }
        } catch (Exception ignored) {
        }
    }

    private static String encodeRedirectPath(String relPosix) {
        byte[] bytes = relPosix.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 16);
        for (byte b : bytes) {
            int c = b & 0xFF;
            boolean safe = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '/' || c == '-' || c == '_' || c == '.' || c == '~';
            if (safe) {
                sb.append((char) c);
            } else {
                sb.append(String.format("%%%02X", c));
            }
        }
        return sb.toString();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
