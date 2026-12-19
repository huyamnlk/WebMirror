package vn.edu.webmirror.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProgressEvent {
    @JsonProperty("type")
    public String type;

    @JsonProperty("phase")
    public String phase;

    @JsonProperty("discovered")
    public Integer discovered;

    @JsonProperty("processed")
    public Integer processed;

    @JsonProperty("pending")
    public Integer pending;

    @JsonProperty("in_flight")
    public Integer inFlight;

    @JsonProperty("html_downloaded")
    public Integer htmlDownloaded;

    @JsonProperty("assets_downloaded")
    public Integer assetsDownloaded;

    @JsonProperty("duplicates_skipped")
    public Integer duplicatesSkipped;

    @JsonProperty("failed_count")
    public Integer failedCount;

    @JsonProperty("skipped_count")
    public Integer skippedCount;

    @JsonProperty("total_bytes")
    public Long totalBytes;

    @JsonProperty("message")
    public String message;

    @JsonProperty("passed")
    public Boolean passed;

    @JsonProperty("timestamp")
    public Double timestamp;

    public ProgressEvent() {}
}
