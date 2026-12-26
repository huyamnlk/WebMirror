package vn.edu.webmirror.cli;

import vn.edu.webmirror.api.WebMirrorApiServer;
import vn.edu.webmirror.config.AppConfig;
import vn.edu.webmirror.config.CrawlConfig;
import vn.edu.webmirror.config.ServeConfig;
import vn.edu.webmirror.crawl.CrawlOutput;
import vn.edu.webmirror.crawl.StartUrlRedirectError;
import vn.edu.webmirror.crawl.WebMirrorCrawler;
import vn.edu.webmirror.server.FixtureSiteServer;
import vn.edu.webmirror.server.MirrorHttpServer;
import vn.edu.webmirror.storage.FileStorage;
import vn.edu.webmirror.storage.ManifestWriter;
import vn.edu.webmirror.ui.client.ApiClient;
import vn.edu.webmirror.ui.view.WebMirrorFrame;
import vn.edu.webmirror.verify.OfflineVerifier;

import javax.swing.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/**
 * Giao diện dòng lệnh (CLI) cho WebMirror Java.
 * Hỗ trợ đầy đủ các lệnh: gui, api, crawl, serve, verify, demo-server, benchmark.
 * Sử dụng AppConfig (application.properties) với thư mục mặc định var/data, var/mirrors, var/exports.
 */
public final class WebMirrorCli {
    private WebMirrorCli() {}

    public static int run(String[] args) {
        if (args == null || args.length == 0) {
            return runGui(new String[0]);
        }

        String cmd = args[0].toLowerCase(Locale.ROOT);
        String[] subArgs = Arrays.copyOfRange(args, 1, args.length);

        return switch (cmd) {
            case "crawl" -> runCrawl(subArgs);
            case "serve" -> runServe(subArgs);
            case "verify" -> runVerify(subArgs);
            case "api" -> runApi(subArgs);
            case "gui" -> runGui(subArgs);
            case "demo-server" -> runDemoServer(subArgs);
            case "benchmark" -> runBenchmark(subArgs);
            case "-h", "--help", "help" -> {
                printUsage();
                yield 0;
            }
            default -> {
                System.err.println("Lệnh không hợp lệ: " + cmd);
                printUsage();
                yield 2;
            }
        };
    }

