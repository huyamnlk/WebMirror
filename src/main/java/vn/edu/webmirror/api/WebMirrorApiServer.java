package vn.edu.webmirror.api;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import vn.edu.webmirror.model.JobModels.*;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.model.ProgressEvent;
import vn.edu.webmirror.service.ApiException;
import vn.edu.webmirror.service.JobManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * REST API + SSE Server viết thuần bằng Java (com.sun.net.httpserver.HttpServer + Virtual Threads).
 * Mặc định bind tại 127.0.0.1:8000.
 * Không phục vụ HTML bản sao trên origin API (mỗi bản sao dùng MirrorHttpServer ở cổng riêng).
 */
public class WebMirrorApiServer implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(WebMirrorApiServer.class);

    private final JobManager manager;
    private final HttpServer server;
    private final ExecutorService executor;
    private final String host;
    private final int port;
    private volatile boolean closed = false;

    public WebMirrorApiServer(String host, int port, Path dataDir, Path mirrorsDir) throws IOException {
        this(host, port, dataDir, mirrorsDir, dataDir.resolve("exports"));
    }

    public WebMirrorApiServer(String host, int port, Path dataDir, Path mirrorsDir, Path exportsDir) throws IOException {
        this.manager = new JobManager(dataDir, mirrorsDir, exportsDir, host);
        this.server = HttpServer.create(new InetSocketAddress(host, port), 0);
        // Dùng Virtual Threads (Java 21) để các kết nối SSE dài hạn không chiếm dụng fixed pool
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(this.executor);
        this.server.createContext("/api/", this::handleApi);
        String rawHost = server.getAddress().getHostString();
        this.host = ("0:0:0:0:0:0:0:0".equals(rawHost) || "::".equals(rawHost)) ? "0.0.0.0" : rawHost;
        this.port = server.getAddress().getPort();
    }

    public void start() {
        server.start();
        logger.info("WebMirror API Server đang chạy tại {}", getBaseUrl());
    }

    public String getHost() { return host; }
    public int getPort() { return port; }
    public String getBaseUrl() { return "http://" + host + ":" + port; }
    public JobManager getManager() { return manager; }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        server.stop(0);
        executor.shutdownNow();
        manager.close();
        logger.info("WebMirror API Server đã dừng.");
    }

    private void handleApi(HttpExchange exchange) {
        try {
            String method = exchange.getRequestMethod().toUpperCase();
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();

            if ("OPTIONS".equals(method)) {
                addCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            addCorsHeaders(exchange);

            String remoteIp = exchange.getRemoteAddress() != null && exchange.getRemoteAddress().getAddress() != null
                    ? exchange.getRemoteAddress().getAddress().getHostAddress()
                    : "";
            if (!remoteIp.isEmpty() && !"127.0.0.1".equals(remoteIp) && !"0:0:0:0:0:0:0:1".equals(remoteIp)) {
                logger.info("[LAN Client {}] {} {}", remoteIp, method, path);
            }

            if ("GET".equals(method) && "/api/health".equals(path)) {
                sendJson(exchange, 200, Map.of("status", "ok", "version", "2.0.0"));
                return;
            }

            if ("GET".equals(method) && "/api/jobs".equals(path)) {
                sendJson(exchange, 200, manager.listJobs());
                return;
            }

            if ("POST".equals(method) && "/api/jobs".equals(path)) {
                CreateJobRequest req = readJsonBody(exchange, CreateJobRequest.class, false);
                JobRecord created = manager.createAndStart(req);
                sendJson(exchange, 200, created);
                return;
            }

            if ("DELETE".equals(method) && "/api/jobs".equals(path)) {
                sendJson(exchange, 200, manager.deleteJobsBatch(null, true));
                return;
            }

            if ("POST".equals(method) && "/api/jobs/delete-batch".equals(path)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> body = readJsonBody(exchange, Map.class, true);
                boolean deleteAll = body != null && Boolean.TRUE.equals(body.get("delete_all"));
                java.util.List<String> ids = new java.util.ArrayList<>();
                if (body != null && body.get("job_ids") instanceof java.util.List<?> rawList) {
                    for (Object item : rawList) {
                        if (item != null) ids.add(item.toString());
                    }
                }
                sendJson(exchange, 200, manager.deleteJobsBatch(ids, deleteAll));
                return;
            }

            if (path.startsWith("/api/jobs/")) {
                String rest = path.substring("/api/jobs/".length());
                String[] parts = rest.split("/");
                if (parts.length == 1 && !parts[0].isBlank()) {
                    String jobId = parts[0];
                    if ("GET".equals(method)) {
                        JobDetailDto detail = manager.getJobDetail(jobId);
                        if (detail.mirrorUrl != null) {
                            detail.mirrorUrl = adaptMirrorUrlForClient(detail.mirrorUrl, exchange);
                        }
                        sendJson(exchange, 200, detail);
                        return;
                    }
                    if ("DELETE".equals(method)) {
                        sendJson(exchange, 200, manager.deleteJob(jobId));
                        return;
                    }
                } else if (parts.length == 2 && !parts[0].isBlank()) {
                    String jobId = parts[0];
                    String action = parts[1];

                    if ("POST".equals(method) && "stop".equals(action)) {
                        sendJson(exchange, 200, manager.stopJob(jobId));
                        return;
                    }
                    if ("POST".equals(method) && "resume".equals(action)) {
                        sendJson(exchange, 200, manager.resumeJob(jobId));
                        return;
                    }
                    if ("POST".equals(method) && "retry-failed".equals(action)) {
                        RetryFailedRequest req = readJsonBody(exchange, RetryFailedRequest.class, true);
                        sendJson(exchange, 200, manager.retryFailedJob(jobId, req != null ? req.allowedAssetHosts : null));
                        return;
                    }
                    if ("POST".equals(method) && "verify".equals(action)) {
                        VerifyRequest req = readJsonBody(exchange, VerifyRequest.class, true);
                        sendJson(exchange, 200, manager.verifyJob(jobId, req != null ? req : new VerifyRequest()));
                        return;
                    }
                    if ("POST".equals(method) && "open-mirror".equals(action)) {
                        String mirrorUrl = adaptMirrorUrlForClient(manager.openMirror(jobId), exchange);
                        sendJson(exchange, 200, Map.of("mirror_url", mirrorUrl));
                        return;
                    }
                    if ("GET".equals(method) && "export-zip".equals(action)) {
                        handleExportZip(exchange, jobId);
                        return;
                    }
                    if ("GET".equals(method) && "report".equals(action)) {
                        handleReport(exchange, jobId, query);
                        return;
                    }
                    if ("GET".equals(method) && "events".equals(action)) {
                        handleSse(exchange, jobId);
                        return;
                    }
                }
            }

            sendError(exchange, 404, "Endpoint không tồn tại: " + method + " " + path);
        } catch (ApiException ae) {
            sendError(exchange, ae.getStatusCode(), ae.getMessage());
        } catch (IllegalArgumentException iae) {
            sendError(exchange, 400, iae.getMessage());
        } catch (Exception e) {
            logger.error("Lỗi xử lý API request: {}", e.getMessage(), e);
            sendError(exchange, 500, "Lỗi nội bộ server: " + e.getMessage());
        }
    }

    private void handleExportZip(HttpExchange exchange, String jobId) throws IOException {
        JobRecord job = manager.getRegistry().get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        Path zipPath = manager.exportZip(jobId);
        long size = Files.size(zipPath);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/zip");
        headers.set("Content-Disposition", "attachment; filename=\"" + job.mirrorName + ".zip\"");
        exchange.sendResponseHeaders(200, size);
        try (InputStream in = Files.newInputStream(zipPath);
             OutputStream out = exchange.getResponseBody()) {
            in.transferTo(out);
        } finally {
            exchange.close();
        }
    }

    private void handleReport(HttpExchange exchange, String jobId, String query) throws IOException {
        String format = parseQueryParam(query, "format");
        if (format == null || format.isBlank()) {
            format = "json";
        }
        if ("md".equals(format)) {
            String md = manager.getMarkdownReport(jobId);
            byte[] bytes = md.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/markdown; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            } finally {
                exchange.close();
            }
            return;
        }
        if ("json".equals(format)) {
            sendJson(exchange, 200, manager.getJobDetail(jobId));
            return;
        }
        throw new IllegalArgumentException("Tham số format chỉ hỗ trợ 'json' hoặc 'md'");
    }

    private void handleSse(HttpExchange exchange, String jobId) throws IOException {
        try (JobManager.EventSubscription sub = manager.subscribeEvents(jobId)) {
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "text/event-stream; charset=utf-8");
            headers.set("Cache-Control", "no-cache");
            headers.set("Connection", "keep-alive");
            headers.set("X-Accel-Buffering", "no");
            exchange.sendResponseHeaders(200, 0);

            OutputStream out = exchange.getResponseBody();
            for (ProgressEvent ev : sub.getBacklog()) {
                writeSseEvent(out, ev);
            }
            out.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();

            while (!closed && !Thread.currentThread().isInterrupted()) {
                ProgressEvent ev = sub.getQueue().poll(10, TimeUnit.SECONDS);
                if (ev != null) {
                    writeSseEvent(out, ev);
                } else {
                    out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
        } catch (IOException clientDisconnected) {
            // Client ngắt kết nối SSE -> EventSubscription.close() tự dọn subscriber
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private static void writeSseEvent(OutputStream out, ProgressEvent ev) throws IOException {
        String json = JsonUtil.MAPPER.writeValueAsString(ev);
        byte[] payload = ("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        out.write(payload);
        out.flush();
    }

    private static <T> T readJsonBody(HttpExchange exchange, Class<T> clazz, boolean allowEmpty) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String body = new String(raw, StandardCharsets.UTF_8).trim();
        if (body.isEmpty()) {
            if (allowEmpty) return null;
            throw new IllegalArgumentException("Thiếu nội dung JSON trong request body");
        }
        try {
            return JsonUtil.MAPPER.readValue(body, clazz);
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON không hợp lệ: " + e.getMessage());
        }
    }

    private static String parseQueryParam(String rawQuery, String key) {
        if (rawQuery == null || rawQuery.isBlank()) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            if (key.equals(k)) {
                return v;
            }
        }
        return null;
    }

    private static void sendJson(HttpExchange exchange, int statusCode, Object payload) throws IOException {
        byte[] bytes = JsonUtil.MAPPER.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static void addCorsHeaders(HttpExchange exchange) {
        Headers h = exchange.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Content-Type");
    }

    /**
     * Khi Server lắng nghe trên 0.0.0.0 (LAN), chuyển host trong mirror_url về đúng địa chỉ IP/Host
     * mà máy Client đã dùng để kết nối (dựa trên HTTP Host header) để trình duyệt trên máy Client mở được trực tiếp.
     */
    private static String adaptMirrorUrlForClient(String rawMirrorUrl, HttpExchange exchange) {
        if (rawMirrorUrl == null || rawMirrorUrl.isBlank()) return rawMirrorUrl;
        String reqHostHeader = exchange.getRequestHeaders().getFirst("Host");
        if (reqHostHeader == null || reqHostHeader.isBlank()) return rawMirrorUrl;
        String clientSeenHost = reqHostHeader.trim();
        if (clientSeenHost.startsWith("[")) {
            int close = clientSeenHost.indexOf(']');
            if (close > 0) clientSeenHost = clientSeenHost.substring(0, close + 1);
        } else {
            int colon = clientSeenHost.lastIndexOf(':');
            if (colon > 0) clientSeenHost = clientSeenHost.substring(0, colon);
        }
        if (clientSeenHost.isBlank()) return rawMirrorUrl;
        try {
            java.net.URI u = java.net.URI.create(rawMirrorUrl);
            int p = u.getPort();
            String path = u.getRawPath() != null && !u.getRawPath().isEmpty() ? u.getRawPath() : "/";
            return u.getScheme() + "://" + clientSeenHost + (p > 0 ? ":" + p : "") + path;
        } catch (Exception e) {
            return rawMirrorUrl;
        }
    }

    private static void sendError(HttpExchange exchange, int statusCode, String detail) {
        try {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("detail", detail != null ? detail : "Lỗi không xác định");
            sendJson(exchange, statusCode, err);
        } catch (IOException ignored) {
            exchange.close();
        }
    }
}
