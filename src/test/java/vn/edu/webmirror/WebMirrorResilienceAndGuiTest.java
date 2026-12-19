package vn.edu.webmirror;

import com.sun.net.httpserver.HttpServer;
import vn.edu.webmirror.api.WebMirrorApiServer;
import vn.edu.webmirror.config.CrawlConfig;
import vn.edu.webmirror.crawl.CrawlOutput;
import vn.edu.webmirror.crawl.WebMirrorCrawler;
import vn.edu.webmirror.model.JobModels;
import vn.edu.webmirror.ui.client.ApiClient;
import vn.edu.webmirror.ui.view.WebMirrorFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.*;
import java.awt.*;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Kiểm thử bổ sung:
 * - Chặn 2 thao tác thay đổi cùng job đồng thời (HTTP 409 Conflict)
 * - Chính sách robots.txt (403 chặn origin, redirect ngoài phạm vi không đi theo)
 * - SSE client tự nhận diện mất kết nối (reconnecting) không treo ứng dụng
 * - Smoke test khởi tạo và đóng sạch Swing GUI trên EDT
 */
class WebMirrorResilienceAndGuiTest {

    @Test
    void testRobots403BlocksAndRobotsOutOfScopeRedirectWarns(@TempDir Path tmpDir) throws Exception {
        HttpServer denySrv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        denySrv.createContext("/", ex -> {
            try {
                if ("/robots.txt".equals(ex.getRequestURI().getPath())) {
                    ex.sendResponseHeaders(403, -1);
                } else {
                    byte[] html = "<html><body>Secret</body></html>".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "text/html");
                    ex.sendResponseHeaders(200, html.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(html); }
                }
            } finally {
                ex.close();
            }
        });
        denySrv.start();

        HttpServer redirSrv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirSrv.createContext("/", ex -> {
            try {
                if ("/robots.txt".equals(ex.getRequestURI().getPath())) {
                    ex.getResponseHeaders().set("Location", "http://outside.invalid/robots.txt");
                    ex.sendResponseHeaders(302, -1);
                } else {
                    byte[] html = "<html><body>Allowed with warning</body></html>".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "text/html");
                    ex.sendResponseHeaders(200, html.length);
                    try (OutputStream os = ex.getResponseBody()) { os.write(html); }
                }
            } finally {
                ex.close();
            }
        });
        redirSrv.start();

        try {
            CrawlConfig denyCfg = CrawlConfig.builder(
                    "http://127.0.0.1:" + denySrv.getAddress().getPort() + "/", tmpDir.resolve("deny"))
                    .maxDepth(0).delaySeconds(0.0).build();
            CrawlOutput denyOut = new WebMirrorCrawler(denyCfg).run();
            assertEquals(0, denyOut.stats().htmlDownloaded);
            assertTrue(denyOut.stats().skippedCount >= 1);

            CrawlConfig redirCfg = CrawlConfig.builder(
                    "http://127.0.0.1:" + redirSrv.getAddress().getPort() + "/", tmpDir.resolve("redir"))
                    .maxDepth(0).delaySeconds(0.0).build();
            CrawlOutput redirOut = new WebMirrorCrawler(redirCfg).run();
            assertEquals(1, redirOut.stats().htmlDownloaded);
            assertTrue(redirOut.stats().warnings.stream().anyMatch(w -> w.contains("redirect")));
        } finally {
            denySrv.stop(0);
            redirSrv.stop(0);
        }
    }

    @Test
    void testConcurrentMutationReturns409AndSseReconnectsOnDisconnect(@TempDir Path tmpDir) throws Exception {
        HttpServer slowSrv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowSrv.createContext("/", ex -> {
            try {
                try { Thread.sleep(600); } catch (InterruptedException ignored) {}
                byte[] html = "<html><body>Slow Page</body></html>".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/html");
                ex.sendResponseHeaders(200, html.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(html); }
            } finally {
                ex.close();
            }
        });
        slowSrv.start();

        Path dataDir = tmpDir.resolve("data");
        Path mirrorsDir = tmpDir.resolve("mirrors");
        WebMirrorApiServer api = new WebMirrorApiServer("127.0.0.1", 0, dataDir, mirrorsDir);
        api.start();
        String apiBase = api.getBaseUrl();

        try (ApiClient client = new ApiClient(apiBase);
             HttpClient rawHttp = HttpClient.newHttpClient()) {

            JobModels.CreateJobRequest req = new JobModels.CreateJobRequest();
            req.url = "http://127.0.0.1:" + slowSrv.getAddress().getPort() + "/";
            req.maxDepth = 0;
            req.delay = 0.0;
            req.respectRobots = false;
            JobModels.JobRecord job = client.createJob(req);

            HttpResponse<String> conflictResp = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(apiBase + "/api/jobs/" + job.jobId + "/resume"))
                            .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(409, conflictResp.statusCode());

            CountDownLatch connectedLatch = new CountDownLatch(1);
            CountDownLatch reconnectingLatch = new CountDownLatch(1);
            List<String> states = new CopyOnWriteArrayList<>();
            try (ApiClient.SseHandle sse = client.subscribeEvents(job.jobId, ev -> {}, st -> {
                states.add(st);
                if ("connected".equals(st)) connectedLatch.countDown();
                if ("reconnecting".equals(st)) reconnectingLatch.countDown();
            })) {
                assertTrue(connectedLatch.await(3, TimeUnit.SECONDS));
                api.close();
                assertTrue(reconnectingLatch.await(5, TimeUnit.SECONDS),
                        "SSE client phải chuyển trạng thái reconnecting khi mất kết nối: " + states);
            }
        } finally {
            api.close();
            slowSrv.stop(0);
        }
    }

    @Test
    void testSwingGuiSmokeInstantiationAndCleanup(@TempDir Path tmpDir) throws Exception {
        if (GraphicsEnvironment.isHeadless()) {
            return;
        }
        try (WebMirrorApiServer api = new WebMirrorApiServer("127.0.0.1", 0, tmpDir.resolve("d"), tmpDir.resolve("m"))) {
            api.start();
            CountDownLatch done = new CountDownLatch(1);
            Throwable[] edtError = new Throwable[1];
            SwingUtilities.invokeLater(() -> {
                try {
                    WebMirrorFrame frame = new WebMirrorFrame(api.getBaseUrl(), null);
                    frame.pack();
                    frame.dispose();
                } catch (Throwable t) {
                    edtError[0] = t;
                } finally {
                    done.countDown();
                }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertNull(edtError[0], "Không được có lỗi trên Swing EDT: " + edtError[0]);
            try (ApiClient probe = new ApiClient(api.getBaseUrl())) {
                assertTrue(probe.isHealthy());
            }
        }
    }
}
