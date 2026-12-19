package vn.edu.webmirror.server;

import vn.edu.webmirror.config.ServeConfig;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Quản lý các HTTP server phục vụ bản sao cô lập origin (127.0.0.1:<ephemeral_port>).
 * Mỗi bản sao chạy trên một origin/cổng riêng, tách biệt hoàn toàn với API server.
 */
public class MirrorServerPool {
    private final Object lock = new Object();
    private final Map<String, MirrorHttpServer> servers = new HashMap<>();

    public String ensureRunning(String jobId, Path outputDir) throws IOException {
        synchronized (lock) {
            MirrorHttpServer existing = servers.get(jobId);
            if (existing != null) {
                return existing.getBaseUrl();
            }
            MirrorHttpServer srv = new MirrorHttpServer(new ServeConfig(outputDir, "127.0.0.1", 0));
            srv.start();
            servers.put(jobId, srv);
            return srv.getBaseUrl();
        }
    }

    public String getUrl(String jobId) {
        synchronized (lock) {
            MirrorHttpServer srv = servers.get(jobId);
            return srv != null ? srv.getBaseUrl() : null;
        }
    }

    public void shutdownAll() {
        List<MirrorHttpServer> toStop;
        synchronized (lock) {
            toStop = new ArrayList<>(servers.values());
            servers.clear();
        }
        for (MirrorHttpServer srv : toStop) {
            try {
                srv.close();
            } catch (Exception ignored) {
            }
        }
    }
}
