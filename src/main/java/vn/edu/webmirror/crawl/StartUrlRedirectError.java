package vn.edu.webmirror.crawl;

/**
 * Ngoại lệ khi URL đầu vào redirect sang hostname khác.
 */
public class StartUrlRedirectError extends RuntimeException {
    private final String startUrl;
    private final String targetUrl;

    public StartUrlRedirectError(String startUrl, String targetUrl) {
        super("URL đầu vào (" + startUrl + ") chuyển hướng sang hostname khác (" + targetUrl
                + "). WebMirror không tự mở rộng phạm vi; hãy chạy lại với URL đích làm đầu vào.");
        this.startUrl = startUrl;
        this.targetUrl = targetUrl;
    }

    public String getStartUrl() { return startUrl; }
    public String getTargetUrl() { return targetUrl; }
}
