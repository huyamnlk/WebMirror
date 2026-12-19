package vn.edu.webmirror.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Các DTO cho báo cáo kiểm chứng offline 2 lớp (Tĩnh + Trình duyệt).
 */
public final class VerifyModels {
    private VerifyModels() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class StaticIssue {
        @JsonProperty("source_file")
        public String sourceFile;

        @JsonProperty("reference")
        public String reference;

        @JsonProperty("tag_or_context")
        public String tagOrContext;

        @JsonProperty("kind")
        public String kind; // "missing_local_asset" | "external_asset" | "broken_local_nav" | "external_nav"

        public StaticIssue() {}

        public StaticIssue(String sourceFile, String reference, String tagOrContext, String kind) {
            this.sourceFile = sourceFile;
            this.reference = reference;
            this.tagOrContext = tagOrContext;
            this.kind = kind;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class StaticVerifyResult {
        @JsonProperty("html_files_scanned")
        public int htmlFilesScanned;

        @JsonProperty("css_files_scanned")
        public int cssFilesScanned;

        @JsonProperty("missing_local_assets")
        public List<StaticIssue> missingLocalAssets = new ArrayList<>();

        @JsonProperty("external_asset_urls")
        public List<StaticIssue> externalAssetUrls = new ArrayList<>();

        @JsonProperty("broken_local_nav_links")
        public List<StaticIssue> brokenLocalNavLinks = new ArrayList<>();

        @JsonProperty("external_navigation_links")
        public List<StaticIssue> externalNavigationLinks = new ArrayList<>();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BrowserPageResult {
        @JsonProperty("local_path")
        public String localPath;

        @JsonProperty("url")
        public String url;

        @JsonProperty("status")
        public String status = "ok"; // "ok" | "error"

        @JsonProperty("http_status")
        public Integer httpStatus;

        @JsonProperty("blocked_external_requests")
        public List<String> blockedExternalRequests = new ArrayList<>();

        @JsonProperty("local_http_errors")
        public List<Map<String, Object>> localHttpErrors = new ArrayList<>();

        @JsonProperty("failed_requests")
        public List<Map<String, Object>> failedRequests = new ArrayList<>();

        @JsonProperty("console_errors")
        public List<String> consoleErrors = new ArrayList<>();

        @JsonProperty("page_errors")
        public List<String> pageErrors = new ArrayList<>();

        @JsonProperty("error")
        public String error;

        public BrowserPageResult() {}

        public BrowserPageResult(String localPath, String url) {
            this.localPath = localPath;
            this.url = url;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BrowserVerifyResult {
        @JsonProperty("executed")
        public boolean executed = false;

        @JsonProperty("skipped_reason")
        public String skippedReason;

        @JsonProperty("total_html_pages")
        public int totalHtmlPages;

        @JsonProperty("pages_checked_count")
        public int pagesCheckedCount;

        @JsonProperty("partial_check")
        public boolean partialCheck;

        @JsonProperty("pages")
        public List<BrowserPageResult> pages = new ArrayList<>();

        @JsonProperty("total_blocked_external")
        public int totalBlockedExternal;

        @JsonProperty("total_local_http_errors")
        public int totalLocalHttpErrors;

        @JsonProperty("total_console_errors")
        public int totalConsoleErrors;

        @JsonProperty("disclaimer")
        public String disclaimer =
                "Kiểm chứng trình duyệt chỉ kiểm tra việc nạp trang và tài nguyên ban đầu trong điều kiện "
                        + "chặn mọi request ra ngoài origin cục bộ; không khẳng định đã kiểm chứng mọi tương tác người dùng.";
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfflineVerifyReport {
        @JsonProperty("generated_at")
        public String generatedAt;

        @JsonProperty("output_dir")
        public String outputDir;

        @JsonProperty("static")
        public StaticVerifyResult staticResult;

        @JsonProperty("browser")
        public BrowserVerifyResult browser;

        @JsonProperty("passed_offline_assets")
        public boolean passedOfflineAssets;

        @JsonProperty("summary_message")
        public String summaryMessage;
    }
}
