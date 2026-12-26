package vn.edu.webmirror.ui.client;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import vn.edu.webmirror.model.JobModels.*;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.model.ProgressEvent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * REST + SSE Client cho Java Swing GUI gọi WebMirror API Server.
 * - Dùng java.net.http.HttpClient tái sử dụng kết nối.
 * - Bộ phân tích SSE đọc đúng ranh giới dòng và ranh giới message (dòng trống kết thúc message).
 * - Tự động kết nối lại SSE khi mất kết nối, báo trạng thái cho UI và dọn tài nguyên khi hủy.
 */
public class ApiClient implements AutoCloseable {
    private final String baseUrl;
    private final HttpClient httpClient;

    public ApiClient(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public boolean isHealthy() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/health"))
                    .GET()
                    .timeout(Duration.ofSeconds(2))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    public List<JobRecord> listJobs() throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs"))
                .GET()
                .timeout(Duration.ofSeconds(10))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        return JsonUtil.MAPPER.readValue(resp.body(), new TypeReference<>() {});
    }

    public JobRecord createJob(CreateJobRequest body) throws IOException, InterruptedException {
        String json = JsonUtil.MAPPER.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs"))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        return JsonUtil.MAPPER.readValue(resp.body(), JobRecord.class);
    }

    public JobDetailDto getJobDetail(String jobId) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs/" + jobId))
                .GET()
                .timeout(Duration.ofSeconds(10))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        return JsonUtil.MAPPER.readValue(resp.body(), JobDetailDto.class);
    }

    public JobRecord stopJob(String jobId) throws IOException, InterruptedException {
        return postControl("/api/jobs/" + jobId + "/stop", null, JobRecord.class);
    }

    public JobRecord resumeJob(String jobId) throws IOException, InterruptedException {
        return postControl("/api/jobs/" + jobId + "/resume", null, JobRecord.class);
    }

    public JobRecord retryFailed(String jobId, List<String> extraHosts) throws IOException, InterruptedException {
        RetryFailedRequest body = new RetryFailedRequest();
        body.allowedAssetHosts = extraHosts;
        return postControl("/api/jobs/" + jobId + "/retry-failed", body, JobRecord.class);
    }

    public Map<String, Object> verifyJob(String jobId, boolean runBrowser, int maxBrowserPages)
            throws IOException, InterruptedException {
        VerifyRequest body = new VerifyRequest();
        body.runBrowser = runBrowser;
        body.maxBrowserPages = maxBrowserPages;
        String json = JsonUtil.MAPPER.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs/" + jobId + "/verify"))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        return JsonUtil.MAPPER.readValue(resp.body(), new TypeReference<>() {});
    }

    public String openMirror(String jobId) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs/" + jobId + "/open-mirror"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .timeout(Duration.ofSeconds(10))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        JsonNode node = JsonUtil.MAPPER.readTree(resp.body());
        return node.get("mirror_url").asText();
    }

    public void downloadZip(String jobId, Path destFile) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs/" + jobId + "/export-zip"))
                .GET()
                .timeout(Duration.ofMinutes(2))
                .build();
        HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new IOException(extractErrorDetail(resp.statusCode(), err));
        }
        try (InputStream in = resp.body()) {
            Files.copy(in, destFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public String downloadReport(String jobId, String format) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs/" + jobId + "/report?format=" + format))
                .GET()
                .timeout(Duration.ofSeconds(15))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        return resp.body();
    }

    public Map<String, Object> deleteJob(String jobId) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs/" + jobId))
                .DELETE()
                .timeout(Duration.ofMinutes(2))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        return JsonUtil.MAPPER.readValue(resp.body(), new TypeReference<>() {});
    }

    public Map<String, Object> deleteJobsBatch(List<String> jobIds, boolean deleteAll)
            throws IOException, InterruptedException {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("job_ids", jobIds != null ? jobIds : List.of());
        payload.put("delete_all", deleteAll);
        String json = JsonUtil.MAPPER.writeValueAsString(payload);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs/delete-batch"))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMinutes(3))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        return JsonUtil.MAPPER.readValue(resp.body(), new TypeReference<>() {});
    }

    public SseHandle subscribeEvents(
            String jobId,
            Consumer<ProgressEvent> onEvent,
            Consumer<String> onStateChange
    ) {
        SseHandle handle = new SseHandle();
        Thread t = new Thread(() -> runSseLoop(jobId, handle, onEvent, onStateChange), "webmirror-sse-client-" + jobId);
        t.setDaemon(true);
        handle.thread = t;
        t.start();
        return handle;
    }

    private void runSseLoop(
            String jobId,
            SseHandle handle,
            Consumer<ProgressEvent> onEvent,
            Consumer<String> onStateChange
    ) {
        long backoffMs = 1000L;
        while (!handle.cancelled.get()) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/jobs/" + jobId + "/events"))
                        .GET()
                        .header("Accept", "text/event-stream")
                        .build();
                HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() != 200) {
                    try (InputStream ignored = resp.body()) {
                    }
                    if (resp.statusCode() == 404) {
                        onStateChange.accept("idle");
                        return;
                    }
                    throw new IOException("HTTP " + resp.statusCode());
                }

                backoffMs = 1000L;
                onStateChange.accept("connected");

                try (InputStream is = resp.body();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    handle.activeStream = is;
                    StringBuilder dataBuf = new StringBuilder();
                    String line;
                    while (!handle.cancelled.get() && (line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (!dataBuf.isEmpty()) {
                                String payload = dataBuf.toString();
                                dataBuf.setLength(0);
                                try {
                                    ProgressEvent ev = JsonUtil.MAPPER.readValue(payload, ProgressEvent.class);
                                    onEvent.accept(ev);
                                } catch (Exception ignored) {
                                }
                            }
                            continue;
                        }
                        if (line.startsWith(":")) {
                            continue;
                        }
                        if (line.startsWith("data:")) {
                            String value = line.substring(5);
                            if (value.startsWith(" ")) {
                                value = value.substring(1);
                            }
                            if (!dataBuf.isEmpty()) {
                                dataBuf.append('\n');
                            }
                            dataBuf.append(value);
                        }
                    }
                } finally {
                    handle.activeStream = null;
                }
            } catch (Exception e) {
                if (handle.cancelled.get()) {
                    return;
                }
            }

            if (handle.cancelled.get()) {
                return;
            }
            onStateChange.accept("reconnecting");
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            backoffMs = Math.min(backoffMs * 2, 8000L);
        }
    }

    private <T> T postControl(String path, Object body, Class<T> clazz) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15));
        if (body != null) {
            String json = JsonUtil.MAPPER.writeValueAsString(body);
            b.POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .header("Content-Type", "application/json");
        } else {
            b.POST(HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
        ensureOk(resp);
        return JsonUtil.MAPPER.readValue(resp.body(), clazz);
    }

    private static void ensureOk(HttpResponse<String> resp) throws IOException {
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException(extractErrorDetail(resp.statusCode(), resp.body()));
        }
    }

    private static String extractErrorDetail(int status, String body) {
        try {
            JsonNode node = JsonUtil.MAPPER.readTree(body);
            if (node != null && node.has("detail")) {
                return node.get("detail").asText();
            }
        } catch (Exception ignored) {
        }
        return "HTTP " + status + (body != null && !body.isBlank() ? ": " + body : "");
    }

    @Override
    public void close() {
        httpClient.close();
    }

    public static final class SseHandle implements AutoCloseable {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile InputStream activeStream;
        volatile Thread thread;

        @Override
        public void close() {
            cancelled.set(true);
            InputStream s = activeStream;
            if (s != null) {
                try { s.close(); } catch (IOException ignored) {}
            }
            Thread t = thread;
            if (t != null) {
                t.interrupt();
            }
        }
    }
}
