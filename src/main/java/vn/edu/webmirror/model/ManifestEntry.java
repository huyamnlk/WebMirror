package vn.edu.webmirror.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/**
 * Bản ghi cho một URL trong manifest.json (giữ đúng tên trường JSON của WebMirror).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ManifestEntry {
    @JsonProperty("original_url")
    private String originalUrl;

    @JsonProperty("normalized_url")
    private String normalizedUrl;

    @JsonProperty("final_url")
    private String finalUrl;

    @JsonProperty("resource_type")
    private String resourceType; // "html" | "css" | "js" | "image" | "font" | "other"

    @JsonProperty("depth")
    private Integer depth;

    @JsonProperty("local_path")
    private String localPath;

    @JsonProperty("http_status")
    private Integer httpStatus;

    @JsonProperty("status")
    private String status; // "downloaded" | "failed" | "skipped" | "alias"

    @JsonProperty("size_bytes")
    private long sizeBytes;

    @JsonProperty("attempts")
    private int attempts;

    @JsonProperty("referenced_by")
    private List<String> referencedBy = new ArrayList<>();

    @JsonProperty("error")
    private String error;

    public ManifestEntry() {
    }

    public ManifestEntry(
            String originalUrl,
            String normalizedUrl,
            String finalUrl,
            String resourceType,
            Integer depth,
            String localPath,
            Integer httpStatus,
            String status,
            long sizeBytes,
            int attempts,
            List<String> referencedBy,
            String error
    ) {
        this.originalUrl = originalUrl;
        this.normalizedUrl = normalizedUrl;
        this.finalUrl = finalUrl;
        this.resourceType = resourceType;
        this.depth = depth;
        this.localPath = localPath;
        this.httpStatus = httpStatus;
        this.status = status;
        this.sizeBytes = sizeBytes;
        this.attempts = attempts;
        this.referencedBy = referencedBy != null ? new ArrayList<>(referencedBy) : new ArrayList<>();
        this.error = error;
    }

    public String getOriginalUrl() { return originalUrl; }
    public void setOriginalUrl(String originalUrl) { this.originalUrl = originalUrl; }
    public String getNormalizedUrl() { return normalizedUrl; }
    public void setNormalizedUrl(String normalizedUrl) { this.normalizedUrl = normalizedUrl; }
    public String getFinalUrl() { return finalUrl; }
    public void setFinalUrl(String finalUrl) { this.finalUrl = finalUrl; }
    public String getResourceType() { return resourceType; }
    public void setResourceType(String resourceType) { this.resourceType = resourceType; }
    public Integer getDepth() { return depth; }
    public void setDepth(Integer depth) { this.depth = depth; }
    public String getLocalPath() { return localPath; }
    public void setLocalPath(String localPath) { this.localPath = localPath; }
    public Integer getHttpStatus() { return httpStatus; }
    public void setHttpStatus(Integer httpStatus) { this.httpStatus = httpStatus; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(long sizeBytes) { this.sizeBytes = sizeBytes; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }
    public List<String> getReferencedBy() { return referencedBy; }
    public void setReferencedBy(List<String> referencedBy) {
        this.referencedBy = referencedBy != null ? new ArrayList<>(referencedBy) : new ArrayList<>();
    }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
}
