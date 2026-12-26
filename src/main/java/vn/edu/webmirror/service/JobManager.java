package vn.edu.webmirror.service;

import vn.edu.webmirror.config.CrawlConfig;
import vn.edu.webmirror.crawl.CrawlOutput;
import vn.edu.webmirror.crawl.StartUrlRedirectError;
import vn.edu.webmirror.crawl.WebMirrorCrawler;
import vn.edu.webmirror.model.JobModels.*;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.model.ManifestData;
import vn.edu.webmirror.model.ProgressEvent;
import vn.edu.webmirror.model.VerifyModels;
import vn.edu.webmirror.net.UrlUtils;
import vn.edu.webmirror.server.MirrorServerPool;
import vn.edu.webmirror.storage.FileStorage;
import vn.edu.webmirror.storage.ManifestWriter;
import vn.edu.webmirror.storage.PathMapper;
import vn.edu.webmirror.verify.OfflineVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Điều phối chạy crawl / stop / resume / retry-failed / verify / open-mirror / export-zip
 * trên worker thread riêng, tách biệt hoàn toàn khỏi HTTP handler và GUI.
 */
public class JobManager implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(JobManager.class);
    private static final int MAX_RECENT_EVENTS = 200;
    private static final int SUBSCRIBER_QUEUE_CAPACITY = 256;

    public static final class EventSubscription implements AutoCloseable {
        private final RuntimeJob runtime;
        private final BlockingQueue<ProgressEvent> queue;
        private final List<ProgressEvent> backlog;

        EventSubscription(RuntimeJob runtime, BlockingQueue<ProgressEvent> queue, List<ProgressEvent> backlog) {
            this.runtime = runtime;
            this.queue = queue;
            this.backlog = backlog;
        }

        public List<ProgressEvent> getBacklog() { return backlog; }
        public BlockingQueue<ProgressEvent> getQueue() { return queue; }

        @Override
        public void close() {
            runtime.removeSubscriber(queue);
        }
    }

    private static final class RuntimeJob {
        final String jobId;
        final AtomicBoolean stopFlag = new AtomicBoolean(false);
        final Object lock = new Object();
        final Deque<ProgressEvent> recentEvents = new ArrayDeque<>(MAX_RECENT_EVENTS);
        final List<BlockingQueue<ProgressEvent>> subscribers = new ArrayList<>();
        ProgressEvent latestProgress;
        Thread activeThread;

        RuntimeJob(String jobId) {
            this.jobId = jobId;
        }

        boolean isBusyLocked() {
            return activeThread != null && activeThread.isAlive();
        }

        void publish(ProgressEvent event) {
            List<BlockingQueue<ProgressEvent>> subsSnapshot;
            synchronized (lock) {
                this.latestProgress = event;
                if (recentEvents.size() >= MAX_RECENT_EVENTS) {
                    recentEvents.pollFirst();
                }
                recentEvents.addLast(event);
                subsSnapshot = new ArrayList<>(subscribers);
            }
            for (BlockingQueue<ProgressEvent> q : subsSnapshot) {
                // Không bao giờ chặn crawler nếu client SSE đọc chậm
                if (!q.offer(event)) {
                    q.poll();
                    q.offer(event);
                }
            }
        }

        EventSubscription subscribe(int backlogSize) {
            BlockingQueue<ProgressEvent> q = new ArrayBlockingQueue<>(SUBSCRIBER_QUEUE_CAPACITY);
            List<ProgressEvent> backlog;
            synchronized (lock) {
                List<ProgressEvent> all = new ArrayList<>(recentEvents);
                int from = Math.max(0, all.size() - backlogSize);
                backlog = new ArrayList<>(all.subList(from, all.size()));
                subscribers.add(q);
            }
            return new EventSubscription(this, q, backlog);
        }

        void removeSubscriber(BlockingQueue<ProgressEvent> q) {
            synchronized (lock) {
                subscribers.remove(q);
            }
        }
    }

    private final Path dataDir;
    private final Path mirrorsDir;
    private final Path exportsDir;
    private final JobRegistry registry;
    private final MirrorServerPool mirrorPool;
    private final Object runtimeMapLock = new Object();
    private final Map<String, RuntimeJob> runtimes = new HashMap<>();

    public JobManager(Path dataDir, Path mirrorsDir) {
        this(dataDir, mirrorsDir, dataDir.resolve("exports"), "127.0.0.1");
    }

    public JobManager(Path dataDir, Path mirrorsDir, Path exportsDir) {
        this(dataDir, mirrorsDir, exportsDir, "127.0.0.1");
    }

    public JobManager(Path dataDir, Path mirrorsDir, Path exportsDir, String mirrorBindHost) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.mirrorsDir = mirrorsDir.toAbsolutePath().normalize();
        this.exportsDir = exportsDir.toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.dataDir);
            Files.createDirectories(this.mirrorsDir);
            Files.createDirectories(this.exportsDir);
        } catch (IOException e) {
            throw new RuntimeException("Không thể tạo thư mục dữ liệu WebMirror", e);
        }
        this.registry = new JobRegistry(this.dataDir.resolve("jobs.sqlite"));
        int recovered = this.registry.recoverInterruptedJobs();
        if (recovered > 0) {
            logger.info("Đã phục hồi {} tác vụ bị gián đoạn trước đó sang trạng thái stopped.", recovered);
        }
        int relocated = this.registry.relocateMirrorPaths(this.mirrorsDir);
        if (relocated > 0) {
            logger.info("Đã cập nhật đường dẫn cho {} bản sao trong var/mirrors.", relocated);
        }
        int imported = discoverUnregisteredMirrors();
        if (imported > 0) {
            logger.info("Đã tự động nhập {} bản sao sẵn có trong var/mirrors vào JobRegistry.", imported);
        }
        this.mirrorPool = new MirrorServerPool(mirrorBindHost);
    }

    /**
     * Tự động phát hiện và đăng ký các thư mục bản sao có sẵn manifest.json trong mirrorsDir
     * (như demo_mirror, mirror_books đã di chuyển vào var/mirrors) nếu chưa có trong jobs.sqlite.
     */
    public final int discoverUnregisteredMirrors() {
        Set<String> knownDirs = new HashSet<>();
        Set<String> knownIds = new HashSet<>();
        for (JobRecord r : registry.listAll()) {
            knownDirs.add(Path.of(r.outputDir).toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT));
            knownIds.add(r.jobId);
        }

        int imported = 0;
        try (Stream<Path> list = Files.list(mirrorsDir)) {
            List<Path> dirs = list.filter(Files::isDirectory).sorted().toList();
            for (Path dir : dirs) {
                Path absDir = dir.toAbsolutePath().normalize();
                if (knownDirs.contains(absDir.toString().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                Path manifestFile = absDir.resolve("manifest.json");
                if (!Files.isRegularFile(manifestFile)) {
                    continue;
                }
                try {
                    ManifestData m = JsonUtil.MAPPER.readValue(
                            Files.readString(manifestFile, StandardCharsets.UTF_8),
                            ManifestData.class
                    );
                    if (m == null || m.startUrl == null || m.startUrl.isBlank()) {
                        continue;
                    }
                    String folderName = absDir.getFileName().toString();
                    String jobId = PathMapper.shortHash("imported:" + folderName, 10);
                    if (knownIds.contains(jobId)) {
                        continue;
                    }

                    JobConfigDto cfg = new JobConfigDto();
                    cfg.url = m.startUrl;
                    cfg.maxDepth = m.maxDepth > 0 ? m.maxDepth : CrawlConfig.DEFAULT_MAX_DEPTH;
                    cfg.concurrency = CrawlConfig.DEFAULT_CONCURRENCY;
                    cfg.timeout = CrawlConfig.DEFAULT_TIMEOUT_SECONDS;
                    cfg.retries = CrawlConfig.DEFAULT_RETRIES;
                    cfg.delay = CrawlConfig.DEFAULT_DELAY_SECONDS;
                    cfg.maxPages = CrawlConfig.DEFAULT_MAX_PAGES;
                    cfg.maxSizeBytes = CrawlConfig.DEFAULT_MAX_SIZE_BYTES;
                    cfg.allowedAssetHosts = new ArrayList<>();
                    cfg.respectRobots = true;

                    Map<String, Object> summary = new LinkedHashMap<>();
                    if (m.summary != null) {
                        summary.put("html_downloaded", m.summary.htmlDownloaded);
                        summary.put("assets_downloaded", m.summary.assetsDownloaded);
                        summary.put("duplicates_skipped", m.summary.duplicatesSkipped);
                        summary.put("failed_count", m.summary.failedCount);
                        summary.put("skipped_count", m.summary.skippedCount);
                        summary.put("total_bytes", m.summary.totalBytes);
                        summary.put("elapsed_seconds", m.summary.elapsedSeconds);
                    }

                    String ts = (m.generatedAt != null && !m.generatedAt.isBlank())
                            ? m.generatedAt
                            : Instant.now().toString();
                    String phase = (m.phase != null && !m.phase.isBlank()) ? m.phase : "completed";
                    String status = "stopped".equals(phase) ? "stopped" : "completed";

                    JobRecord rec = new JobRecord();
                    rec.jobId = jobId;
                    rec.startUrl = m.startUrl;
                    rec.mirrorName = folderName;
                    rec.outputDir = absDir.toString();
                    rec.config = cfg;
                    rec.status = status;
                    rec.phase = phase;
                    rec.createdAt = ts;
                    rec.updatedAt = ts;
                    rec.summary = summary;
                    rec.error = null;

                    registry.create(rec);
                    knownIds.add(jobId);
                    imported++;
                } catch (Exception e) {
                    logger.warn("Bỏ qua thư mục bản sao không đọc được manifest {}: {}", absDir, e.getMessage());
                }
            }
        } catch (IOException ignored) {
        }
        return imported;
    }

    public Path getDataDir() { return dataDir; }
    public Path getMirrorsDir() { return mirrorsDir; }
    public Path getExportsDir() { return exportsDir; }
    public JobRegistry getRegistry() { return registry; }
    public MirrorServerPool getMirrorPool() { return mirrorPool; }

    private RuntimeJob getRuntime(String jobId) {
        synchronized (runtimeMapLock) {
            return runtimes.computeIfAbsent(jobId, RuntimeJob::new);
        }
    }

    public List<JobRecord> listJobs() {
        return registry.listAll();
    }

    public JobRecord createAndStart(CreateJobRequest req) {
        req.validateForApi();
        String normUrl = UrlUtils.normalizeHttpUrl(req.url).normalizedUrl();
        String host = UrlUtils.extractHostname(normUrl);
        if (host == null || host.isBlank()) {
            host = "site";
        }
        String jobId = UUID.randomUUID().toString().replace("-", "").substring(0, 10);

        String folderName;
        if (req.mirrorName != null && !req.mirrorName.isBlank()) {
            String safeName = FileStorage.sanitizeMirrorName(req.mirrorName);
            folderName = safeName + "_" + jobId.substring(0, 6);
        } else {
            String safeHost = FileStorage.sanitizeMirrorName(host.replace('.', '_'));
            folderName = safeHost + "_" + jobId.substring(0, 6);
        }

        Path outputDir = mirrorsDir.resolve(folderName).toAbsolutePath().normalize();
        if (!outputDir.startsWith(mirrorsDir)) {
            throw new IllegalArgumentException("Thư mục bản sao không hợp lệ");
        }

        Set<String> sortedHosts = new TreeSet<>();
        if (req.allowedAssetHosts != null) {
            for (String h : req.allowedAssetHosts) {
                if (h != null && !h.isBlank()) {
                    sortedHosts.add(h.trim().toLowerCase(Locale.ROOT));
                }
            }
        }

        String now = Instant.now().toString();
        JobConfigDto cfg = new JobConfigDto();
        cfg.url = normUrl;
        cfg.maxDepth = req.maxDepth;
        cfg.concurrency = req.concurrency;
        cfg.timeout = req.timeout;
        cfg.retries = req.retries;
        cfg.delay = req.delay;
        cfg.maxPages = req.maxPages;
        cfg.maxSizeBytes = req.maxSizeBytes;
        cfg.allowedAssetHosts = new ArrayList<>(sortedHosts);
        cfg.respectRobots = req.respectRobots;

        JobRecord record = new JobRecord();
        record.jobId = jobId;
        record.startUrl = normUrl;
        record.mirrorName = folderName;
        record.outputDir = outputDir.toString();
        record.config = cfg;
        record.status = "running";
        record.phase = "initializing";
        record.createdAt = now;
        record.updatedAt = now;
        record.summary = new LinkedHashMap<>();
        record.error = null;

        registry.create(record);
        launchCrawlThread(jobId, false, false);
        return record;
    }

    private void launchCrawlThread(String jobId, boolean resume, boolean retryFailed) {
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        RuntimeJob rt = getRuntime(jobId);
        synchronized (rt.lock) {
            if (rt.isBusyLocked()) {
                throw new ApiException(409, "Tác vụ đang chạy");
            }
            rt.stopFlag.set(false);
            Map<String, Object> initFields = new LinkedHashMap<>();
            initFields.put("status", "running");
            initFields.put("phase", "initializing");
            initFields.put("error", null);
            registry.updateFields(jobId, initFields);

            Thread worker = new Thread(() -> runCrawlWorker(jobId, rt, resume, retryFailed), "webmirror-job-" + jobId);
            worker.setDaemon(true);
            rt.activeThread = worker;
            worker.start();
        }
    }

    private void runCrawlWorker(String jobId, RuntimeJob rt, boolean resume, boolean retryFailed) {
        JobRecord job = registry.get(jobId);
        if (job == null) return;
        JobConfigDto cfg = job.config;

        try {
            CrawlConfig crawlCfg = CrawlConfig.builder(cfg.url, Path.of(job.outputDir))
                    .maxDepth(cfg.maxDepth)
                    .concurrency(cfg.concurrency)
                    .timeoutSeconds(cfg.timeout)
                    .retries(cfg.retries)
                    .delaySeconds(cfg.delay)
                    .maxPages(cfg.maxPages)
                    .maxSizeBytes(cfg.maxSizeBytes > 0 ? cfg.maxSizeBytes : CrawlConfig.DEFAULT_MAX_SIZE_BYTES)
                    .allowedAssetHosts(new LinkedHashSet<>(cfg.allowedAssetHosts != null ? cfg.allowedAssetHosts : List.of()))
                    .respectRobots(cfg.respectRobots)
                    .build();

            final ProgressEvent[] deferredTerminalEvent = new ProgressEvent[1];
            WebMirrorCrawler crawler = new WebMirrorCrawler(crawlCfg, rt.stopFlag, ev -> {
                if ("completed".equals(ev.type) || "stopped".equals(ev.type)) {
                    // Hoãn phát sự kiện kết thúc cho tới khi SQLite đã cập nhật trạng thái/summary xong
                    deferredTerminalEvent[0] = ev;
                    return;
                }
                if ("phase".equals(ev.type)) {
                    registry.updateFields(jobId, Map.of("phase", ev.phase != null ? ev.phase : "running"));
                }
                rt.publish(ev);
            });

            CrawlOutput out = crawler.run(resume, retryFailed);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("html_downloaded", out.stats().htmlDownloaded);
            summary.put("assets_downloaded", out.stats().assetsDownloaded);
            summary.put("duplicates_skipped", out.stats().duplicatesSkipped);
            summary.put("failed_count", out.stats().failedCount);
            summary.put("skipped_count", out.stats().skippedCount);
            summary.put("total_bytes", out.stats().totalBytes);
            summary.put("elapsed_seconds", Math.round(out.stats().elapsedSeconds * 1000.0) / 1000.0);

            String finalStatus = out.stopped() ? "stopped" : "completed";
            Map<String, Object> doneFields = new LinkedHashMap<>();
            doneFields.put("status", finalStatus);
            doneFields.put("phase", finalStatus);
            doneFields.put("summary", summary);
            registry.updateFields(jobId, doneFields);

            ProgressEvent finalEv = deferredTerminalEvent[0];
            if (finalEv == null) {
                finalEv = new ProgressEvent();
                finalEv.type = finalStatus;
                finalEv.phase = finalStatus;
                finalEv.htmlDownloaded = out.stats().htmlDownloaded;
                finalEv.assetsDownloaded = out.stats().assetsDownloaded;
                finalEv.duplicatesSkipped = out.stats().duplicatesSkipped;
                finalEv.failedCount = out.stats().failedCount;
                finalEv.skippedCount = out.stats().skippedCount;
                finalEv.totalBytes = out.stats().totalBytes;
                finalEv.message = out.stopped() ? "Đã tạm dừng và lưu trạng thái." : "Hoàn tất thu thập.";
                finalEv.timestamp = System.currentTimeMillis() / 1000.0;
            }
            rt.publish(finalEv);
        } catch (StartUrlRedirectError exc) {
            markFailed(jobId, rt, exc.getMessage());
        } catch (Exception exc) {
            logger.error("Lỗi trong tác vụ {}: {}", jobId, exc.getMessage(), exc);
            markFailed(jobId, rt, exc.getMessage() != null ? exc.getMessage() : exc.getClass().getSimpleName());
        }
    }

    private void markFailed(String jobId, RuntimeJob rt, String message) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("status", "failed");
        fields.put("phase", "failed");
        fields.put("error", message);
        registry.updateFields(jobId, fields);

        ProgressEvent ev = new ProgressEvent();
        ev.type = "error";
        ev.phase = "failed";
        ev.message = message;
        ev.timestamp = System.currentTimeMillis() / 1000.0;
        rt.publish(ev);
    }

    public JobRecord stopJob(String jobId) {
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        RuntimeJob rt = getRuntime(jobId);
        rt.stopFlag.set(true);
        synchronized (rt.lock) {
            if (rt.isBusyLocked()) {
                registry.updateFields(jobId, Map.of("status", "stopping"));
                ProgressEvent ev = new ProgressEvent();
                ev.type = "stopping";
                ev.phase = "stopping";
                ev.message = "Đã nhận yêu cầu dừng an toàn, chờ hoàn tất request đang tải...";
                ev.timestamp = System.currentTimeMillis() / 1000.0;
                rt.publish(ev);
            }
        }
        JobRecord updated = registry.get(jobId);
        return updated != null ? updated : job;
    }

    public JobRecord resumeJob(String jobId) {
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        launchCrawlThread(jobId, true, false);
        JobRecord updated = registry.get(jobId);
        return updated != null ? updated : job;
    }

    public JobRecord retryFailedJob(String jobId, List<String> allowedAssetHosts) {
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        RuntimeJob rt = getRuntime(jobId);
        synchronized (rt.lock) {
            if (rt.isBusyLocked()) {
                throw new ApiException(409, "Tác vụ đang chạy");
            }
            if (allowedAssetHosts != null) {
                Set<String> merged = new TreeSet<>();
                if (job.config.allowedAssetHosts != null) {
                    merged.addAll(job.config.allowedAssetHosts);
                }
                for (String h : allowedAssetHosts) {
                    if (h != null && !h.isBlank()) {
                        merged.add(h.trim().toLowerCase(Locale.ROOT));
                    }
                }
                job.config.allowedAssetHosts = new ArrayList<>(merged);
                registry.updateFields(jobId, Map.of("config", job.config));
            }
        }
        launchCrawlThread(jobId, false, true);
        JobRecord updated = registry.get(jobId);
        return updated != null ? updated : job;
    }

    public Map<String, Object> verifyJob(String jobId, VerifyRequest req) {
        req.validateForApi();
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        RuntimeJob rt = getRuntime(jobId);
        synchronized (rt.lock) {
            if (rt.isBusyLocked()) {
                throw new ApiException(409, "Tác vụ đang chạy");
            }
            registry.updateFields(jobId, Map.of("phase", "verify_offline"));
            ProgressEvent startEv = new ProgressEvent();
            startEv.type = "phase";
            startEv.phase = "verify_offline";
            startEv.message = "Đang chạy kiểm chứng bản sao offline (Tĩnh + Playwright)...";
            startEv.timestamp = System.currentTimeMillis() / 1000.0;
            rt.publish(startEv);

            Thread worker = new Thread(() -> {
                try {
                    OfflineVerifier.VerifyOutput out = OfflineVerifier.verifyMirrorOffline(
                            Path.of(job.outputDir),
                            req.runBrowser,
                            req.maxBrowserPages,
                            10000
                    );
                    registry.updateFields(jobId, Map.of("phase", "verified"));
                    ProgressEvent doneEv = new ProgressEvent();
                    doneEv.type = "verified";
                    doneEv.phase = "verified";
                    doneEv.passed = out.report().passedOfflineAssets;
                    doneEv.message = out.report().summaryMessage;
                    doneEv.timestamp = System.currentTimeMillis() / 1000.0;
                    rt.publish(doneEv);
                } catch (Exception exc) {
                    registry.updateFields(jobId, Map.of("phase", "completed"));
                    ProgressEvent errEv = new ProgressEvent();
                    errEv.type = "error";
                    errEv.phase = "verify_offline";
                    errEv.message = "Lỗi kiểm chứng offline: " + exc.getMessage();
                    errEv.timestamp = System.currentTimeMillis() / 1000.0;
                    rt.publish(errEv);
                }
            }, "webmirror-verify-" + jobId);
            worker.setDaemon(true);
            rt.activeThread = worker;
            worker.start();
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("status", "started");
        res.put("job_id", jobId);
        return res;
    }

    public String openMirror(String jobId) {
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        Path outDir = Path.of(job.outputDir).toAbsolutePath().normalize();
        if (!outDir.startsWith(mirrorsDir) || !Files.isDirectory(outDir)) {
            throw new ApiException(404, "Thư mục bản sao chưa tồn tại");
        }
        try {
            return mirrorPool.ensureRunning(jobId, outDir);
        } catch (IOException e) {
            throw new ApiException(500, "Không thể khởi chạy server bản sao: " + e.getMessage());
        }
    }

    public Path exportZip(String jobId) {
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        Path outDir = Path.of(job.outputDir).toAbsolutePath().normalize();
        if (!outDir.startsWith(mirrorsDir) || !Files.isDirectory(outDir)) {
            throw new ApiException(404, "Thư mục bản sao chưa tồn tại");
        }
        Path zipPath = exportsDir.resolve(job.mirrorName + ".zip");
        try {
            return FileStorage.createMirrorZip(outDir, zipPath);
        } catch (IOException e) {
            throw new ApiException(500, "Không thể đóng gói ZIP: " + e.getMessage());
        }
    }

    /**
     * Xóa tận gốc một tác vụ: dừng mirror preview server (nếu có), xóa bản ghi trong jobs.sqlite,
     * xóa toàn bộ thư mục bản sao trong var/mirrors và tệp ZIP xuất ra trong var/exports.
     */
    public Map<String, Object> deleteJob(String jobId) {
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        RuntimeJob rt = getRuntime(jobId);
        synchronized (rt.lock) {
            if (rt.isBusyLocked()) {
                throw new ApiException(409, "Không thể xóa tác vụ đang chạy (" + job.mirrorName + "). Hãy bấm Dừng an toàn trước.");
            }
        }

        mirrorPool.stop(jobId);
        synchronized (runtimeMapLock) {
            runtimes.remove(jobId);
        }

        long freedBytes = 0L;
        if (job.outputDir != null && !job.outputDir.isBlank()) {
            Path outDir = Path.of(job.outputDir).toAbsolutePath().normalize();
            if (outDir.startsWith(mirrorsDir) && !outDir.equals(mirrorsDir) && Files.exists(outDir)) {
                try {
                    freedBytes += FileStorage.deleteDirectoryRecursively(outDir);
                } catch (IOException e) {
                    throw new ApiException(500, "Không thể xóa thư mục bản sao " + job.mirrorName + ": " + e.getMessage());
                }
            }
        }

        if (job.mirrorName != null && !job.mirrorName.isBlank()) {
            Path zipPath = exportsDir.resolve(job.mirrorName + ".zip").toAbsolutePath().normalize();
            if (zipPath.startsWith(exportsDir) && Files.isRegularFile(zipPath)) {
                try {
                    freedBytes += Files.size(zipPath);
                    Files.deleteIfExists(zipPath);
                } catch (IOException ignored) {
                }
            }
        }

        registry.delete(jobId);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("deleted", true);
        res.put("job_id", jobId);
        res.put("mirror_name", job.mirrorName);
        res.put("freed_bytes", freedBytes);
        return res;
    }

    /**
     * Xóa tận gốc hàng loạt tác vụ (chọn lọc theo danh sách jobIds hoặc xóa sạch toàn bộ khi deleteAll=true).
     */
    public Map<String, Object> deleteJobsBatch(List<String> jobIds, boolean deleteAll) {
        List<String> targetIds = new ArrayList<>();
        if (deleteAll) {
            for (JobRecord r : registry.listAll()) {
                targetIds.add(r.jobId);
            }
        } else if (jobIds != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (String id : jobIds) {
                if (id != null && !id.isBlank() && seen.add(id.trim())) {
                    targetIds.add(id.trim());
                }
            }
        }

        List<String> deletedIds = new ArrayList<>();
        List<String> skippedRunningIds = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        long totalFreedBytes = 0L;

        for (String id : targetIds) {
            try {
                Map<String, Object> one = deleteJob(id);
                deletedIds.add(id);
                Object fb = one.get("freed_bytes");
                if (fb instanceof Number n) {
                    totalFreedBytes += n.longValue();
                }
            } catch (ApiException ae) {
                if (ae.getStatusCode() == 409) {
                    skippedRunningIds.add(id);
                } else if (ae.getStatusCode() != 404) {
                    errors.add(id + ": " + ae.getMessage());
                }
            } catch (Exception ex) {
                errors.add(id + ": " + ex.getMessage());
            }
        }

        // Nếu xóa tất cả và không còn tác vụ đang chạy: dọn luôn các thư mục/ZIP mồ côi (giữ lại .gitkeep)
        if (deleteAll && skippedRunningIds.isEmpty()) {
            try (Stream<Path> list = Files.list(mirrorsDir)) {
                for (Path p : list.toList()) {
                    if (".gitkeep".equals(p.getFileName().toString())) continue;
                    Path norm = p.toAbsolutePath().normalize();
                    if (norm.startsWith(mirrorsDir) && !norm.equals(mirrorsDir)) {
                        try {
                            totalFreedBytes += FileStorage.deleteDirectoryRecursively(norm);
                        } catch (IOException ignored) {
                        }
                    }
                }
            } catch (IOException ignored) {
            }
            try (Stream<Path> list = Files.list(exportsDir)) {
                for (Path p : list.toList()) {
                    if (".gitkeep".equals(p.getFileName().toString())) continue;
                    if (Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                        try {
                            totalFreedBytes += Files.size(p);
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("deleted_count", deletedIds.size());
        res.put("deleted_ids", deletedIds);
        res.put("skipped_running_ids", skippedRunningIds);
        res.put("errors", errors);
        res.put("freed_bytes", totalFreedBytes);
        return res;
    }

    public JobDetailDto getJobDetail(String jobId) {
        JobRecord job = registry.get(jobId);
        if (job == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        JobDetailDto detail = JobDetailDto.fromRecord(job);
        Path outDir = Path.of(job.outputDir);

        Path manifestFile = outDir.resolve("manifest.json");
        if (Files.isRegularFile(manifestFile)) {
            try {
                detail.manifest = JsonUtil.MAPPER.readValue(
                        Files.readString(manifestFile, StandardCharsets.UTF_8), ManifestData.class
                );
                if (detail.manifest != null && detail.manifest.summary != null
                        && (detail.manifest.summary.suggestedAllowAssetHosts == null
                        || detail.manifest.summary.suggestedAllowAssetHosts.isEmpty())
                        && detail.manifest.entries != null) {
                    detail.manifest.summary.suggestedAllowAssetHosts = ManifestWriter.collectSuggestedCdnHosts(
                            detail.manifest.entries,
                            UrlUtils.extractHostname(detail.manifest.startUrl)
                    );
                }
            } catch (Exception ignored) {
            }
        }

        Path verifyFile = outDir.resolve("offline_verify_report.json");
        if (Files.isRegularFile(verifyFile)) {
            try {
                detail.verifyReport = JsonUtil.MAPPER.readValue(
                        Files.readString(verifyFile, StandardCharsets.UTF_8),
                        VerifyModels.OfflineVerifyReport.class
                );
            } catch (Exception ignored) {
            }
        }

        RuntimeJob rt = getRuntime(jobId);
        synchronized (rt.lock) {
            detail.latestProgress = rt.latestProgress;
            List<ProgressEvent> all = new ArrayList<>(rt.recentEvents);
            int from = Math.max(0, all.size() - 50);
            detail.recentLogs = new ArrayList<>(all.subList(from, all.size()));
        }
        detail.mirrorUrl = mirrorPool.getUrl(jobId);
        return detail;
    }

    public String getMarkdownReport(String jobId) {
        JobDetailDto detail = getJobDetail(jobId);
        Path mdFile = Path.of(detail.outputDir).resolve("offline_verify_report.md");
        if (Files.isRegularFile(mdFile)) {
            try {
                return Files.readString(mdFile, StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
        try {
            return "# Báo cáo WebMirror — " + detail.mirrorName + "\n"
                    + "- URL: `" + detail.startUrl + "`\n"
                    + "- Trạng thái: `" + detail.status + "` (`" + detail.phase + "`)\n"
                    + "- Thống kê: `" + JsonUtil.MAPPER.writeValueAsString(detail.summary) + "`\n";
        } catch (Exception e) {
            return "# Báo cáo WebMirror — " + detail.mirrorName + "\n";
        }
    }

    public EventSubscription subscribeEvents(String jobId) {
        if (registry.get(jobId) == null) {
            throw new ApiException(404, "Không tìm thấy tác vụ");
        }
        return getRuntime(jobId).subscribe(40);
    }

    @Override
    public void close() {
        List<Thread> toJoin = new ArrayList<>();
        synchronized (runtimeMapLock) {
            for (RuntimeJob rt : runtimes.values()) {
                rt.stopFlag.set(true);
                synchronized (rt.lock) {
                    if (rt.activeThread != null && rt.activeThread.isAlive()) {
                        toJoin.add(rt.activeThread);
                    }
                }
            }
        }
        for (Thread th : toJoin) {
            try {
                th.join(3000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        mirrorPool.shutdownAll();
        registry.close();
    }
}
