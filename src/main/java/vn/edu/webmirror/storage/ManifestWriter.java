package vn.edu.webmirror.storage;

import vn.edu.webmirror.model.CrawlStats;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.model.ManifestData;
import vn.edu.webmirror.model.ManifestEntry;
import vn.edu.webmirror.net.UrlUtils;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/**
 * Quản lý manifest.json, biểu đồ liên kết và báo cáo thống kê chi tiết cuối phiên thu thập.
 */
public final class ManifestWriter {
    private static final Set<String> ESSENTIAL_ASSET_TYPES = Set.of("css", "js", "image", "font");

    private ManifestWriter() {}

    public static String formatBytes(long numBytes) {
        if (numBytes < 1024L) {
            return numBytes + " B";
        }
        if (numBytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KiB", numBytes / 1024.0);
        }
        return String.format(Locale.US, "%.2f MiB", numBytes / (1024.0 * 1024.0));
    }

    public static List<String> collectSuggestedCdnHosts(List<ManifestEntry> entries, String primaryHostname) {
        Set<String> hosts = new TreeSet<>();
        String primaryLow = primaryHostname != null ? primaryHostname.toLowerCase(Locale.ROOT) : null;
        for (ManifestEntry e : entries) {
            if ("skipped".equals(e.getStatus())
                    && ESSENTIAL_ASSET_TYPES.contains(e.getResourceType())
                    && e.getError() != null
                    && e.getError().toLowerCase(Locale.ROOT).contains("hostname")) {
                String host = UrlUtils.extractHostname(e.getNormalizedUrl());
                if (host != null && (primaryLow == null || !host.equals(primaryLow))) {
                    hosts.add(host);
                }
            }
        }
        return new ArrayList<>(hosts);
    }

    public static Path writeManifest(
            Path outputDir,
            String startUrl,
            int maxDepth,
            CrawlStats stats,
            List<ManifestEntry> entries,
            List<ManifestData.LinkEdge> edges,
            String phase
    ) throws IOException {
        double avgSpeed = stats.elapsedSeconds > 0
                ? Math.round((stats.totalBytes / stats.elapsedSeconds) * 10.0) / 10.0
                : 0.0;
        String primaryHost = UrlUtils.extractHostname(startUrl);
        List<String> suggestedCdn = collectSuggestedCdnHosts(entries, primaryHost);

        ManifestData data = new ManifestData();
        data.generatedAt = Instant.now().toString();
        data.startUrl = startUrl;
        data.maxDepth = maxDepth;
        data.phase = phase;

        ManifestData.ManifestSummary summary = new ManifestData.ManifestSummary();
        summary.htmlDownloaded = stats.htmlDownloaded;
        summary.assetsDownloaded = stats.assetsDownloaded;
        summary.duplicatesSkipped = stats.duplicatesSkipped;
        summary.failedCount = stats.failedCount;
        summary.skippedCount = stats.skippedCount;
        summary.totalBytes = stats.totalBytes;
        summary.elapsedSeconds = Math.round(stats.elapsedSeconds * 1000.0) / 1000.0;
        summary.avgBytesPerSec = avgSpeed;
        summary.suggestedAllowAssetHosts = suggestedCdn;
        summary.warnings = new ArrayList<>(stats.warnings);
        data.summary = summary;

        data.linkGraph = edges != null ? new ArrayList<>(edges) : new ArrayList<>();
        data.entries = new ArrayList<>(entries);

        Path manifestPath = outputDir.resolve("manifest.json");
        String json = JsonUtil.PRETTY_MAPPER.writeValueAsString(data);
        FileStorage.writeTextAtomic(manifestPath, json);
        return manifestPath;
    }

