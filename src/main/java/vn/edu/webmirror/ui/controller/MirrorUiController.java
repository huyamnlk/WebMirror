package vn.edu.webmirror.ui.controller;

import vn.edu.webmirror.api.WebMirrorApiServer;
import vn.edu.webmirror.model.JobModels.*;
import vn.edu.webmirror.model.ProgressEvent;
import vn.edu.webmirror.ui.client.ApiClient;

import javax.swing.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Điều phối thao tác bất đồng bộ giữa giao diện Swing (View) và ApiClient.
 * - Mọi request REST và luồng đọc SSE chạy trên ExecutorService nền (ngoài Swing EDT).
 * - Mọi callback trả kết quả về View được tự động chuyển về EDT qua SwingUtilities.invokeLater.
 * - Khi đóng GUI, dọn dẹp SSE, Executor, ApiClient và chỉ tắt server nếu do GUI tự khởi tạo (ownedServer).
 */
public class MirrorUiController implements AutoCloseable {
    private final ApiClient apiClient;
    private final WebMirrorApiServer ownedServer;
    private final ExecutorService bgExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "webmirror-ui-controller");
        t.setDaemon(true);
        return t;
    });
    private volatile ApiClient.SseHandle activeSse;

    public MirrorUiController(String apiBaseUrl, WebMirrorApiServer ownedServer) {
        this.apiClient = new ApiClient(apiBaseUrl);
        this.ownedServer = ownedServer;
    }

    public String getApiBaseUrl() {
        return apiClient.getBaseUrl();
    }

    public boolean hasOwnedServer() {
        return ownedServer != null;
    }

    public void fetchJobsAsync(Consumer<List<JobRecord>> onSuccess, Consumer<String> onError) {
        bgExecutor.submit(() -> {
            try {
                List<JobRecord> jobs = apiClient.listJobs();
                SwingUtilities.invokeLater(() -> onSuccess.accept(jobs));
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> onError.accept(
                        "Không thể kết nối WebMirror Server (" + apiClient.getBaseUrl() + "): " + ex.getMessage()
                ));
            }
        });
    }

    public void fetchJobDetailAsync(String jobId, Consumer<JobDetailDto> onSuccess) {
        if (jobId == null) return;
        bgExecutor.submit(() -> {
            try {
                JobDetailDto detail = apiClient.getJobDetail(jobId);
                SwingUtilities.invokeLater(() -> onSuccess.accept(detail));
            } catch (Exception ignored) {
            }
        });
    }

    public void createJobAsync(CreateJobRequest req, Consumer<JobRecord> onSuccess, Consumer<String> onError) {
        bgExecutor.submit(() -> {
            try {
                JobRecord created = apiClient.createJob(req);
                SwingUtilities.invokeLater(() -> onSuccess.accept(created));
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> onError.accept("Không thể tạo tác vụ: " + ex.getMessage()));
            }
        });
    }

    public void stopJobAsync(String jobId, Runnable onSuccess, Consumer<String> onError) {
        runActionAsync(() -> apiClient.stopJob(jobId), onSuccess, onError);
    }

    public void resumeJobAsync(String jobId, Runnable onSuccess, Consumer<String> onError) {
        runActionAsync(() -> apiClient.resumeJob(jobId), onSuccess, onError);
    }

    public void retryFailedAsync(String jobId, List<String> extraHosts, Runnable onSuccess, Consumer<String> onError) {
        runActionAsync(() -> apiClient.retryFailed(jobId, extraHosts), onSuccess, onError);
    }

    public void verifyJobAsync(String jobId, boolean runBrowser, int maxPages, Runnable onSuccess, Consumer<String> onError) {
        runActionAsync(() -> apiClient.verifyJob(jobId, runBrowser, maxPages), onSuccess, onError);
    }

    public void openMirrorAsync(String jobId, Consumer<String> onSuccess, Consumer<String> onError) {
        bgExecutor.submit(() -> {
            try {
                String url = apiClient.openMirror(jobId);
                SwingUtilities.invokeLater(() -> onSuccess.accept(url));
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> onError.accept("Không thể mở bản sao: " + ex.getMessage()));
            }
        });
    }

    public void exportZipAsync(String jobId, Path dest, Runnable onSuccess, Consumer<String> onError) {
        runActionAsync(() -> apiClient.downloadZip(jobId, dest), onSuccess, onError);
    }

    public void saveReportAsync(String jobId, String format, Path dest, Runnable onSuccess, Consumer<String> onError) {
        runActionAsync(() -> {
            String content = apiClient.downloadReport(jobId, format);
            Files.writeString(dest, content, StandardCharsets.UTF_8);
        }, onSuccess, onError);
    }

    public void deleteJobsAsync(
            List<String> jobIds,
            boolean deleteAll,
            Consumer<java.util.Map<String, Object>> onSuccess,
            Consumer<String> onError
    ) {
        bgExecutor.submit(() -> {
            try {
                java.util.Map<String, Object> res = apiClient.deleteJobsBatch(jobIds, deleteAll);
                SwingUtilities.invokeLater(() -> onSuccess.accept(res));
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> onError.accept("Không thể xóa tác vụ: " + ex.getMessage()));
            }
        });
    }

    public void subscribeJobEvents(
            String jobId,
            Consumer<ProgressEvent> onEventEdt,
            Consumer<String> onStateChangeEdt
    ) {
        closeActiveSse();
        if (jobId == null) return;
        this.activeSse = apiClient.subscribeEvents(
                jobId,
                ev -> SwingUtilities.invokeLater(() -> onEventEdt.accept(ev)),
                st -> SwingUtilities.invokeLater(() -> onStateChangeEdt.accept(st))
        );
    }

    public void closeActiveSse() {
        ApiClient.SseHandle prev = this.activeSse;
        this.activeSse = null;
        if (prev != null) {
            prev.close();
        }
    }

    private void runActionAsync(CheckedRunnable action, Runnable onSuccess, Consumer<String> onError) {
        bgExecutor.submit(() -> {
            try {
                action.run();
                SwingUtilities.invokeLater(onSuccess);
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> onError.accept(ex.getMessage()));
            }
        });
    }

    @Override
    public void close() {
        closeActiveSse();
        bgExecutor.shutdownNow();
        apiClient.close();
        if (ownedServer != null) {
            ownedServer.close();
        }
    }

    @FunctionalInterface
    private interface CheckedRunnable {
        void run() throws Exception;
    }
}
