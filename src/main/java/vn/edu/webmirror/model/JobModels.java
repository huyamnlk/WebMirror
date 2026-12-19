package vn.edu.webmirror.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Các DTO cho REST API quản lý Job (khớp hoàn toàn schema của WebMirror API).
 */
public final class JobModels {
    private JobModels() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CreateJobRequest {
        @JsonProperty("url")
        public String url;

        @JsonProperty("mirror_name")
        public String mirrorName;

        @JsonProperty("max_depth")
        public Integer maxDepth = 2;

        @JsonProperty("concurrency")
        public Integer concurrency = 4;

        @JsonProperty("timeout")
        public Double timeout = 15.0;

        @JsonProperty("retries")
        public Integer retries = 3;

        @JsonProperty("delay")
        public Double delay = 0.2;

        @JsonProperty("max_pages")
        public Integer maxPages = 100;

        @JsonProperty("max_size_bytes")
        public Long maxSizeBytes = 10L * 1024L * 1024L;

        @JsonProperty("allowed_asset_hosts")
        public List<String> allowedAssetHosts = new ArrayList<>();

        @JsonProperty("respect_robots")
        public Boolean respectRobots = true;

        /**
         * Validation theo đúng giới hạn API (khác với CLI/core ở mức chặn an toàn cho server).
         */
        public void validateForApi() {
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("url không được để trống");
            }
            int d = maxDepth != null ? maxDepth : 2;
            if (d < 0 || d > 5) {
                throw new IllegalArgumentException("max_depth phải trong khoảng 0..5");
            }
            int c = concurrency != null ? concurrency : 4;
            if (c < 1 || c > 16) {
                throw new IllegalArgumentException("concurrency phải trong khoảng 1..16");
            }
            double t = timeout != null ? timeout : 15.0;
            if (t <= 0.5 || t > 120.0) {
                throw new IllegalArgumentException("timeout phải trong khoảng (0.5, 120.0]");
            }
            int r = retries != null ? retries : 3;
            if (r < 0 || r > 10) {
                throw new IllegalArgumentException("retries phải trong khoảng 0..10");
            }
            double dl = delay != null ? delay : 0.2;
            if (dl < 0.0 || dl > 30.0) {
                throw new IllegalArgumentException("delay phải trong khoảng 0.0..30.0");
            }
            int mp = maxPages != null ? maxPages : 100;
            if (mp < 1 || mp > 1000) {
                throw new IllegalArgumentException("max_pages phải trong khoảng 1..1000");
            }
            long ms = maxSizeBytes != null ? maxSizeBytes : (10L * 1024L * 1024L);
            if (ms < 1024L || ms > 100L * 1024L * 1024L) {
                throw new IllegalArgumentException("max_size_bytes phải trong khoảng 1024..104857600");
            }
            this.maxDepth = d;
            this.concurrency = c;
            this.timeout = t;
            this.retries = r;
            this.delay = dl;
            this.maxPages = mp;
            this.maxSizeBytes = ms;
            if (this.allowedAssetHosts == null) {
                this.allowedAssetHosts = new ArrayList<>();
            }
            if (this.respectRobots == null) {
                this.respectRobots = true;
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RetryFailedRequest {
        @JsonProperty("allowed_asset_hosts")
        public List<String> allowedAssetHosts;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class VerifyRequest {
        @JsonProperty("run_browser")
        public Boolean runBrowser = true;

        @JsonProperty("max_browser_pages")
        public Integer maxBrowserPages = 15;

        public void validateForApi() {
            int pages = maxBrowserPages != null ? maxBrowserPages : 15;
            if (pages < 1 || pages > 100) {
                throw new IllegalArgumentException("max_browser_pages phải trong khoảng 1..100");
            }
            this.maxBrowserPages = pages;
            if (this.runBrowser == null) {
                this.runBrowser = true;
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class JobConfigDto {
        @JsonProperty("url")
        public String url;

        @JsonProperty("max_depth")
        public int maxDepth;

        @JsonProperty("concurrency")
        public int concurrency;

        @JsonProperty("timeout")
        public double timeout;

        @JsonProperty("retries")
        public int retries;

        @JsonProperty("delay")
        public double delay;

        @JsonProperty("max_pages")
        public int maxPages;

        @JsonProperty("max_size_bytes")
        public long maxSizeBytes;

        @JsonProperty("allowed_asset_hosts")
        public List<String> allowedAssetHosts = new ArrayList<>();

        @JsonProperty("respect_robots")
        public boolean respectRobots = true;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class JobRecord {
        @JsonProperty("job_id")
        public String jobId;

        @JsonProperty("start_url")
        public String startUrl;

        @JsonProperty("mirror_name")
        public String mirrorName;

        @JsonProperty("output_dir")
        public String outputDir;

        @JsonProperty("config")
        public JobConfigDto config;

        @JsonProperty("status")
        public String status;

        @JsonProperty("phase")
        public String phase;

        @JsonProperty("created_at")
        public String createdAt;

        @JsonProperty("updated_at")
        public String updatedAt;

        @JsonProperty("summary")
        public Map<String, Object> summary = new LinkedHashMap<>();

        @JsonProperty("error")
        public String error;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class JobDetailDto extends JobRecord {
        @JsonProperty("mirror_url")
        public String mirrorUrl;

        @JsonProperty("latest_progress")
        public ProgressEvent latestProgress;

        @JsonProperty("recent_logs")
        public List<ProgressEvent> recentLogs = new ArrayList<>();

        @JsonProperty("manifest")
        public ManifestData manifest;

        @JsonProperty("verify_report")
        public VerifyModels.OfflineVerifyReport verifyReport;

        public static JobDetailDto fromRecord(JobRecord r) {
            JobDetailDto d = new JobDetailDto();
            d.jobId = r.jobId;
            d.startUrl = r.startUrl;
            d.mirrorName = r.mirrorName;
            d.outputDir = r.outputDir;
            d.config = r.config;
            d.status = r.status;
            d.phase = r.phase;
            d.createdAt = r.createdAt;
            d.updatedAt = r.updatedAt;
            d.summary = r.summary != null ? new LinkedHashMap<>(r.summary) : new LinkedHashMap<>();
            d.error = r.error;
            return d;
        }
    }
}