    private static int runCrawl(String[] args) {
        if (args.length == 0 || hasFlag(args, "-h", "--help")) {
            System.out.println("Cú pháp: webmirror crawl <url> [-o|--output DIR] [--max-depth N] [--concurrency N]");
            System.out.println("         [--timeout SEC] [--retries N] [--delay SEC] [--max-pages N] [--max-size BYTES]");
            System.out.println("         [--allow-asset-host HOST|all] [--allow-all-assets] [--user-agent UA] [--ignore-robots] [--resume] [--retry-failed] [--zip]");
            return 0;
        }

        AppConfig appCfg = AppConfig.load();
        String url = null;
        Path output = appCfg.getMirrorsDir().resolve("cli_mirror");
        int maxDepth = CrawlConfig.DEFAULT_MAX_DEPTH;
        int concurrency = CrawlConfig.DEFAULT_CONCURRENCY;
        double timeout = CrawlConfig.DEFAULT_TIMEOUT_SECONDS;
        int retries = CrawlConfig.DEFAULT_RETRIES;
        double delay = CrawlConfig.DEFAULT_DELAY_SECONDS;
        int maxPages = CrawlConfig.DEFAULT_MAX_PAGES;
        long maxSize = CrawlConfig.DEFAULT_MAX_SIZE_BYTES;
        Set<String> allowHosts = new LinkedHashSet<>();
        String userAgent = CrawlConfig.DEFAULT_USER_AGENT;
        boolean respectRobots = true;
        boolean resume = false;
        boolean retryFailed = false;
        boolean zip = false;
        boolean verbose = false;

        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "-o", "--output" -> output = Path.of(nextValue(args, ++i, a));
                    case "--max-depth" -> maxDepth = Integer.parseInt(nextValue(args, ++i, a));
                    case "--concurrency" -> concurrency = Integer.parseInt(nextValue(args, ++i, a));
                    case "--timeout" -> timeout = Double.parseDouble(nextValue(args, ++i, a));
                    case "--retries" -> retries = Integer.parseInt(nextValue(args, ++i, a));
                    case "--delay" -> delay = Double.parseDouble(nextValue(args, ++i, a));
                    case "--max-pages" -> maxPages = Integer.parseInt(nextValue(args, ++i, a));
                    case "--max-size" -> maxSize = Long.parseLong(nextValue(args, ++i, a));
                    case "--allow-asset-host" -> {
                        for (String part : nextValue(args, ++i, a).split(",")) {
                            if (!part.isBlank()) {
                                String h = part.trim().toLowerCase(Locale.ROOT);
                                allowHosts.add("all".equals(h) ? "*" : h);
                            }
                        }
                    }
                    case "--allow-all-assets" -> allowHosts.add("*");
                    case "--user-agent" -> userAgent = nextValue(args, ++i, a);
                    case "--ignore-robots" -> respectRobots = false;
                    case "--resume" -> resume = true;
                    case "--retry-failed" -> retryFailed = true;
                    case "--zip" -> zip = true;
                    case "-v", "--verbose" -> verbose = true;
                    default -> {
                        if (a.startsWith("-")) {
                            throw new IllegalArgumentException("Tham số không hợp lệ: " + a);
                        }
                        if (url == null) url = a;
                        else throw new IllegalArgumentException("Tham số thừa: " + a);
                    }
                }
            }
            if (url == null) {
                throw new IllegalArgumentException("Thiếu tham số bắt buộc <url>");
            }

            CrawlConfig cfg = CrawlConfig.builder(url, output)
                    .maxDepth(maxDepth)
                    .concurrency(concurrency)
                    .timeoutSeconds(timeout)
                    .retries(retries)
                    .delaySeconds(delay)
                    .maxPages(maxPages)
                    .maxSizeBytes(maxSize)
                    .allowedAssetHosts(allowHosts)
                    .userAgent(userAgent)
                    .respectRobots(respectRobots)
                    .verbose(verbose)
                    .build();

            CrawlOutput result = new WebMirrorCrawler(cfg).run(resume, retryFailed);
            System.out.println(ManifestWriter.formatSummaryReport(
                    result.startUrl(), result.outputDir(), result.stats(), result.entries()
            ));
            System.out.println("Manifest chi tiết: " + result.manifestPath());

            if (zip && !result.stopped()) {
                Path zipOut = appCfg.getExportsDir().resolve(result.outputDir().getFileName() + ".zip");
                FileStorage.createMirrorZip(result.outputDir(), zipOut);
                System.out.println("Đã đóng gói ZIP ngoại tuyến: " + zipOut);
            }
            return 0;
        } catch (StartUrlRedirectError exc) {
            System.err.println("\n[LỖI PHẠM VI] " + exc.getMessage());
            return 2;
        } catch (IllegalArgumentException exc) {
            System.err.println("\n[LỖI CẤU HÌNH] " + exc.getMessage());
            return 2;
        } catch (Exception exc) {
            System.err.println("\n[LỖI] " + exc.getMessage());
            return 1;
        }
    }

    private static int runServe(String[] args) {
        if (args.length == 0 || hasFlag(args, "-h", "--help")) {
            System.out.println("Cú pháp: webmirror serve <directory> [--host 127.0.0.1] [--port 8000]");
            return 0;
        }
        Path dir = null;
        String host = "127.0.0.1";
        int port = 8000;
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--host" -> host = nextValue(args, ++i, a);
                    case "--port" -> port = Integer.parseInt(nextValue(args, ++i, a));
                    case "-v", "--verbose" -> {}
                    default -> {
                        if (a.startsWith("-")) throw new IllegalArgumentException("Tham số không hợp lệ: " + a);
                        dir = Path.of(a);
                    }
                }
            }
            if (dir == null) throw new IllegalArgumentException("Thiếu đường dẫn thư mục bản sao");

            try (MirrorHttpServer srv = new MirrorHttpServer(new ServeConfig(dir, host, port))) {
                srv.start();
                System.out.println("WebMirror đang phục vụ '" + dir.toAbsolutePath().normalize() + "' tại " + srv.getBaseUrl());
                System.out.println("Nhấn Ctrl+C để dừng server.");
                blockUntilShutdown();
            }
            return 0;
        } catch (Exception exc) {
            System.err.println("[LỖI] " + exc.getMessage());
            return 2;
        }
    }

    private static int runVerify(String[] args) {
        if (args.length == 0 || hasFlag(args, "-h", "--help")) {
            System.out.println("Cú pháp: webmirror verify <directory> [--no-browser] [--max-pages 15]");
            return 0;
        }
        Path dir = null;
        boolean runBrowser = true;
        int maxPages = 15;
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--no-browser" -> runBrowser = false;
                    case "--max-pages" -> maxPages = Integer.parseInt(nextValue(args, ++i, a));
                    case "-v", "--verbose" -> {}
                    default -> {
                        if (a.startsWith("-")) throw new IllegalArgumentException("Tham số không hợp lệ: " + a);
                        dir = Path.of(a);
                    }
                }
            }
            if (dir == null) throw new IllegalArgumentException("Thiếu đường dẫn thư mục bản sao");

            OfflineVerifier.VerifyOutput out = OfflineVerifier.verifyMirrorOffline(dir, runBrowser, maxPages, 10000);
            System.out.println(out.report().summaryMessage);
            System.out.println("Báo cáo JSON     : " + out.jsonPath());
            System.out.println("Báo cáo Markdown : " + out.mdPath());
            return out.report().passedOfflineAssets ? 0 : 1;
        } catch (Exception exc) {
            System.err.println("[LỖI] " + exc.getMessage());
            return 2;
        }
    }

    private static int runApi(String[] args) {
        AppConfig appCfg = AppConfig.load();
        String host = appCfg.getApiHost();
        int port = appCfg.getApiPort();
        Path dataDir = appCfg.getDataDir();
        Path mirrorsDir = appCfg.getMirrorsDir();
        Path exportsDir = appCfg.getExportsDir();
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--host" -> host = nextValue(args, ++i, a);
                    case "--port" -> port = Integer.parseInt(nextValue(args, ++i, a));
                    case "--data-dir" -> dataDir = Path.of(nextValue(args, ++i, a));
                    case "--mirrors-dir" -> mirrorsDir = Path.of(nextValue(args, ++i, a));
                    case "--exports-dir" -> exportsDir = Path.of(nextValue(args, ++i, a));
                    case "-h", "--help" -> {
                        System.out.println("Cú pháp: webmirror api [--host 127.0.0.1] [--port 8000] [--data-dir var/data] [--mirrors-dir var/mirrors] [--exports-dir var/exports]");
                        return 0;
                    }
                    default -> throw new IllegalArgumentException("Tham số không hợp lệ: " + a);
                }
            }
            try (WebMirrorApiServer api = new WebMirrorApiServer(host, port, dataDir, mirrorsDir, exportsDir)) {
                api.start();
                System.out.println("WebMirror API Server đang chạy tại " + api.getBaseUrl());
                if ("0.0.0.0".equals(host) || "::".equals(host)) {
                    List<String> lanIps = discoverLanIpv4Addresses();
                    if (!lanIps.isEmpty()) {
                        System.out.println("Địa chỉ kết nối từ máy Client khác trong mạng LAN:");
                        for (String ip : lanIps) {
                            System.out.println("  -> http://" + ip + ":" + api.getPort());
                        }
                        System.out.println("Lệnh mở GUI trên Máy Client (Máy B):");
                        System.out.println("  .\\scripts\\run-client-lan.ps1 " + lanIps.get(0));
                        System.out.println("  (hoặc nếu chỉ copy tệp JAR: java -jar webmirror-2.0.0.jar gui --api-url http://"
                                + lanIps.get(0) + ":" + api.getPort() + ")");
                    }
                }
                System.out.println("Dữ liệu SQLite  : " + dataDir.toAbsolutePath().normalize());
                System.out.println("Thư mục bản sao : " + mirrorsDir.toAbsolutePath().normalize());
                System.out.println("Thư mục ZIP     : " + exportsDir.toAbsolutePath().normalize());
                System.out.println("Nhấn Ctrl+C để dừng server.");
                blockUntilShutdown();
            }
            return 0;
        } catch (Exception exc) {
            System.err.println("[LỖI] " + exc.getMessage());
            return 2;
        }
    }

    private static int runGui(String[] args) {
        AppConfig appCfg = AppConfig.load();
        String apiUrl = appCfg.getApiBaseUrl();
        boolean noAutoServer = false;
        Path dataDir = appCfg.getDataDir();
        Path mirrorsDir = appCfg.getMirrorsDir();
        Path exportsDir = appCfg.getExportsDir();
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--api-url" -> {
                        apiUrl = nextValue(args, ++i, a);
                        noAutoServer = true;
                    }
                    case "--no-auto-server" -> noAutoServer = true;
                    case "--data-dir" -> dataDir = Path.of(nextValue(args, ++i, a));
                    case "--mirrors-dir" -> mirrorsDir = Path.of(nextValue(args, ++i, a));
                    case "--exports-dir" -> exportsDir = Path.of(nextValue(args, ++i, a));
                    case "-h", "--help" -> {
                        System.out.println("Cú pháp: webmirror gui [--api-url http://127.0.0.1:8000] [--no-auto-server] [--data-dir var/data] [--mirrors-dir var/mirrors]");
                        return 0;
                    }
                    default -> throw new IllegalArgumentException("Tham số không hợp lệ: " + a);
                }
            }

            WebMirrorApiServer ownedServer = null;
            if (!noAutoServer) {
                try (ApiClient probe = new ApiClient(apiUrl)) {
                    if (!probe.isHealthy()) {
                        ownedServer = new WebMirrorApiServer(
                                appCfg.getApiHost(), appCfg.getApiPort(), dataDir, mirrorsDir, exportsDir
                        );
                        ownedServer.start();
                        apiUrl = ownedServer.getBaseUrl();
                    }
                }
            }

            final String finalApiUrl = apiUrl;
            final WebMirrorApiServer finalOwnedServer = ownedServer;

            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {
            }

            CountDownLatch closedLatch = new CountDownLatch(1);
            SwingUtilities.invokeLater(() -> {
                WebMirrorFrame frame = new WebMirrorFrame(finalApiUrl, finalOwnedServer);
                frame.addWindowListener(new java.awt.event.WindowAdapter() {
                    @Override
                    public void windowClosed(java.awt.event.WindowEvent e) {
                        closedLatch.countDown();
                    }
                });
                frame.setVisible(true);
            });
            closedLatch.await();
            return 0;
        } catch (Exception exc) {
            System.err.println("[LỖI GUI] " + exc.getMessage());
            return 2;
        }
    }

    private static int runDemoServer(String[] args) {
        AppConfig appCfg = AppConfig.load();
        String host = appCfg.getDemoHost();
        int port = appCfg.getDemoPort();
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--host" -> host = nextValue(args, ++i, a);
                    case "--port" -> port = Integer.parseInt(nextValue(args, ++i, a));
                    case "-h", "--help" -> {
                        System.out.println("Cú pháp: webmirror demo-server [--host 127.0.0.1] [--port 9000]");
                        return 0;
                    }
                    default -> throw new IllegalArgumentException("Tham số không hợp lệ: " + a);
                }
            }
            try (FixtureSiteServer fixture = new FixtureSiteServer(host, port)) {
                fixture.start();
                System.out.println("Fixture demo server đang chạy tại " + fixture.getBaseUrl() + "/");
                System.out.println("Nhấn Ctrl+C để dừng.");
                blockUntilShutdown();
            }
            return 0;
        } catch (Exception exc) {
            System.err.println("[LỖI] " + exc.getMessage());
            return 2;
        }
    }

    private static int runBenchmark(String[] args) {
        int assets = 16;
        long latencyMs = 50;
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--assets" -> assets = Integer.parseInt(nextValue(args, ++i, a));
                    case "--latency-ms" -> latencyMs = Long.parseLong(nextValue(args, ++i, a));
                    default -> {}
                }
            }
            BenchmarkCommand.runBenchmark(assets, latencyMs);
            return 0;
        } catch (Exception exc) {
            System.err.println("[LỖI] " + exc.getMessage());
            return 1;
        }
    }

    private static List<String> discoverLanIpv4Addresses() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<java.net.NetworkInterface> ifaces = java.net.NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                java.net.NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String display = ni.getDisplayName() != null ? ni.getDisplayName().toLowerCase(Locale.ROOT) : "";
                if (display.contains("vethernet") || display.contains("wsl") || display.contains("vmware")
                        || display.contains("virtualbox") || display.contains("loopback")) {
                    continue;
                }
                Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress addr = addrs.nextElement();
                    if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress() && addr.isSiteLocalAddress()) {
                        ips.add(addr.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return ips;
    }

    private static void blockUntilShutdown() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(latch::countDown));
        latch.await();
    }

    private static String nextValue(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Thiếu giá trị cho tham số " + flag);
        }
        return args[idx];
    }

    private static boolean hasFlag(String[] args, String... flags) {
        for (String a : args) {
            for (String f : flags) {
                if (f.equals(a)) return true;
            }
        }
        return false;
    }

    private static void printUsage() {
        System.out.println("""
                WebMirror 2.0 (Java 21) — Hệ thống thu thập & lưu trữ website tĩnh phục vụ truy cập ngoại tuyến
                
                Các lệnh hỗ trợ:
                  gui         Mở giao diện desktop Java Swing (mặc định tự chạy API server 127.0.0.1:8000 nếu chưa có)
                  api         Chạy WebMirror REST API + SSE Server độc lập (mặc định 127.0.0.1:8000)
                  crawl       Thu thập website tĩnh từ dòng lệnh (BFS đồng thời, SQLite checkpoint, rewrite 2 giai đoạn)
                  serve       Chạy HTTP server cục bộ duyệt thư mục bản sao ngoại tuyến
                  verify      Kiểm chứng bản sao offline 2 lớp (Tĩnh HTML/CSS + Playwright Java)
                  demo-server Chạy website nguồn fixture cục bộ để demo (mặc định 127.0.0.1:9000)
                  benchmark   Đo so sánh tải tuần tự (concurrency=1) với tải đồng thời (concurrency=4)
                
                Ví dụ:
                  java -jar target/webmirror-2.0.0.jar gui
                  java -jar target/webmirror-2.0.0.jar api --port 8000
                  java -jar target/webmirror-2.0.0.jar demo-server --port 9000
                  java -jar target/webmirror-2.0.0.jar crawl http://127.0.0.1:9000 -o ./var/mirrors/demo_mirror --max-depth 2 --delay 0
                  java -jar target/webmirror-2.0.0.jar verify ./var/mirrors/demo_mirror --no-browser
                  java -jar target/webmirror-2.0.0.jar serve ./var/mirrors/demo_mirror --port 8080
                """);
    }
}
