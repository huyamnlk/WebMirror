package vn.edu.webmirror.server;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import vn.edu.webmirror.config.ServeConfig;
import vn.edu.webmirror.storage.FileStorage;
import vn.edu.webmirror.storage.PathMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private final Path rootDir;
    private final Path realRootDir;
    private final HttpServer server;
    private final ExecutorService executor;
    private final String host;
    private final int port;

    public MirrorHttpServer(ServeConfig config) throws IOException {
        this.rootDir = config.directory().toAbsolutePath().normalize();
        if (!Files.isDirectory(this.rootDir)) {
            throw new NoSuchFileException("Thư mục bản sao không tồn tại: " + this.rootDir);
        }
        this.realRootDir = this.rootDir.toRealPath();
        this.server = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 0);
        this.executor = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "webmirror-static-srv");
            t.setDaemon(true);
            return t;
        });
        this.server.setExecutor(this.executor);
        this.server.createContext("/", this::handleRequest);
        this.host = server.getAddress().getHostString();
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
                sendText(exchange, 404, "404 Not Found");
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
}
