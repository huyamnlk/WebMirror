package vn.edu.webmirror.crawl;

import vn.edu.webmirror.checkpoint.CheckpointStore;
import vn.edu.webmirror.config.CrawlConfig;
import vn.edu.webmirror.model.CrawlStats;
import vn.edu.webmirror.model.ManifestData;
import vn.edu.webmirror.model.ManifestEntry;
import vn.edu.webmirror.model.ProgressEvent;
import vn.edu.webmirror.net.FetchResult;
import vn.edu.webmirror.net.HttpDownloader;
import vn.edu.webmirror.net.UrlUtils;
import vn.edu.webmirror.parse.CssParserUtil;
import vn.edu.webmirror.parse.HtmlParserUtil;
import vn.edu.webmirror.rewrite.LinkRewriter;
import vn.edu.webmirror.storage.FileStorage;
import vn.edu.webmirror.storage.ManifestWriter;
import vn.edu.webmirror.storage.PathMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Bộ thu thập website 2 giai đoạn với BFS theo lớp đồng thời (ExecutorService có giới hạn),
 * SQLite checkpoint/resume, retry mục lỗi và bảo toàn nội dung gốc để rewrite nhiều lần an toàn.
 */
public class WebMirrorCrawler {
    private static final Logger logger = LoggerFactory.getLogger(WebMirrorCrawler.class);

    private record HtmlTask(String normalizedUrl, String originalUrl) {}
    private record AssetTask(String normalizedUrl, String hint, String originalUrl) {}
    private record DownloadedFile(String finalUrl, String localRelPath, Path localAbsPath, String encoding, String resourceType) {}

    private final CrawlConfig config;
    private final AtomicBoolean stopFlag;
    private final Consumer<ProgressEvent> onEvent;

    private final String startNormalized;
    private final String primaryHostname;
    private final Path outputDir;

    private final PathMapper pathMapper;
    private final HttpDownloader downloader;
    private final CheckpointStore checkpoint;

    private final Object lock = new Object();
    private final Set<String> scheduledHtml = new HashSet<>();
    private final Set<String> scheduledAssets = new HashSet<>();
    private final Map<String, List<String>> htmlRefs = new HashMap<>();
    private final Map<String, List<String>> assetRefs = new HashMap<>();

    private final Map<String, String> urlToLocal = new LinkedHashMap<>();
    private final Map<String, Path> urlToAbs = new HashMap<>();
    private final Map<String, String> aliasMap = new HashMap<>();

    // Hàng đợi BFS theo từng lớp độ sâu -> đảm bảo concurrency không phá độ sâu ngắn nhất
    private final Map<Integer, Deque<HtmlTask>> htmlByDepth = new HashMap<>();
    private final Deque<AssetTask> assetQueue = new ArrayDeque<>();

    // Tệp đã tải cần viết lại ở Giai đoạn 2 (đánh khóa theo localRelPath)
    private final Map<String, DownloadedFile> downloadedHtml = new LinkedHashMap<>();
    private final Map<String, DownloadedFile> downloadedCss = new LinkedHashMap<>();

    private final Map<String, ManifestEntry> entriesByUrl = new LinkedHashMap<>();
    private final Set<String> edgeKeys = new TreeSet<>();
    private final List<ManifestData.LinkEdge> edges = new ArrayList<>();
    private final CrawlStats stats = new CrawlStats();

    private int inFlight = 0;
    private int processed = 0;
    private String phase = "initializing";

    public WebMirrorCrawler(CrawlConfig config) {
        this(config, new AtomicBoolean(false), null);
    }

    public WebMirrorCrawler(
            CrawlConfig config,
            AtomicBoolean stopFlag,
            Consumer<ProgressEvent> onEvent
    ) {
        this.config = config;
        this.stopFlag = stopFlag != null ? stopFlag : new AtomicBoolean(false);
        this.onEvent = onEvent;

        this.startNormalized = UrlUtils.normalizeHttpUrl(config.getStartUrl()).normalizedUrl();
        String host = UrlUtils.extractHostname(this.startNormalized);
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL đầu vào không hợp lệ: " + config.getStartUrl());
        }
        this.primaryHostname = host;

