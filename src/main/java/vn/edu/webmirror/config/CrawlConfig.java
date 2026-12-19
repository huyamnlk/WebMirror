package vn.edu.webmirror.config;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Cấu hình bất biến cho phiên thu thập website (CrawlConfig).
 * Giữ nguyên toàn bộ giá trị mặc định và quy tắc validation của core WebMirror.
 */
public final class CrawlConfig {
    public static final String DEFAULT_USER_AGENT =
            "WebMirror/2.0 (+https://localhost/webmirror; Academic Network Programming Project)";

    public static final int DEFAULT_MAX_DEPTH = 2;
    public static final double DEFAULT_TIMEOUT_SECONDS = 15.0;
    public static final int DEFAULT_RETRIES = 3;
    public static final double DEFAULT_DELAY_SECONDS = 0.2;
    public static final int DEFAULT_MAX_PAGES = 100;
    public static final long DEFAULT_MAX_SIZE_BYTES = 10L * 1024L * 1024L; // 10 MiB
    public static final int DEFAULT_MAX_REDIRECTS = 5;
    public static final int DEFAULT_CONCURRENCY = 4;

    private final String startUrl;
    private final Path outputDir;
    private final int maxDepth;
    private final double timeoutSeconds;
    private final int retries;
    private final double delaySeconds;
    private final int maxPages;
    private final long maxSizeBytes;
    private final int maxRedirects;
    private final int concurrency;
    private final Set<String> allowedAssetHosts;
    private final String userAgent;
    private final boolean respectRobots;
    private final boolean verbose;

    private CrawlConfig(Builder builder) {
        this.startUrl = Objects.requireNonNull(builder.startUrl, "startUrl không được null");
        this.outputDir = Objects.requireNonNull(builder.outputDir, "outputDir không được null");
        this.maxDepth = builder.maxDepth;
        this.timeoutSeconds = builder.timeoutSeconds;
        this.retries = builder.retries;
        this.delaySeconds = builder.delaySeconds;
        this.maxPages = builder.maxPages;
        this.maxSizeBytes = builder.maxSizeBytes;
        this.maxRedirects = builder.maxRedirects;
        this.concurrency = builder.concurrency;
        Set<String> hosts = new LinkedHashSet<>();
        if (builder.allowedAssetHosts != null) {
            for (String h : builder.allowedAssetHosts) {
                if (h != null && !h.isBlank()) {
                    hosts.add(h.trim().toLowerCase());
                }
            }
        }
        this.allowedAssetHosts = Collections.unmodifiableSet(hosts);
        this.userAgent = (builder.userAgent == null || builder.userAgent.isBlank())
                ? DEFAULT_USER_AGENT
                : builder.userAgent;
        this.respectRobots = builder.respectRobots;
        this.verbose = builder.verbose;

        validate();
    }

    private void validate() {
        if (maxDepth < 0) {
            throw new IllegalArgumentException("max_depth phải >= 0");
        }
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("timeout phải > 0");
        }
        if (retries < 0) {
            throw new IllegalArgumentException("retries phải >= 0");
        }
        if (delaySeconds < 0) {
            throw new IllegalArgumentException("delay phải >= 0");
        }
        if (maxPages <= 0) {
            throw new IllegalArgumentException("max_pages phải > 0");
        }
        if (maxSizeBytes <= 0) {
            throw new IllegalArgumentException("max_size_bytes phải > 0");
        }
        if (maxRedirects < 0) {
            throw new IllegalArgumentException("max_redirects phải >= 0");
        }
        if (concurrency < 1 || concurrency > 32) {
            throw new IllegalArgumentException("concurrency phải trong khoảng 1..32");
        }
    }

    public static Builder builder(String startUrl, Path outputDir) {
        return new Builder(startUrl, outputDir);
    }

    public String getStartUrl() { return startUrl; }
    public Path getOutputDir() { return outputDir; }
    public int getMaxDepth() { return maxDepth; }
    public double getTimeoutSeconds() { return timeoutSeconds; }
    public int getRetries() { return retries; }
    public double getDelaySeconds() { return delaySeconds; }
    public int getMaxPages() { return maxPages; }
    public long getMaxSizeBytes() { return maxSizeBytes; }
    public int getMaxRedirects() { return maxRedirects; }
    public int getConcurrency() { return concurrency; }
    public Set<String> getAllowedAssetHosts() { return allowedAssetHosts; }
    public String getUserAgent() { return userAgent; }
    public boolean isRespectRobots() { return respectRobots; }
    public boolean isVerbose() { return verbose; }

    public static final class Builder {
        private final String startUrl;
        private final Path outputDir;
        private int maxDepth = DEFAULT_MAX_DEPTH;
        private double timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        private int retries = DEFAULT_RETRIES;
        private double delaySeconds = DEFAULT_DELAY_SECONDS;
        private int maxPages = DEFAULT_MAX_PAGES;
        private long maxSizeBytes = DEFAULT_MAX_SIZE_BYTES;
        private int maxRedirects = DEFAULT_MAX_REDIRECTS;
        private int concurrency = DEFAULT_CONCURRENCY;
        private Set<String> allowedAssetHosts = Set.of();
        private String userAgent = DEFAULT_USER_AGENT;
        private boolean respectRobots = true;
        private boolean verbose = false;

        private Builder(String startUrl, Path outputDir) {
            this.startUrl = startUrl;
            this.outputDir = outputDir;
        }

        public Builder maxDepth(int v) { this.maxDepth = v; return this; }
        public Builder timeoutSeconds(double v) { this.timeoutSeconds = v; return this; }
        public Builder retries(int v) { this.retries = v; return this; }
        public Builder delaySeconds(double v) { this.delaySeconds = v; return this; }
        public Builder maxPages(int v) { this.maxPages = v; return this; }
        public Builder maxSizeBytes(long v) { this.maxSizeBytes = v; return this; }
        public Builder maxRedirects(int v) { this.maxRedirects = v; return this; }
        public Builder concurrency(int v) { this.concurrency = v; return this; }
        public Builder allowedAssetHosts(Set<String> v) { this.allowedAssetHosts = v; return this; }
        public Builder userAgent(String v) { this.userAgent = v; return this; }
        public Builder respectRobots(boolean v) { this.respectRobots = v; return this; }
        public Builder verbose(boolean v) { this.verbose = v; return this; }

        public CrawlConfig build() {
            return new CrawlConfig(this);
        }
    }
}
