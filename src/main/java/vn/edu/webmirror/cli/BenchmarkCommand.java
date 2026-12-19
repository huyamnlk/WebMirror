package vn.edu.webmirror.cli;

import com.sun.net.httpserver.HttpServer;
import vn.edu.webmirror.config.CrawlConfig;
import vn.edu.webmirror.crawl.CrawlOutput;
import vn.edu.webmirror.crawl.WebMirrorCrawler;
import vn.edu.webmirror.server.FixtureSiteServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * Thí nghiệm đo so sánh tải tuần tự (concurrency=1) với tải đồng thời (concurrency=4) trên fixture cục bộ.
 */
public final class BenchmarkCommand {
    private BenchmarkCommand() {}

    public static void runBenchmark(int numAssets, long latencyMs) throws IOException {
        StringBuilder imgs = new StringBuilder();
        for (int i = 0; i < numAssets; i++) {
            imgs.append("<img src=\"/img/").append(i).append(".png\">");
        }
        byte[] htmlBytes = ("<!DOCTYPE html><html><body>" + imgs + "</body></html>").getBytes(StandardCharsets.UTF_8);

        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService exec = Executors.newFixedThreadPool(16);
        srv.setExecutor(exec);
        srv.createContext("/", ex -> {
            try {
                try {
                    Thread.sleep(latencyMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                String path = ex.getRequestURI().getPath();
                byte[] body;
                String ctype;
                if ("/".equals(path)) {
                    body = htmlBytes;
                    ctype = "text/html; charset=utf-8";
                } else if (path.startsWith("/img/")) {
                    body = FixtureSiteServer.SAMPLE_PNG;
                    ctype = "image/png";
                } else {
                    ex.sendResponseHeaders(404, -1);
                    return;
                }
                ex.getResponseHeaders().set("Content-Type", ctype);
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            } finally {
                ex.close();
            }
        });

        srv.start();
        int port = srv.getAddress().getPort();
        try {
            System.out.printf(Locale.US,
                    "Điều kiện đo: 1 trang HTML + %d ảnh PNG, độ trễ giả lập %d ms/request, delay=0.0s, localhost%n",
                    numAssets, latencyMs);
            for (int conc : new int[]{1, 4}) {
                Path td = Files.createTempDirectory("webmirror-bench-");
                try {
                    CrawlConfig cfg = CrawlConfig.builder("http://127.0.0.1:" + port + "/", td)
                            .maxDepth(0)
                            .concurrency(conc)
                            .delaySeconds(0.0)
                            .respectRobots(false)
                            .build();
                    CrawlOutput out = new WebMirrorCrawler(cfg).run();
                    System.out.printf(Locale.US,
                            "  concurrency=%d: %.3fs (html=%d, assets=%d)%n",
                            conc, out.stats().elapsedSeconds,
                            out.stats().htmlDownloaded, out.stats().assetsDownloaded);
                } finally {
                    deleteRecursively(td);
                }
            }
        } finally {
            srv.stop(0);
            exec.shutdownNow();
        }
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {
        }
    }
}
