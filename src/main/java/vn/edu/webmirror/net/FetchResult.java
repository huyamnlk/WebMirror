package vn.edu.webmirror.net;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Kết quả chi tiết của một lần tải HTTP.
 */
public class FetchResult {
    // "ok", "failed", "skipped", "out_of_scope_redirect", "non_html", "too_large", "robots_blocked", "alias", "stopped"
    public String status;
    public String requestedUrl;
    public String finalUrl;
    public List<String> redirectChain = new ArrayList<>();
    public Integer httpStatus;
    public String contentType;
    public String encoding;
    public long sizeBytes;
    public int attempts;
    public String localRelPath;
    public Path localAbsPath;
    public String error;

    public static FetchResult of(String status, String requestedUrl, String finalUrl) {
        FetchResult r = new FetchResult();
        r.status = status;
        r.requestedUrl = requestedUrl;
        r.finalUrl = finalUrl;
        return r;
    }
}
