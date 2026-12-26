package vn.edu.webmirror.net;

import vn.edu.webmirror.config.CrawlConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Bộ tải HTTP/HTTPS thread-safe dùng java.net.http.HttpClient (Java 21):
 * - Tái sử dụng kết nối TCP/TLS (connection pooling / Keep-Alive mặc định của HttpClient).
 * - Kiểm tra chứng chỉ TLS mặc định (không trust-all).
 * - Timeout kết nối và đọc body hữu hạn.
 * - Kiểm soát từng bước redirect (Redirect.NEVER), kiểm tra scope trước mỗi hop, chống vòng lặp.
 * - Retry có chọn lọc cho lỗi tạm thời & HTTP 429/500/502/503/504 với Retry-After + exponential backoff.
 * - Rate-limit độc lập theo từng hostname khi chạy đa luồng.
 * - Streaming qua tệp tạm .part, kiểm soát byte thực nhận, dọn .part khi lỗi/hủy/vượt giới hạn.
 */
public class HttpDownloader implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(HttpDownloader.class);

    public static final Set<Integer> TRANSIENT_STATUS_CODES = Set.of(429, 500, 502, 503, 504);
    public static final Set<Integer> REDIRECT_STATUS_CODES = Set.of(301, 302, 303, 307, 308);
    public static final Set<String> HTML_MIME_TYPES = Set.of("text/html", "application/xhtml+xml");
    public static final double MAX_RETRY_AFTER_SECONDS = 30.0;
    private static final int STREAM_CHUNK_SIZE = 16 * 1024;

    private final CrawlConfig config;
    private final HttpClient httpClient;
    private final RobotsChecker robots;
    private final Object rateLock = new Object();
    private final Map<String, Long> hostNextAllowedNanos = new HashMap<>();
    private final ScheduledExecutorService bodyTimeoutScheduler;

    @FunctionalInterface
    public interface TargetAllocator {
        AllocatedTarget allocate(String finalUrl, String contentType, boolean isHtml);
    }

    public record AllocatedTarget(String relPosix, Path absPath) {}

    public HttpDownloader(CrawlConfig config) {
        this.config = config;
        Duration connectTimeout = Duration.ofMillis(Math.max(500L, (long) (config.getTimeoutSeconds() * 1000)));
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        this.robots = new RobotsChecker(httpClient, config);
        this.bodyTimeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "webmirror-body-timeout");
            t.setDaemon(true);
            return t;
        });
    }

    public RobotsChecker getRobots() {
        return robots;
    }

    @Override
    public void close() {
        bodyTimeoutScheduler.shutdownNow();
        httpClient.close();
    }

    public static boolean isHtmlContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        String mime = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return HTML_MIME_TYPES.contains(mime);
    }

    public static String classifyResourceType(String contentType, String fallbackHint) {
        return classifyResourceType(contentType, null, fallbackHint);
    }

    public static String classifyResourceType(String contentType, String url, String fallbackHint) {
        if (contentType != null && !contentType.isBlank()) {
            String mime = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (HTML_MIME_TYPES.contains(mime)) return "html";
            if ("text/css".equals(mime)) return "css";
            if (mime.contains("javascript") || "application/ecmascript".equals(mime)) return "js";
            if (mime.startsWith("image/")) return "image";
            if (mime.startsWith("font/") || mime.contains("font-woff")
                    || "application/vnd.ms-fontobject".equals(mime)
                    || "application/x-font-ttf".equals(mime)
                    || "application/x-font-otf".equals(mime)) {
                return "font";
            }
        }
        return inferAssetTypeFromUrl(url, fallbackHint);
    }

    public static String inferAssetTypeFromUrl(String url, String fallbackHint) {
        if (fallbackHint != null && !fallbackHint.isBlank() && !"other".equals(fallbackHint)) {
            return fallbackHint;
        }
        if (url != null && !url.isBlank()) {
            String p = url;
            int hIdx = p.indexOf('#');
            if (hIdx >= 0) p = p.substring(0, hIdx);
            int qIdx = p.indexOf('?');
            if (qIdx >= 0) p = p.substring(0, qIdx);
            String low = p.toLowerCase(Locale.ROOT);
            if (low.endsWith(".css")) return "css";
            if (low.endsWith(".js") || low.endsWith(".mjs")) return "js";
            if (low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg")
                    || low.endsWith(".gif") || low.endsWith(".webp") || low.endsWith(".avif")
                    || low.endsWith(".svg") || low.endsWith(".ico")) {
                return "image";
            }
            if (low.endsWith(".woff2") || low.endsWith(".woff") || low.endsWith(".ttf")
                    || low.endsWith(".otf") || low.endsWith(".eot")) {
                return "font";
            }
        }
        return fallbackHint != null ? fallbackHint : "other";
    }

    public static String extractCharset(String contentType) {
        if (contentType == null) return "utf-8";
        for (String part : contentType.split(";")) {
            String trimmed = part.trim();
            if (trimmed.toLowerCase(Locale.ROOT).startsWith("charset=")) {
                String cs = trimmed.substring("charset=".length()).trim();
                if (cs.startsWith("\"") && cs.endsWith("\"") && cs.length() >= 2) {
                    cs = cs.substring(1, cs.length() - 1);
                }
                if (!cs.isBlank()) {
                    try {
                        Charset.forName(cs);
                        return cs;
                    } catch (Exception ignored) {
                        return "utf-8";
                    }
                }
            }
        }
        return "utf-8";
    }

    public static Double parseRetryAfter(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        String raw = headerValue.trim();
        if (raw.matches("\\d+")) {
            double secs = Double.parseDouble(raw);
            return Math.min(secs, MAX_RETRY_AFTER_SECONDS);
        }
        try {
            ZonedDateTime dt = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME);
            double delta = Duration.between(Instant.now(), dt.toInstant()).toMillis() / 1000.0;
            return Math.min(Math.max(delta, 0.0), MAX_RETRY_AFTER_SECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean sleepInterruptible(double seconds, AtomicBoolean stopFlag) {
        if (seconds <= 0) {
            return stopFlag != null && stopFlag.get();
        }
        long endNanos = System.nanoTime() + (long) (seconds * 1_000_000_000L);
        while (System.nanoTime() < endNanos) {
            if (stopFlag != null && stopFlag.get()) {
                return true;
            }
            long remainMs = Math.max(1L, Math.min(50L, (endNanos - System.nanoTime()) / 1_000_000L));
            try {
                Thread.sleep(remainMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return true;
            }
        }
        return stopFlag != null && stopFlag.get();
    }

    private boolean throttleHost(String url, AtomicBoolean stopFlag) {
        if (config.getDelaySeconds() <= 0) {
            return stopFlag != null && stopFlag.get();
        }
        String host = UrlUtils.extractHostname(url);
        if (host == null) host = "";
        long delayNanos = (long) (config.getDelaySeconds() * 1_000_000_000L);
        long waitNanos;
        synchronized (rateLock) {
            long now = System.nanoTime();
            long nextAllowed = hostNextAllowedNanos.getOrDefault(host, now);
            waitNanos = Math.max(0L, nextAllowed - now);
            hostNextAllowedNanos.put(host, Math.max(now, nextAllowed) + delayNanos);
        }
        if (waitNanos > 0) {
            return sleepInterruptible(waitNanos / 1_000_000_000.0, stopFlag);
        }
        return stopFlag != null && stopFlag.get();
    }

    private record AttemptOutcome(
            HttpResponse<InputStream> response,
            String error,
            int attempts,
            boolean stopped
    ) {}

    private AttemptOutcome requestOnceWithRetries(String url, String referer, AtomicBoolean stopFlag) {
        int maxAttempts = config.getRetries() + 1;
        String lastError = null;
        int attempts = 0;
        Duration reqTimeout = Duration.ofMillis(Math.max(500L, (long) (config.getTimeoutSeconds() * 1000)));

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (throttleHost(url, stopFlag)) {
                return new AttemptOutcome(null, "Đã dừng theo yêu cầu", attempts, true);
            }
            attempts++;

            HttpResponse<InputStream> resp;
            try {
                HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(UrlUtils.parseLenientUri(url))
                        .GET()
                        .timeout(reqTimeout)
                        .header("User-Agent", config.getUserAgent())
                        .header("Accept", "*/*")
                        .header("Accept-Encoding", "gzip, deflate");
                if (referer != null && !referer.isBlank()) {
                    reqBuilder.header("Referer", referer);
                }
                HttpRequest req = reqBuilder.build();
                resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            } catch (javax.net.ssl.SSLException sslEx) {
                // Không retry lỗi chứng chỉ TLS
                return new AttemptOutcome(null, sslEx.getClass().getSimpleName() + ": " + sslEx.getMessage(), attempts, false);
            } catch (IOException ioEx) {
                lastError = ioEx.getClass().getSimpleName() + ": " + ioEx.getMessage();
                if (attempt < maxAttempts - 1) {
                    double wait = Math.min(0.5 * Math.pow(2, attempt), 10.0);
                    logger.warn("Lỗi tạm thời khi tải {} ({}). Thử lại sau {}s ({}/{}).",
                            url, lastError, wait, attempt + 1, config.getRetries());
                    if (sleepInterruptible(wait, stopFlag)) {
                        return new AttemptOutcome(null, "Đã dừng theo yêu cầu", attempts, true);
                    }
                    continue;
                }
                return new AttemptOutcome(null, lastError, attempts, false);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new AttemptOutcome(null, "Đã dừng theo yêu cầu", attempts, true);
            } catch (Exception ex) {
                return new AttemptOutcome(null, ex.getClass().getSimpleName() + ": " + ex.getMessage(), attempts, false);
            }

            int code = resp.statusCode();
            if (TRANSIENT_STATUS_CODES.contains(code)) {
                Double retryAfter = (code == 429)
                        ? parseRetryAfter(resp.headers().firstValue("Retry-After").orElse(null))
                        : null;
                closeQuietly(resp.body());
                if (attempt < maxAttempts - 1) {
                    double wait = (retryAfter != null)
                            ? retryAfter
                            : Math.min(0.5 * Math.pow(2, attempt), 10.0);
                    logger.warn("HTTP {} khi tải {}. Chờ {}s trước khi thử lại ({}/{}).",
                            code, url, wait, attempt + 1, config.getRetries());
                    if (sleepInterruptible(wait, stopFlag)) {
                        return new AttemptOutcome(null, "Đã dừng theo yêu cầu", attempts, true);
                    }
                    continue;
                }
                return new AttemptOutcome(null, "HTTP " + code + " sau " + attempts + " lần thử", attempts, false);
            }

            return new AttemptOutcome(resp, null, attempts, false);
        }

        return new AttemptOutcome(null, lastError != null ? lastError : "Lỗi không xác định", attempts, false);
    }

    public FetchResult fetchToFile(
            String url,
            Predicate<String> scopeChecker,
            TargetAllocator allocateTarget,
            boolean expectHtmlOnly,
            Function<String, AllocatedTarget> existingLookup,
            AtomicBoolean stopFlag
    ) {
        String currentUrl = url;
        List<String> redirectChain = new ArrayList<>();
        Set<String> visitedInChain = new HashSet<>();
        visitedInChain.add(currentUrl);
        int totalAttempts = 0;

        for (int hop = 0; hop <= config.getMaxRedirects(); hop++) {
            if (stopFlag != null && stopFlag.get()) {
                FetchResult r = FetchResult.of("stopped", url, currentUrl);
                r.redirectChain = redirectChain;
                r.attempts = totalAttempts;
                r.error = "Đã dừng theo yêu cầu";
                return r;
            }

            if (!robots.isAllowed(currentUrl)) {
                FetchResult r = FetchResult.of("robots_blocked", url, currentUrl);
                r.redirectChain = redirectChain;
                r.attempts = totalAttempts;
                r.error = "Bị chặn bởi robots.txt";
                return r;
            }

            String assetReferer = null;
            if (!expectHtmlOnly) {
                try {
                    assetReferer = UrlUtils.extractOrigin(config.getStartUrl()) + "/";
                } catch (Exception ignored) {
                }
            }
            AttemptOutcome outcome = requestOnceWithRetries(currentUrl, assetReferer, stopFlag);
            totalAttempts += outcome.attempts();

            if (outcome.stopped()) {
                FetchResult r = FetchResult.of("stopped", url, currentUrl);
                r.redirectChain = redirectChain;
                r.attempts = totalAttempts;
                r.error = "Đã dừng theo yêu cầu";
                return r;
            }
            if (outcome.response() == null) {
                FetchResult r = FetchResult.of("failed", url, currentUrl);
                r.redirectChain = redirectChain;
                r.attempts = totalAttempts;
                r.error = outcome.error() != null ? outcome.error() : "Không thể gửi yêu cầu HTTP";
                return r;
            }

            HttpResponse<InputStream> resp = outcome.response();
            int statusCode = resp.statusCode();
            Optional<String> locationOpt = resp.headers().firstValue("Location");

            if (REDIRECT_STATUS_CODES.contains(statusCode) && locationOpt.isPresent() && !locationOpt.get().isBlank()) {
                String location = locationOpt.get();
                closeQuietly(resp.body());

                UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(location, currentUrl);
                if (!"http".equals(resolved.kind()) || resolved.normalizedUrl() == null) {
                    FetchResult r = FetchResult.of("failed", url, currentUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.attempts = totalAttempts;
                    r.error = "Location redirect không hợp lệ: " + location;
                    return r;
                }

                String nextUrl = resolved.normalizedUrl();
                redirectChain.add(nextUrl);

                if (!scopeChecker.test(nextUrl)) {
                    FetchResult r = FetchResult.of("out_of_scope_redirect", url, nextUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.attempts = totalAttempts;
                    r.error = "Redirect sang ngoài phạm vi: " + nextUrl;
                    return r;
                }

                if (!visitedInChain.add(nextUrl)) {
                    FetchResult r = FetchResult.of("failed", url, nextUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.attempts = totalAttempts;
                    r.error = "Phát hiện vòng lặp redirect tới " + nextUrl;
                    return r;
                }

                if (existingLookup != null) {
                    AllocatedTarget existing = existingLookup.apply(nextUrl);
                    if (existing != null) {
                        FetchResult r = FetchResult.of("alias", url, nextUrl);
                        r.redirectChain = redirectChain;
                        r.httpStatus = statusCode;
                        r.attempts = totalAttempts;
                        r.localRelPath = existing.relPosix();
                        r.localAbsPath = existing.absPath();
                        return r;
                    }
                }

                if (hop == config.getMaxRedirects()) {
                    FetchResult r = FetchResult.of("failed", url, nextUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.attempts = totalAttempts;
                    r.error = "Vượt quá giới hạn " + config.getMaxRedirects() + " bước redirect";
                    return r;
                }

                currentUrl = nextUrl;
                continue;
            }

            try (InputStream rawStream = resp.body()) {
                String contentType = resp.headers().firstValue("Content-Type").orElse(null);
                String encoding = extractCharset(contentType);

                if (statusCode < 200 || statusCode >= 300) {
                    FetchResult r = FetchResult.of("failed", url, currentUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.contentType = contentType;
                    r.attempts = totalAttempts;
                    r.error = "HTTP " + statusCode;
                    return r;
                }

                boolean isHtml = isHtmlContentType(contentType);
                if (expectHtmlOnly && !isHtml) {
                    FetchResult r = FetchResult.of("non_html", url, currentUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.contentType = contentType;
                    r.attempts = totalAttempts;
                    r.error = "Bỏ qua liên kết điều hướng không phải HTML (" + (contentType != null ? contentType : "unknown") + ")";
                    return r;
                }

                Optional<String> clHeader = resp.headers().firstValue("Content-Length");
                if (clHeader.isPresent() && clHeader.get().trim().matches("\\d+")) {
                    long cl = Long.parseLong(clHeader.get().trim());
                    if (cl > config.getMaxSizeBytes()) {
                        FetchResult r = FetchResult.of("too_large", url, currentUrl);
                        r.redirectChain = redirectChain;
                        r.httpStatus = statusCode;
                        r.contentType = contentType;
                        r.attempts = totalAttempts;
                        r.error = "Content-Length (" + cl + " bytes) vượt giới hạn " + config.getMaxSizeBytes() + " bytes";
                        return r;
                    }
                }

                AllocatedTarget target = allocateTarget.allocate(currentUrl, contentType, isHtml);
                Path targetPath = target.absPath();
                if (targetPath.getParent() != null) {
                    Files.createDirectories(targetPath.getParent());
                }
                Path partPath = targetPath.resolveSibling(
                        targetPath.getFileName() + "." + UUID.randomUUID().toString().substring(0, 8) + ".part"
                );

                // Giải nén gzip/deflate nếu server trả về Content-Encoding
                String contentEncoding = resp.headers().firstValue("Content-Encoding").orElse("").trim().toLowerCase(Locale.ROOT);
                InputStream bodyStream = rawStream;
                if ("gzip".equals(contentEncoding)) {
                    bodyStream = new GZIPInputStream(rawStream);
                } else if ("deflate".equals(contentEncoding)) {
                    bodyStream = new InflaterInputStream(rawStream);
                }

                // Đặt watchdog timeout đọc body hữu hạn (tránh treo vô hạn khi server gửi chậm)
                long bodyTimeoutMs = Math.max(2000L, (long) (config.getTimeoutSeconds() * 1000L * 2));
                AtomicBoolean timedOut = new AtomicBoolean(false);
                ScheduledFuture<?> timeoutTask = bodyTimeoutScheduler.schedule(() -> {
                    timedOut.set(true);
                    closeQuietly(rawStream);
                }, bodyTimeoutMs, TimeUnit.MILLISECONDS);

                long totalBytes = 0;
                try (InputStream in = bodyStream; OutputStream out = Files.newOutputStream(partPath)) {
                    byte[] buf = new byte[STREAM_CHUNK_SIZE];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (stopFlag != null && stopFlag.get()) {
                            throw new StoppedException();
                        }
                        totalBytes += n;
                        if (totalBytes > config.getMaxSizeBytes()) {
                            throw new OversizeException(
                                    "Kích thước thực nhận vượt giới hạn " + config.getMaxSizeBytes() + " bytes"
                            );
                        }
                        out.write(buf, 0, n);
                    }
                } catch (StoppedException se) {
                    Files.deleteIfExists(partPath);
                    FetchResult r = FetchResult.of("stopped", url, currentUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.contentType = contentType;
                    r.sizeBytes = totalBytes;
                    r.attempts = totalAttempts;
                    r.error = "Đã dừng theo yêu cầu";
                    return r;
                } catch (OversizeException oe) {
                    Files.deleteIfExists(partPath);
                    FetchResult r = FetchResult.of("too_large", url, currentUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.contentType = contentType;
                    r.sizeBytes = totalBytes;
                    r.attempts = totalAttempts;
                    r.error = oe.getMessage();
                    return r;
                } catch (Exception ex) {
                    Files.deleteIfExists(partPath);
                    FetchResult r = FetchResult.of("failed", url, currentUrl);
                    r.redirectChain = redirectChain;
                    r.httpStatus = statusCode;
                    r.contentType = contentType;
                    r.sizeBytes = totalBytes;
                    r.attempts = totalAttempts;
                    r.error = timedOut.get()
                            ? "Quá thời gian đọc nội dung phản hồi (" + bodyTimeoutMs + " ms)"
                            : "Lỗi khi ghi tệp: " + ex.getMessage();
                    return r;
                } finally {
                    timeoutTask.cancel(false);
                }

                try {
                    Files.move(partPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicEx) {
                    Files.move(partPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
                }

                FetchResult r = FetchResult.of("ok", url, currentUrl);
                r.redirectChain = redirectChain;
                r.httpStatus = statusCode;
                r.contentType = contentType;
                r.encoding = encoding;
                r.sizeBytes = totalBytes;
                r.attempts = totalAttempts;
                r.localRelPath = target.relPosix();
                r.localAbsPath = targetPath;
                return r;
            } catch (IOException e) {
                FetchResult r = FetchResult.of("failed", url, currentUrl);
                r.redirectChain = redirectChain;
                r.httpStatus = statusCode;
                r.attempts = totalAttempts;
                r.error = "Lỗi luồng HTTP: " + e.getMessage();
                return r;
            }
        }

        FetchResult r = FetchResult.of("failed", url, currentUrl);
        r.redirectChain = redirectChain;
        r.attempts = totalAttempts;
        r.error = "Vượt quá giới hạn redirect";
        return r;
    }

    private static void closeQuietly(InputStream is) {
        if (is != null) {
            try {
                is.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class OversizeException extends Exception {
        OversizeException(String msg) { super(msg); }
    }

    private static final class StoppedException extends Exception {}
}
