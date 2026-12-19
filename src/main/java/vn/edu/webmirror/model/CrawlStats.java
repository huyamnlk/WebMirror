package vn.edu.webmirror.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Thống kê tổng hợp của một phiên thu thập.
 */
public class CrawlStats {
    public int htmlDownloaded = 0;
    public int assetsDownloaded = 0;
    public int duplicatesSkipped = 0;
    public int failedCount = 0;
    public int skippedCount = 0;
    public long totalBytes = 0;
    public double elapsedSeconds = 0.0;
    public final List<String> warnings = new ArrayList<>();
}