    public static String formatSummaryReport(
            String startUrl,
            Path outputDir,
            CrawlStats stats,
            List<ManifestEntry> entries
    ) {
        List<ManifestEntry> essentialMissing = entries.stream()
                .filter(e -> ("failed".equals(e.getStatus()) || "skipped".equals(e.getStatus()))
                        && ESSENTIAL_ASSET_TYPES.contains(e.getResourceType()))
                .toList();
        String primaryHost = UrlUtils.extractHostname(startUrl);
        List<String> suggestedCdn = collectSuggestedCdnHosts(entries, primaryHost);
        String speedText = stats.elapsedSeconds > 0
                ? formatBytes((long) (stats.totalBytes / stats.elapsedSeconds)) + "/s"
                : "N/A";

        StringBuilder sb = new StringBuilder();
        String sep = "=".repeat(68);
        sb.append(sep).append('\n');
        sb.append("BÁO CÁO THU THẬP WEBMIRROR\n");
        sb.append(sep).append('\n');
        sb.append("URL bắt đầu        : ").append(startUrl).append('\n');
        sb.append("Thư mục lưu trữ    : ").append(outputDir.toAbsolutePath().normalize()).append('\n');
        sb.append("Trang HTML đã tải  : ").append(stats.htmlDownloaded).append('\n');
        sb.append("Tài nguyên đã tải  : ").append(stats.assetsDownloaded).append('\n');
        sb.append("URL trùng bỏ qua   : ").append(stats.duplicatesSkipped).append('\n');
        sb.append("Mục lỗi / bỏ qua   : ").append(stats.failedCount).append(" lỗi, ").append(stats.skippedCount).append(" bỏ qua\n");
        sb.append("Tổng dữ liệu tải   : ").append(formatBytes(stats.totalBytes)).append(" (").append(stats.totalBytes).append(" bytes)\n");
        sb.append(String.format(Locale.US, "Thời gian / Tốc độ : %.2f giây (%s)\n", stats.elapsedSeconds, speedText));
        sb.append("-".repeat(68)).append('\n');

        if (!essentialMissing.isEmpty() || stats.failedCount > 0 || !stats.warnings.isEmpty()) {
            sb.append("TRẠNG THÁI: Đã tải xong nhưng CÒN TÀI NGUYÊN LỖI/BỎ QUA (chưa kiểm chứng offline hoàn chỉnh):\n");
            if (!essentialMissing.isEmpty()) {
                sb.append("  - Có ").append(essentialMissing.size())
                        .append(" tài nguyên (CSS/JS/ảnh/font) chưa tải cục bộ (mục lỗi từ máy chủ nguồn đã trung hòa an toàn; mục ngoài phạm vi giữ URL trực tuyến):\n");
                int show = Math.min(5, essentialMissing.size());
                for (int i = 0; i < show; i++) {
                    ManifestEntry item = essentialMissing.get(i);
                    String refInfo = (item.getReferencedBy() != null && !item.getReferencedBy().isEmpty())
                            ? " | tham chiếu bởi: " + item.getReferencedBy().get(0)
                            : "";
                    String err = item.getError() != null ? item.getError() : item.getStatus();
                    sb.append("      * [").append(item.getResourceType()).append("] ")
                            .append(item.getNormalizedUrl()).append(" (").append(err).append(refInfo).append(")\n");
                }
                if (essentialMissing.size() > 5) {
                    sb.append("      ... và ").append(essentialMissing.size() - 5)
                            .append(" tài nguyên khác (xem manifest.json).\n");
                }
            }
            if (!suggestedCdn.isEmpty()) {
                StringBuilder flags = new StringBuilder();
                for (String h : suggestedCdn) {
                    if (!flags.isEmpty()) flags.append(' ');
                    flags.append("--allow-asset-host ").append(h);
                }
                sb.append("  - Gợi ý: Nếu muốn tải thêm tài nguyên từ CDN ngoài miền này, hãy chạy lại với: ")
                        .append(flags).append('\n');
            }
            if (stats.failedCount > 0) {
                sb.append("  - Tổng mục thất bại: ").append(stats.failedCount).append(" (xem manifest.json).\n");
            }
            int warnShow = Math.min(5, stats.warnings.size());
            for (int i = 0; i < warnShow; i++) {
                sb.append("  - Cảnh báo: ").append(stats.warnings.get(i)).append('\n');
            }
        } else {
            sb.append("TRẠNG THÁI: Đã tải xong toàn bộ HTML và tài nguyên tĩnh trong phạm vi (chưa chạy kiểm chứng offline bằng trình duyệt).\n");
        }
        sb.append(sep);
        return sb.toString();
    }
}
