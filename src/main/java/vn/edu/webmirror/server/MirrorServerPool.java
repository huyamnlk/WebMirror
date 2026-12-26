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
    private static final int LAN_MIRROR_PORT_START = 8100;
    private static final int LAN_MIRROR_PORT_END = 8199;

    private final Object lock = new Object();
    private final String bindHost;
    private final Map<String, MirrorHttpServer> servers = new HashMap<>();

    public MirrorServerPool() {
        this("127.0.0.1");
    }

    public MirrorServerPool(String bindHost) {
        this.bindHost = (bindHost == null || bindHost.isBlank()) ? "127.0.0.1" : bindHost.trim();
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) return true;
        String h = host.trim().toLowerCase();
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h);
    }

    public String ensureRunning(String jobId, Path outputDir) throws IOException {
        synchronized (lock) {
            MirrorHttpServer existing = servers.get(jobId);
            if (existing != null) {
                return existing.getBaseUrl();
            }
            MirrorHttpServer srv = createMirrorServer(outputDir);
            srv.start();
            servers.put(jobId, srv);
            return srv.getBaseUrl();
        }
    }

    private MirrorHttpServer createMirrorServer(Path outputDir) throws IOException {
        if (!isLoopbackHost(bindHost)) {
            // Khi chạy LAN (0.0.0.0 hoặc IP LAN), ưu tiên dải cổng cố định 8100..8199 để dễ mở Windows Firewall
            for (int port = LAN_MIRROR_PORT_START; port <= LAN_MIRROR_PORT_END; port++) {
                try {
                    return new MirrorHttpServer(new ServeConfig(outputDir, bindHost, port));
                } catch (IOException portBusy) {
                    // Thử cổng tiếp theo trong dải LAN
                }
            }
        }
        return new MirrorHttpServer(new ServeConfig(outputDir, bindHost, 0));
    }

    public String getUrl(String jobId) {
        synchronized (lock) {
            MirrorHttpServer srv = servers.get(jobId);
            return srv != null ? srv.getBaseUrl() : null;
        }
    }

    public void stop(String jobId) {
        MirrorHttpServer srv;
        synchronized (lock) {
            srv = servers.remove(jobId);
        }
        if (srv != null) {
            try {
                srv.close();
            } catch (Exception ignored) {
            }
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
