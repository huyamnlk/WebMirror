package vn.edu.webmirror.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ManifestData {
    @JsonProperty("generated_at")
    public String generatedAt;

    @JsonProperty("start_url")
    public String startUrl;

    @JsonProperty("max_depth")
    public int maxDepth;

    @JsonProperty("phase")
    public String phase;

    @JsonProperty("summary")
    public ManifestSummary summary;

    @JsonProperty("link_graph")
    public List<LinkEdge> linkGraph = new ArrayList<>();

    @JsonProperty("entries")
    public List<ManifestEntry> entries = new ArrayList<>();

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ManifestSummary {
        @JsonProperty("html_downloaded")
        public int htmlDownloaded;

        @JsonProperty("assets_downloaded")
        public int assetsDownloaded;

        @JsonProperty("duplicates_skipped")
        public int duplicatesSkipped;

        @JsonProperty("failed_count")
        public int failedCount;

        @JsonProperty("skipped_count")
        public int skippedCount;

        @JsonProperty("total_bytes")
        public long totalBytes;

        @JsonProperty("elapsed_seconds")
        public double elapsedSeconds;

        @JsonProperty("avg_bytes_per_sec")
        public double avgBytesPerSec;

        @JsonProperty("suggested_allow_asset_hosts")
        public List<String> suggestedAllowAssetHosts = new ArrayList<>();

        @JsonProperty("warnings")
        public List<String> warnings = new ArrayList<>();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LinkEdge {
        @JsonProperty("source")
        public String source;

        @JsonProperty("target")
        public String target;

        public LinkEdge() {}

        public LinkEdge(String source, String target) {
            this.source = source;
            this.target = target;
        }
    }
}
