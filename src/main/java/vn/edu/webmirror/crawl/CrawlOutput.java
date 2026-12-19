package vn.edu.webmirror.crawl;

import vn.edu.webmirror.model.CrawlStats;
import vn.edu.webmirror.model.ManifestData;
import vn.edu.webmirror.model.ManifestEntry;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Kết quả trả về sau khi kết thúc (hoặc dừng an toàn) phiên thu thập.
 */
public record CrawlOutput(
        String startUrl,
        Path outputDir,
        Path manifestPath,
        CrawlStats stats,
        List<ManifestEntry> entries,
        Map<String, String> urlToLocal,
        List<ManifestData.LinkEdge> edges,
        boolean stopped
) {}