        this.outputDir = config.getOutputDir().toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.outputDir);
        } catch (IOException e) {
            throw new RuntimeException("Không thể tạo thư mục output: " + this.outputDir, e);
        }

        this.pathMapper = new PathMapper(this.outputDir, this.primaryHostname);
        this.downloader = new HttpDownloader(config);
        this.checkpoint = new CheckpointStore(this.outputDir);
    }

    public CrawlOutput run() {
        return run(false, false);
    }

    public CrawlOutput run(boolean resume, boolean retryFailed) {
        long t0 = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(config.getConcurrency(), r -> {
            Thread t = new Thread(r, "webmirror-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            if (resume || retryFailed) {
                restoreFromCheckpoint(retryFailed);
            } else {
                checkpoint.clear();
                checkpoint.setMeta("start_url", startNormalized);
                checkpoint.setMeta("primary_hostname", primaryHostname);
                checkpoint.setMeta("max_depth", String.valueOf(config.getMaxDepth()));
                enqueueHtml(startNormalized, 0, config.getStartUrl(), null);
            }

            // GIAI ĐOẠN 1A: Thu thập BFS theo từng lớp độ sâu (0 -> maxDepth)
            phase = "crawl_html";
            checkpoint.setMeta("phase", phase);
            emit("phase", "Bắt đầu giai đoạn thu thập trang HTML (BFS theo lớp).");
            runHtmlBfsLayers(pool);

            // GIAI ĐOẠN 1B: Tải đồng thời toàn bộ tài nguyên (CSS, JS, ảnh, font, @import đệ quy)
            if (!stopFlag.get()) {
                phase = "crawl_assets";
                checkpoint.setMeta("phase", phase);
                emit("phase", "Bắt đầu giai đoạn tải tài nguyên phụ thuộc (CSS/JS/ảnh/font).");
                runAssetWaves(pool);
            }

            boolean stopped = stopFlag.get();

            // GIAI ĐOẠN 2: Viết lại liên kết CSS -> rồi HTML từ nội dung nguồn gốc
            if (!stopped) {
                phase = "rewrite";
                checkpoint.setMeta("phase", phase);
                emit("phase", "Đang viết lại liên kết cục bộ trong CSS và HTML.");
                rewriteAllFiles();
                phase = "completed";
            } else {
                phase = "stopped";
                emit("stopped", "Đã dừng tác vụ an toàn và lưu checkpoint SQLite.");
            }

            checkpoint.setMeta("phase", phase);
            stats.warnings.addAll(downloader.getRobots().getWarnings());
            stats.elapsedSeconds = (System.nanoTime() - t0) / 1_000_000_000.0;

            List<ManifestEntry> entriesList = new ArrayList<>(entriesByUrl.values());
            List<ManifestData.LinkEdge> sortedEdges = new ArrayList<>(edges);
            sortedEdges.sort(Comparator.comparing((ManifestData.LinkEdge e) -> e.source).thenComparing(e -> e.target));

            Path manifestPath = ManifestWriter.writeManifest(
                    outputDir,
                    startNormalized,
                    config.getMaxDepth(),
                    stats,
                    entriesList,
                    sortedEdges,
                    phase
            );

            emit(stopped ? "stopped" : "completed",
                    stopped ? "Đã tạm dừng và lưu trạng thái." : "Hoàn tất thu thập.");

            return new CrawlOutput(
                    startNormalized,
                    outputDir,
                    manifestPath,
                    stats,
                    entriesList,
                    new LinkedHashMap<>(urlToLocal),
                    sortedEdges,
                    stopped
            );
        } catch (IOException e) {
            throw new RuntimeException("Lỗi ghi tệp trong quá trình thu thập: " + e.getMessage(), e);
        } finally {
            pool.shutdownNow();
            downloader.close();
            checkpoint.close();
        }
    }

    private void emit(String eventType, String message) {
        if (onEvent == null) return;
        ProgressEvent ev = new ProgressEvent();
        synchronized (lock) {
            int pendingHtml = 0;
            for (Deque<HtmlTask> q : htmlByDepth.values()) {
                pendingHtml += q.size();
            }
            int pendingAssets = assetQueue.size();
            ev.type = eventType;
            ev.phase = phase;
            ev.discovered = scheduledHtml.size() + scheduledAssets.size();
            ev.processed = processed;
            ev.pending = pendingHtml + pendingAssets;
            ev.inFlight = inFlight;
            ev.htmlDownloaded = stats.htmlDownloaded;
            ev.assetsDownloaded = stats.assetsDownloaded;
            ev.duplicatesSkipped = stats.duplicatesSkipped;
            ev.failedCount = stats.failedCount;
            ev.skippedCount = stats.skippedCount;
            ev.totalBytes = stats.totalBytes;
            ev.timestamp = System.currentTimeMillis() / 1000.0;
            if (message != null && !message.isBlank()) {
                ev.message = message;
            }
        }
        try {
            onEvent.accept(ev);
        } catch (Exception ignored) {
        }
    }

    private void restoreFromCheckpoint(boolean retryFailed) {
        CheckpointStore.Snapshot snap = checkpoint.loadSnapshot();
        Set<String> missingOnDiskUrls = new HashSet<>();

        // 1. Khôi phục url_map cho các tệp thực sự tồn tại trên đĩa
        for (CheckpointStore.UrlMapRow row : snap.urlMap()) {
            Path absPath;
            try {
                absPath = pathMapper.toAbsolutePath(row.localRelPath());
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (Files.isRegularFile(absPath)) {
                pathMapper.registerExisting(row.normalizedUrl(), row.localRelPath());
                urlToLocal.put(row.normalizedUrl(), row.localRelPath());
                urlToAbs.put(row.normalizedUrl(), absPath);
                if ("html".equals(row.resourceType()) && !downloadedHtml.containsKey(row.localRelPath())) {
                    downloadedHtml.put(row.localRelPath(), new DownloadedFile(
                            row.finalUrl(), row.localRelPath(), absPath, row.encoding(), "html"));
                } else if ("css".equals(row.resourceType()) && !downloadedCss.containsKey(row.localRelPath())) {
                    downloadedCss.put(row.localRelPath(), new DownloadedFile(
                            row.finalUrl(), row.localRelPath(), absPath, row.encoding(), "css"));
                }
            } else {
                // Tệp đã mất trên đĩa -> cần tải lại khi resume
                missingOnDiskUrls.add(row.normalizedUrl());
            }
        }

        // 2. Khôi phục entries & thống kê
        for (ManifestEntry entry : snap.entries()) {
            if ("downloaded".equals(entry.getStatus()) && missingOnDiskUrls.contains(entry.getNormalizedUrl())) {
                // Không tính là đã tải nếu tệp vật lý bị thiếu trên đĩa
                continue;
            }
            entriesByUrl.put(entry.getNormalizedUrl(), entry);
            switch (entry.getStatus()) {
                case "downloaded" -> {
                    if ("html".equals(entry.getResourceType())) {
                        stats.htmlDownloaded++;
                    } else {
                        stats.assetsDownloaded++;
                    }
                    stats.totalBytes += entry.getSizeBytes();
                    processed++;
                }
                case "failed" -> {
                    stats.failedCount++;
                    processed++;
                }
                case "skipped" -> {
                    stats.skippedCount++;
                    processed++;
                }
                case "alias" -> processed++;
                default -> {}
            }
        }

        // 3. Khôi phục edges
        for (CheckpointStore.EdgeRow er : snap.edges()) {
            String key = er.srcUrl() + "\0" + er.dstUrl();
            if (edgeKeys.add(key)) {
                edges.add(new ManifestData.LinkEdge(er.srcUrl(), er.dstUrl()));
            }
        }

        // 4. Khôi phục hàng đợi HTML
        for (CheckpointStore.HtmlQueueRow row : snap.htmlQueue()) {
            scheduledHtml.add(row.normalizedUrl());
            htmlRefs.put(row.normalizedUrl(), new ArrayList<>(row.referencedBy()));
            boolean needsFetch = "pending".equals(row.state()) || missingOnDiskUrls.contains(row.normalizedUrl());
            if (needsFetch && row.depth() <= config.getMaxDepth()) {
                htmlByDepth.computeIfAbsent(row.depth(), k -> new ArrayDeque<>())
                        .addLast(new HtmlTask(row.normalizedUrl(), row.originalUrl()));
            }
        }

        // 5. Khôi phục hàng đợi Asset
        for (CheckpointStore.AssetQueueRow row : snap.assetQueue()) {
            scheduledAssets.add(row.normalizedUrl());
            assetRefs.put(row.normalizedUrl(), new ArrayList<>(row.referencedBy()));
            boolean needsFetch = "pending".equals(row.state()) || missingOnDiskUrls.contains(row.normalizedUrl());
            if (needsFetch) {
                assetQueue.addLast(new AssetTask(row.normalizedUrl(), row.hint(), row.originalUrl()));
            }
        }

        // 6. Nếu là retryFailed: đưa các mục lỗi hoặc bị bỏ qua do CDN nay đã nằm trong allowlist vào hàng đợi
        if (retryFailed) {
            for (ManifestEntry entry : new ArrayList<>(entriesByUrl.values())) {
                if (!"failed".equals(entry.getStatus()) && !"skipped".equals(entry.getStatus())) {
                    continue;
                }
                String normUrl = entry.getNormalizedUrl();
                if ("html".equals(entry.getResourceType())) {
                    if ("failed".equals(entry.getStatus())
                            && entry.getDepth() != null
                            && entry.getDepth() <= config.getMaxDepth()
                            && UrlUtils.isSameHostname(normUrl, primaryHostname)) {
                        stats.failedCount = Math.max(0, stats.failedCount - 1);
                        scheduledHtml.add(normUrl);
                        htmlRefs.put(normUrl, new ArrayList<>(entry.getReferencedBy()));
                        htmlByDepth.computeIfAbsent(entry.getDepth(), k -> new ArrayDeque<>())
                                .addLast(new HtmlTask(normUrl, entry.getOriginalUrl()));
                        checkpoint.upsertHtmlQueue(normUrl, entry.getDepth(), entry.getOriginalUrl(), "pending", entry.getReferencedBy());
                    }
                } else {
                    if (UrlUtils.isAllowedAssetHost(normUrl, primaryHostname, config.getAllowedAssetHosts())) {
                        if ("failed".equals(entry.getStatus())) {
                            stats.failedCount = Math.max(0, stats.failedCount - 1);
                        } else {
                            stats.skippedCount = Math.max(0, stats.skippedCount - 1);
                        }
                        scheduledAssets.add(normUrl);
                        assetRefs.put(normUrl, new ArrayList<>(entry.getReferencedBy()));
                        assetQueue.addLast(new AssetTask(normUrl, entry.getResourceType(), entry.getOriginalUrl()));
                        checkpoint.upsertAssetQueue(normUrl, entry.getResourceType(), entry.getOriginalUrl(), "pending", entry.getReferencedBy());
                    }
                }
            }
        }

        // Nếu retryFailed: quét lại nguồn HTML & CSS gốc để bắt thêm các tài nguyên mới (ví dụ ảnh SSR trong __NEXT_DATA__ hoặc CSS fallback)
        if (retryFailed) {
            for (DownloadedFile htmlItem : new ArrayList<>(downloadedHtml.values())) {
                try {
                    String htmlText = readOriginalSourceText(htmlItem);
                    HtmlParserUtil.HtmlParseResult parsed = HtmlParserUtil.parseHtml(htmlText, htmlItem.finalUrl());
                    for (HtmlParserUtil.ExtractedAsset asset : parsed.assets) {
                        if (!scheduledAssets.contains(asset.normalizedUrl())
                                && UrlUtils.isAllowedAssetHost(asset.normalizedUrl(), primaryHostname, config.getAllowedAssetHosts())) {
                            enqueueAsset(asset.normalizedUrl(), asset.resourceHint(), asset.rawUrl(), htmlItem.finalUrl());
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            for (DownloadedFile cssItem : new ArrayList<>(downloadedCss.values())) {
                try {
                    String cssText = readOriginalSourceText(cssItem);
                    for (CssParserUtil.CssReference ref : CssParserUtil.extractCssReferences(cssText, false)) {
                        UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(ref.url(), cssItem.finalUrl());
                        if ("http".equals(resolved.kind()) && resolved.normalizedUrl() != null
                                && !scheduledAssets.contains(resolved.normalizedUrl())
                                && UrlUtils.isAllowedAssetHost(resolved.normalizedUrl(), primaryHostname, config.getAllowedAssetHosts())) {
                            String subHint = "import".equals(ref.kind()) ? "css" : "other";
                            enqueueAsset(resolved.normalizedUrl(), subHint, ref.url(), cssItem.finalUrl());
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }

        if (scheduledHtml.isEmpty()) {
            enqueueHtml(startNormalized, 0, config.getStartUrl(), null);
        }
    }

    private void runHtmlBfsLayers(ExecutorService pool) {
        for (int depth = 0; depth <= config.getMaxDepth(); depth++) {
            if (stopFlag.get()) return;
            final int currentDepth = depth;

            while (true) {
                if (stopFlag.get()) return;

                List<HtmlTask> batch = new ArrayList<>();
                synchronized (lock) {
                    Deque<HtmlTask> layerQ = htmlByDepth.get(currentDepth);
                    if (layerQ == null || layerQ.isEmpty()) {
                        break;
                    }
                    int remainingBudget = config.getMaxPages() - stats.htmlDownloaded;
                    if (remainingBudget <= 0) {
                        while (!layerQ.isEmpty()) {
                            HtmlTask t = layerQ.pollFirst();
                            recordSkippedMaxPagesLocked(t.normalizedUrl(), currentDepth, t.originalUrl());
                        }
                        break;
                    }
                    int batchSize = Math.min(Math.min(layerQ.size(), config.getConcurrency()), remainingBudget);
                    for (int i = 0; i < batchSize; i++) {
                        batch.add(layerQ.pollFirst());
                    }
                }

                if (batch.size() == 1 || config.getConcurrency() == 1) {
                    for (HtmlTask task : batch) {
                        if (stopFlag.get()) {
                            synchronized (lock) {
                                htmlByDepth.computeIfAbsent(currentDepth, k -> new ArrayDeque<>()).addFirst(task);
                            }
                            return;
                        }
                        processHtmlPage(task.normalizedUrl(), currentDepth, task.originalUrl());
                    }
                } else {
                    List<Future<?>> futures = new ArrayList<>(batch.size());
                    for (HtmlTask task : batch) {
                        futures.add(pool.submit(() -> processHtmlPage(task.normalizedUrl(), currentDepth, task.originalUrl())));
                    }
                    awaitFutures(futures);
                }
            }
        }
    }

    private void runAssetWaves(ExecutorService pool) {
        while (!stopFlag.get()) {
            List<AssetTask> batch = new ArrayList<>();
            synchronized (lock) {
                if (assetQueue.isEmpty()) {
                    break;
                }
                int batchSize = Math.min(assetQueue.size(), config.getConcurrency() * 2);
                for (int i = 0; i < batchSize; i++) {
                    batch.add(assetQueue.pollFirst());
                }
            }

            if (batch.size() == 1 || config.getConcurrency() == 1) {
                for (AssetTask task : batch) {
                    if (stopFlag.get()) {
                        synchronized (lock) {
                            assetQueue.addFirst(task);
                        }
                        return;
                    }
                    processAsset(task.normalizedUrl(), task.hint(), task.originalUrl());
                }
            } else {
                List<Future<?>> futures = new ArrayList<>(batch.size());
                for (AssetTask task : batch) {
                    futures.add(pool.submit(() -> processAsset(task.normalizedUrl(), task.hint(), task.originalUrl())));
                }
                awaitFutures(futures);
            }
        }
    }

    private void awaitFutures(List<Future<?>> futures) {
        RuntimeException firstError = null;
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (firstError == null) {
                    if (cause instanceof RuntimeException re) {
                        firstError = re;
                    } else {
                        firstError = new RuntimeException(cause);
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                stopFlag.set(true);
            }
        }
        if (firstError != null) {
            throw firstError;
        }
    }

    private HttpDownloader.AllocatedTarget existingLookup(String candidateUrl) {
        synchronized (lock) {
            String rel = urlToLocal.get(candidateUrl);
            if (rel != null) {
                return new HttpDownloader.AllocatedTarget(rel, urlToAbs.get(candidateUrl));
            }
            return null;
        }
    }

    private HttpDownloader.AllocatedTarget allocateTarget(String finalUrl, String contentType, boolean isHtml) {
        String relPosix = pathMapper.allocate(finalUrl, contentType, isHtml);
        Path absPath = pathMapper.toAbsolutePath(relPosix);
        return new HttpDownloader.AllocatedTarget(relPosix, absPath);
    }

    private List<String> addRefLocked(Map<String, List<String>> store, String url, String source) {
        List<String> refs = store.computeIfAbsent(url, k -> new ArrayList<>());
        if (source != null && !source.isEmpty() && !refs.contains(source) && refs.size() < 20) {
            refs.add(source);
        }
        return new ArrayList<>(refs);
    }

    private void enqueueHtml(String normalizedUrl, int depth, String originalUrl, String referencedBy) {
        synchronized (lock) {
            if (referencedBy != null && !referencedBy.isEmpty()) {
                String key = referencedBy + "\0" + normalizedUrl;
                if (edgeKeys.add(key)) {
                    edges.add(new ManifestData.LinkEdge(referencedBy, normalizedUrl));
                }
                checkpoint.saveEdge(referencedBy, normalizedUrl);
            }

            if (!UrlUtils.isSameHostname(normalizedUrl, primaryHostname)) {
                recordOutOfScopeLocked(normalizedUrl, originalUrl, "html", depth, referencedBy);
                return;
            }

            List<String> refs = addRefLocked(htmlRefs, normalizedUrl, referencedBy);
            if (scheduledHtml.contains(normalizedUrl)) {
                stats.duplicatesSkipped++;
                ManifestEntry existing = entriesByUrl.get(normalizedUrl);
                if (existing != null && referencedBy != null && !existing.getReferencedBy().contains(referencedBy)
                        && existing.getReferencedBy().size() < 20) {
                    existing.getReferencedBy().add(referencedBy);
                    checkpoint.saveEntry(existing);
                }
                return;
            }

            scheduledHtml.add(normalizedUrl);
            htmlByDepth.computeIfAbsent(depth, k -> new ArrayDeque<>())
                    .addLast(new HtmlTask(normalizedUrl, originalUrl));
            checkpoint.upsertHtmlQueue(normalizedUrl, depth, originalUrl, "pending", refs);
        }
    }

    private void enqueueAsset(String normalizedUrl, String hint, String originalUrl, String referencedBy) {
        synchronized (lock) {
            if (!UrlUtils.isAllowedAssetHost(normalizedUrl, primaryHostname, config.getAllowedAssetHosts())) {
                recordOutOfScopeLocked(normalizedUrl, originalUrl, hint, null, referencedBy);
                return;
            }

            List<String> refs = addRefLocked(assetRefs, normalizedUrl, referencedBy);
            if (scheduledAssets.contains(normalizedUrl)) {
                stats.duplicatesSkipped++;
                ManifestEntry existing = entriesByUrl.get(normalizedUrl);
                if (existing != null && referencedBy != null && !existing.getReferencedBy().contains(referencedBy)
                        && existing.getReferencedBy().size() < 20) {
                    existing.getReferencedBy().add(referencedBy);
                    checkpoint.saveEntry(existing);
                }
                return;
            }

            scheduledAssets.add(normalizedUrl);
            assetQueue.addLast(new AssetTask(normalizedUrl, hint, originalUrl));
            checkpoint.upsertAssetQueue(normalizedUrl, hint, originalUrl, "pending", refs);
        }
    }

    private void recordOutOfScopeLocked(
            String normalizedUrl,
            String originalUrl,
            String rtype,
            Integer depth,
            String referencedBy
    ) {
        ManifestEntry existing = entriesByUrl.get(normalizedUrl);
        if (existing != null) {
            if (referencedBy != null && !existing.getReferencedBy().contains(referencedBy)
                    && existing.getReferencedBy().size() < 20) {
                existing.getReferencedBy().add(referencedBy);
                checkpoint.saveEntry(existing);
            }
            return;
        }
        ManifestEntry entry = new ManifestEntry(
                originalUrl,
                normalizedUrl,
                null,
                rtype,
                depth,
                null,
                null,
                "skipped",
                0,
                0,
                referencedBy != null ? List.of(referencedBy) : List.of(),
                "Ngoài phạm vi hostname được phép"
        );
        entriesByUrl.put(normalizedUrl, entry);
        stats.skippedCount++;
        checkpoint.saveEntry(entry);
    }

    private void recordSkippedMaxPagesLocked(String normalizedUrl, int depth, String originalUrl) {
        List<String> refs = htmlRefs.getOrDefault(normalizedUrl, List.of());
        ManifestEntry entry = new ManifestEntry(
                originalUrl,
                normalizedUrl,
                null,
                "html",
                depth,
                null,
                null,
                "skipped",
                0,
                0,
                refs,
                "Đạt giới hạn tối đa " + config.getMaxPages() + " trang HTML"
        );
        entriesByUrl.put(normalizedUrl, entry);
        stats.skippedCount++;
        processed++;
        checkpoint.upsertHtmlQueue(normalizedUrl, depth, originalUrl, "done", refs);
        checkpoint.saveEntry(entry);
    }

    private void registerAliasChainLocked(
            String requestedUrl,
            List<String> redirectChain,
            String finalUrl,
            String relPath,
            Path absPath,
            String rtype,
            String encoding
    ) {
        List<String> allUrls = new ArrayList<>();
        allUrls.add(requestedUrl);
        if (redirectChain != null) allUrls.addAll(redirectChain);
        allUrls.add(finalUrl);
        for (String u : allUrls) {
            urlToLocal.put(u, relPath);
            urlToAbs.put(u, absPath);
            checkpoint.saveUrlMap(u, relPath, finalUrl, rtype, encoding);
            if (!u.equals(finalUrl)) {
                aliasMap.put(u, finalUrl);
            }
        }
    }

    private void processHtmlPage(String normalizedUrl, int depth, String originalUrl) {
        synchronized (lock) {
            inFlight++;
        }
        emit("progress", "[HTML cấp " + depth + "] Đang tải: " + normalizedUrl);
        FetchResult result;
        try {
            result = downloader.fetchToFile(
                    normalizedUrl,
                    u -> UrlUtils.isSameHostname(u, primaryHostname),
                    this::allocateTarget,
                    true,
                    this::existingLookup,
                    stopFlag
            );
        } finally {
            synchronized (lock) {
                inFlight = Math.max(0, inFlight - 1);
            }
        }

        if ("stopped".equals(result.status)) {
            synchronized (lock) {
                htmlByDepth.computeIfAbsent(depth, k -> new ArrayDeque<>())
                        .addFirst(new HtmlTask(normalizedUrl, originalUrl));
            }
            return;
        }

        if (depth == 0 && "out_of_scope_redirect".equals(result.status)) {
            throw new StartUrlRedirectError(normalizedUrl, result.finalUrl);
        }

        String encoding;
        synchronized (lock) {
            List<String> refs = new ArrayList<>(htmlRefs.getOrDefault(normalizedUrl, List.of()));
            processed++;
            checkpoint.upsertHtmlQueue(normalizedUrl, depth, originalUrl, "done", refs);

            if ("alias".equals(result.status)) {
                registerAliasChainLocked(
                        normalizedUrl, result.redirectChain, result.finalUrl,
                        result.localRelPath, result.localAbsPath, "html", "utf-8"
                );
                ManifestEntry entry = new ManifestEntry(
                        originalUrl, normalizedUrl, result.finalUrl, "html", depth,
                        result.localRelPath, result.httpStatus, "alias", 0, result.attempts,
                        refs, "Redirect tới trang đã được tải trước đó"
                );
                entriesByUrl.put(normalizedUrl, entry);
                checkpoint.saveEntry(entry);
                return;
            }

            if (!"ok".equals(result.status)) {
                boolean isSkipped = Set.of("out_of_scope_redirect", "non_html", "robots_blocked", "too_large")
                        .contains(result.status);
                if (isSkipped) stats.skippedCount++;
                else stats.failedCount++;

                ManifestEntry entry = new ManifestEntry(
                        originalUrl, normalizedUrl, result.finalUrl, "html", depth,
                        null, result.httpStatus, isSkipped ? "skipped" : "failed",
                        result.sizeBytes, result.attempts, refs, result.error
                );
                entriesByUrl.put(normalizedUrl, entry);
                checkpoint.saveEntry(entry);
                emit("item", "[HTML " + entry.getStatus() + "] " + normalizedUrl + ": " + result.error);
                return;
            }

            encoding = result.encoding != null ? result.encoding : "utf-8";
            registerAliasChainLocked(
                    normalizedUrl, result.redirectChain, result.finalUrl,
                    result.localRelPath, result.localAbsPath, "html", encoding
            );
            scheduledHtml.add(result.finalUrl);
            stats.htmlDownloaded++;
            stats.totalBytes += result.sizeBytes;

            ManifestEntry entry = new ManifestEntry(
                    originalUrl, normalizedUrl, result.finalUrl, "html", depth,
                    result.localRelPath, result.httpStatus, "downloaded",
                    result.sizeBytes, result.attempts, refs, null
            );
            entriesByUrl.put(normalizedUrl, entry);
            checkpoint.saveEntry(entry);

            downloadedHtml.put(result.localRelPath, new DownloadedFile(
                    result.finalUrl, result.localRelPath, result.localAbsPath, encoding, "html"
            ));
        }

        // Đọc và lưu bản gốc vào checkpoint.raw_sources + phân tích HTML ngoài lock
        byte[] rawBytes;
        try {
            rawBytes = Files.readAllBytes(result.localAbsPath);
        } catch (IOException e) {
            logger.warn("Không thể đọc tệp HTML vừa tải {}: {}", result.localAbsPath, e.getMessage());
            return;
        }
        checkpoint.saveRawSource(result.localRelPath, rawBytes, encoding);

        String htmlText = decodeText(rawBytes, encoding);
        HtmlParserUtil.HtmlParseResult parsed = HtmlParserUtil.parseHtml(htmlText, result.finalUrl);
        synchronized (lock) {
            for (String blob : parsed.blobUrls) {
                stats.warnings.add("Phát hiện blob: URL (" + blob + ") tại " + result.finalUrl + " - không hỗ trợ tải.");
            }
        }

        for (HtmlParserUtil.ExtractedAsset asset : parsed.assets) {
            enqueueAsset(asset.normalizedUrl(), asset.resourceHint(), asset.rawUrl(), result.finalUrl);
        }

        if (depth < config.getMaxDepth()) {
            for (String navUrl : parsed.navigationUrls) {
                enqueueHtml(navUrl, depth + 1, navUrl, result.finalUrl);
            }
        }

        emit("item", "[HTML OK cấp " + depth + "] " + result.finalUrl + " (" + result.sizeBytes + " B)");
    }

    private void processAsset(String normalizedUrl, String hint, String originalUrl) {
        synchronized (lock) {
            inFlight++;
        }
        FetchResult result;
        try {
            result = downloader.fetchToFile(
                    normalizedUrl,
                    u -> UrlUtils.isAllowedAssetHost(u, primaryHostname, config.getAllowedAssetHosts()),
                    this::allocateTarget,
                    false,
                    this::existingLookup,
                    stopFlag
            );
        } finally {
            synchronized (lock) {
                inFlight = Math.max(0, inFlight - 1);
            }
        }

        if ("stopped".equals(result.status)) {
            synchronized (lock) {
                assetQueue.addFirst(new AssetTask(normalizedUrl, hint, originalUrl));
            }
            return;
        }

        String rtype = "ok".equals(result.status)
                ? HttpDownloader.classifyResourceType(result.contentType, result.finalUrl, hint)
                : HttpDownloader.inferAssetTypeFromUrl(normalizedUrl, hint);
        String encoding;
        boolean isCssAsset = false;

        synchronized (lock) {
            List<String> refs = new ArrayList<>(assetRefs.getOrDefault(normalizedUrl, List.of()));
            processed++;
            checkpoint.upsertAssetQueue(normalizedUrl, hint, originalUrl, "done", refs);

            if ("alias".equals(result.status)) {
                registerAliasChainLocked(
                        normalizedUrl, result.redirectChain, result.finalUrl,
                        result.localRelPath, result.localAbsPath, rtype, "utf-8"
                );
                ManifestEntry entry = new ManifestEntry(
                        originalUrl, normalizedUrl, result.finalUrl, rtype, null,
                        result.localRelPath, result.httpStatus, "alias", 0, result.attempts,
                        refs, "Redirect tới tài nguyên đã được tải trước đó"
                );
                entriesByUrl.put(normalizedUrl, entry);
                checkpoint.saveEntry(entry);
                return;
            }

            if (!"ok".equals(result.status)) {
                boolean isSkipped = Set.of("out_of_scope_redirect", "robots_blocked", "too_large")
                        .contains(result.status);
                if (isSkipped) stats.skippedCount++;
                else stats.failedCount++;

                ManifestEntry entry = new ManifestEntry(
                        originalUrl, normalizedUrl, result.finalUrl, rtype, null,
                        null, result.httpStatus, isSkipped ? "skipped" : "failed",
                        result.sizeBytes, result.attempts, refs, result.error
                );
                entriesByUrl.put(normalizedUrl, entry);
                checkpoint.saveEntry(entry);
                emit("item", "[ASSET " + entry.getStatus() + "] " + normalizedUrl + ": " + result.error);
                return;
            }

            encoding = result.encoding != null ? result.encoding : "utf-8";
            registerAliasChainLocked(
                    normalizedUrl, result.redirectChain, result.finalUrl,
                    result.localRelPath, result.localAbsPath, rtype, encoding
            );
            scheduledAssets.add(result.finalUrl);
            stats.assetsDownloaded++;
            stats.totalBytes += result.sizeBytes;

            ManifestEntry entry = new ManifestEntry(
                    originalUrl, normalizedUrl, result.finalUrl, rtype, null,
                    result.localRelPath, result.httpStatus, "downloaded",
                    result.sizeBytes, result.attempts, refs, null
            );
            entriesByUrl.put(normalizedUrl, entry);
            checkpoint.saveEntry(entry);

            if ("css".equals(rtype) && !HttpDownloader.isHtmlContentType(result.contentType)) {
                isCssAsset = true;
                downloadedCss.put(result.localRelPath, new DownloadedFile(
                        result.finalUrl, result.localRelPath, result.localAbsPath, encoding, "css"
                ));
            }
        }

        if (isCssAsset) {
            byte[] rawBytes;
            try {
                rawBytes = Files.readAllBytes(result.localAbsPath);
            } catch (IOException e) {
                logger.warn("Không thể đọc tệp CSS {}: {}", result.localAbsPath, e.getMessage());
                return;
            }
            checkpoint.saveRawSource(result.localRelPath, rawBytes, encoding);

            String cssText = decodeText(rawBytes, encoding);
            for (CssParserUtil.CssReference ref : CssParserUtil.extractCssReferences(cssText, false)) {
                UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(ref.url(), result.finalUrl);
                if ("blob".equals(resolved.kind())) {
                    synchronized (lock) {
                        stats.warnings.add("Phát hiện blob: URL (" + ref.url() + ") trong CSS " + result.finalUrl);
                    }
                } else if ("http".equals(resolved.kind()) && resolved.normalizedUrl() != null) {
                    String subHint = "import".equals(ref.kind()) ? "css" : "other";
                    enqueueAsset(resolved.normalizedUrl(), subHint, ref.url(), result.finalUrl);
                }
            }
        }

        emit("item", "[ASSET OK " + rtype + "] " + result.finalUrl + " (" + result.sizeBytes + " B)");
    }

    /**
     * Giai đoạn 2: Viết lại liên kết trong toàn bộ CSS rồi HTML.
     * Luôn đọc từ bản gốc lưu trong checkpoint.raw_sources (nếu có) để resume/retry nhiều lần không làm hỏng bản sao.
     */
    private void rewriteAllFiles() throws IOException {
        Set<String> modifiedCssRelPaths = new HashSet<>();
        Set<String> failedAssetUrls = collectFailedAssetUrls();

        for (DownloadedFile cssItem : downloadedCss.values()) {
            if (!Files.isRegularFile(cssItem.localAbsPath())) continue;
            String originalText = readOriginalSourceText(cssItem);
            String rewrittenText = LinkRewriter.rewriteCssContent(
                    originalText,
                    cssItem.finalUrl(),
                    cssItem.localRelPath(),
                    urlToLocal,
                    failedAssetUrls,
                    false
            );
            if (!rewrittenText.equals(originalText)) {
                modifiedCssRelPaths.add(cssItem.localRelPath());
            }
            FileStorage.writeTextAtomic(cssItem.localAbsPath(), rewrittenText, StandardCharsets.UTF_8);
        }

        for (DownloadedFile htmlItem : downloadedHtml.values()) {
            if (!Files.isRegularFile(htmlItem.localAbsPath())) continue;
            String originalText = readOriginalSourceText(htmlItem);
            LinkRewriter.HtmlRewriteResult rewritten = LinkRewriter.rewriteHtmlContent(
                    originalText,
                    htmlItem.finalUrl(),
                    htmlItem.localRelPath(),
                    urlToLocal,
                    modifiedCssRelPaths,
                    failedAssetUrls
            );
            for (String note : rewritten.notes()) {
                logger.info("[{}] {}", htmlItem.localRelPath(), note);
            }
            FileStorage.writeTextAtomic(htmlItem.localAbsPath(), rewritten.html(), StandardCharsets.UTF_8);
        }
    }

    private Set<String> collectFailedAssetUrls() {
        Set<String> failed = new HashSet<>();
        synchronized (lock) {
            for (ManifestEntry entry : entriesByUrl.values()) {
                boolean isAssetEntry = entry.getDepth() == null || scheduledAssets.contains(entry.getNormalizedUrl());
                if ("failed".equals(entry.getStatus()) && isAssetEntry) {
                    if (entry.getNormalizedUrl() != null && !entry.getNormalizedUrl().isBlank()) {
                        failed.add(entry.getNormalizedUrl());
                    }
                    if (entry.getFinalUrl() != null && !entry.getFinalUrl().isBlank()) {
                        failed.add(entry.getFinalUrl());
                    }
                    if (entry.getOriginalUrl() != null && !entry.getOriginalUrl().isBlank()) {
                        try {
                            failed.add(UrlUtils.normalizeHttpUrl(entry.getOriginalUrl()).normalizedUrl());
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
        return failed;
    }

    private String readOriginalSourceText(DownloadedFile item) throws IOException {
        CheckpointStore.RawSourceRow raw = checkpoint.getRawSource(item.localRelPath());
        if (raw != null && raw.content() != null) {
            return decodeText(raw.content(), raw.encoding());
        }
        byte[] diskBytes = Files.readAllBytes(item.localAbsPath());
        return decodeText(diskBytes, item.encoding());
    }

    private static String decodeText(byte[] bytes, String encoding) {
        try {
            Charset cs = (encoding != null && !encoding.isBlank()) ? Charset.forName(encoding) : StandardCharsets.UTF_8;
            return new String(bytes, cs);
        } catch (Exception e) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }
}
