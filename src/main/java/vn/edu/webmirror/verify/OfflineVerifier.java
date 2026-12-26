package vn.edu.webmirror.verify;

import com.microsoft.playwright.*;
import vn.edu.webmirror.config.ServeConfig;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.model.VerifyModels.*;
import vn.edu.webmirror.net.UrlUtils;
import vn.edu.webmirror.parse.CssParserUtil;
import vn.edu.webmirror.parse.HtmlParserUtil;
import vn.edu.webmirror.parse.SrcsetParser;
import vn.edu.webmirror.server.MirrorHttpServer;
import vn.edu.webmirror.storage.FileStorage;
import vn.edu.webmirror.storage.PathMapper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

/**
 * Kiểm chứng bản sao ngoại tuyến 2 lớp:
 * - Lớp 1 (Static): Duyệt toàn bộ HTML và CSS, phân biệt tài nguyên thiếu, tài nguyên còn trỏ ra Internet,
 *   liên kết điều hướng cục bộ gãy và liên kết điều hướng ngoài phạm vi.
 * - Lớp 2 (Browser - Java Playwright): Mở bản sao trên HTTP server localhost cô lập origin,
 *   chặn mọi request ra ngoài origin cục bộ, ghi nhận lỗi HTTP/Console/Page.
 */
public final class OfflineVerifier {
    private OfflineVerifier() {}

    public record VerifyOutput(OfflineVerifyReport report, Path jsonPath, Path mdPath) {}

    public static VerifyOutput verifyMirrorOffline(
            Path outputDir,
            boolean runBrowser,
            int maxBrowserPages,
            int timeoutMs
    ) throws IOException {
        Path root = outputDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new NoSuchFileException("Thư mục bản sao không tồn tại: " + root);
        }

        StaticVerifyResult staticRes = runStaticVerification(root);
        BrowserVerifyResult browserRes;
        if (runBrowser) {
            browserRes = runBrowserVerification(root, maxBrowserPages, timeoutMs);
        } else {
            browserRes = new BrowserVerifyResult();
            browserRes.executed = false;
            browserRes.skippedReason = "Đã bỏ qua kiểm tra trình duyệt theo tùy chọn người dùng.";
            browserRes.totalHtmlPages = staticRes.htmlFilesScanned;
        }

        boolean hasStaticAssetProblems = !staticRes.missingLocalAssets.isEmpty()
                || !staticRes.externalAssetUrls.isEmpty();
        boolean hasBrowserProblems = browserRes.executed
                && (browserRes.totalBlockedExternal > 0 || browserRes.totalLocalHttpErrors > 0);
        boolean passed = !hasStaticAssetProblems && !hasBrowserProblems;

        String summaryMsg;
        if (passed && browserRes.executed && !browserRes.partialCheck) {
            summaryMsg = "ĐẠT kiểm chứng offline tài nguyên cho toàn bộ trang đã kiểm tra "
                    + "(không có tài nguyên hiển thị nào trỏ ra mạng ngoài hoặc thiếu tệp).";
        } else if (passed && browserRes.executed) {
            summaryMsg = "ĐẠT kiểm chứng tài nguyên trên " + browserRes.pagesCheckedCount + "/"
                    + browserRes.totalHtmlPages
                    + " trang đã kiểm tra bằng trình duyệt (chưa kiểm tra hết toàn bộ trang).";
        } else if (passed) {
            summaryMsg = "ĐẠT kiểm tra tĩnh (chưa chạy kiểm tra trình duyệt Playwright).";
        } else {
            summaryMsg = "CHƯA ĐẠT kiểm chứng offline hoàn chỉnh: "
                    + staticRes.missingLocalAssets.size() + " tệp cục bộ thiếu, "
                    + staticRes.externalAssetUrls.size() + " tài nguyên còn trỏ ra Internet"
                    + (browserRes.executed
                    ? ", " + browserRes.totalBlockedExternal + " request ngoài mạng bị chặn trên trình duyệt."
                    : ".");
        }

        OfflineVerifyReport report = new OfflineVerifyReport();
        report.generatedAt = Instant.now().toString();
        report.outputDir = root.toString();
        report.staticResult = staticRes;
        report.browser = browserRes;
        report.passedOfflineAssets = passed;
        report.summaryMessage = summaryMsg;

        Path jsonPath = root.resolve("offline_verify_report.json");
        Path mdPath = root.resolve("offline_verify_report.md");
        FileStorage.writeTextAtomic(jsonPath, JsonUtil.PRETTY_MAPPER.writeValueAsString(report));
        FileStorage.writeTextAtomic(mdPath, renderMarkdownReport(report));
        return new VerifyOutput(report, jsonPath, mdPath);
    }

    public static StaticVerifyResult runStaticVerification(Path outputDir) throws IOException {
        Path root = outputDir.toAbsolutePath().normalize();
        StaticVerifyResult res = new StaticVerifyResult();

        List<Path> htmlFiles;
        List<Path> cssFiles;
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> all = walk.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> root.relativize(p).toString()))
                    .toList();
            htmlFiles = all.stream().filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".html")).toList();
            cssFiles = all.stream().filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".css")).toList();
        }

        for (Path htmlFile : htmlFiles) {
            String srcRel = root.relativize(htmlFile).toString().replace('\\', '/');
            res.htmlFilesScanned++;
            String html = Files.readString(htmlFile, StandardCharsets.UTF_8);
            Document doc = Jsoup.parse(html);

            for (Element a : doc.select("a[href]")) {
                inspectRef(root, res, srcRel, a.attr("href"), "a[href]", true);
            }
            for (Element link : doc.select("link[href]")) {
                if (HtmlParserUtil.classifyLinkRel(link) != null) {
                    inspectRef(root, res, srcRel, link.attr("href"), "link[href]", false);
                }
            }
            for (Element script : doc.select("script[src]")) {
                inspectRef(root, res, srcRel, script.attr("src"), "script[src]", false);
            }
            for (Element img : doc.select("img")) {
                if (img.hasAttr("src") && !img.attr("src").isBlank()) {
                    inspectRef(root, res, srcRel, img.attr("src"), "img[src]", false);
                }
                if (img.hasAttr("srcset") && !img.attr("srcset").isBlank()) {
                    for (SrcsetParser.SrcsetCandidate cand : SrcsetParser.parseSrcset(img.attr("srcset"))) {
                        inspectRef(root, res, srcRel, cand.url(), "img[srcset]", false);
                    }
                }
            }
            for (Element srcTag : doc.select("source")) {
                if (srcTag.hasAttr("src") && !srcTag.attr("src").isBlank()) {
                    inspectRef(root, res, srcRel, srcTag.attr("src"), "source[src]", false);
                }
                if (srcTag.hasAttr("srcset") && !srcTag.attr("srcset").isBlank()) {
                    for (SrcsetParser.SrcsetCandidate cand : SrcsetParser.parseSrcset(srcTag.attr("srcset"))) {
                        inspectRef(root, res, srcRel, cand.url(), "source[srcset]", false);
                    }
                }
            }
            for (Element video : doc.select("video[poster]")) {
                inspectRef(root, res, srcRel, video.attr("poster"), "video[poster]", false);
            }
            for (Element styleTag : doc.select("style")) {
                String cssText = styleTag.data();
                if (cssText == null || cssText.isBlank()) cssText = styleTag.text();
                if (cssText != null && !cssText.isBlank()) {
                    for (CssParserUtil.CssReference ref : CssParserUtil.extractCssReferences(cssText, false)) {
                        inspectRef(root, res, srcRel, ref.url(), "style-tag", false);
                    }
                }
            }
            for (Element tag : doc.select("[style]")) {
                String inlineCss = tag.attr("style");
                if (inlineCss != null && !inlineCss.isBlank()) {
                    for (CssParserUtil.CssReference ref : CssParserUtil.extractCssReferences(inlineCss, true)) {
                        inspectRef(root, res, srcRel, ref.url(), "style-attr", false);
                    }
                }
            }
        }

        for (Path cssFile : cssFiles) {
            String srcRel = root.relativize(cssFile).toString().replace('\\', '/');
            res.cssFilesScanned++;
            String cssText = Files.readString(cssFile, StandardCharsets.UTF_8);
            for (CssParserUtil.CssReference ref : CssParserUtil.extractCssReferences(cssText, false)) {
                inspectRef(root, res, srcRel, ref.url(), "css:" + ref.kind(), false);
            }
        }

        return res;
    }

    private static boolean isSpecialNonHttp(String ref) {
        String low = ref.trim().toLowerCase(Locale.ROOT);
        return low.isEmpty()
                || low.startsWith("#")
                || low.startsWith("data:")
                || low.startsWith("blob:")
                || low.startsWith("mailto:")
                || low.startsWith("tel:")
                || low.startsWith("javascript:")
                || low.startsWith("about:");
    }

    private static void inspectRef(
            Path root,
            StaticVerifyResult res,
            String srcRel,
            String ref,
            String ctx,
            boolean isNav
    ) {
        if (ref == null) return;
        String raw = ref.trim();
        if (isSpecialNonHttp(raw)) return;

        String low = raw.toLowerCase(Locale.ROOT);
        if (low.startsWith("http://") || low.startsWith("https://")) {
            StaticIssue issue = new StaticIssue(srcRel, raw, ctx, isNav ? "external_nav" : "external_asset");
            if (isNav) res.externalNavigationLinks.add(issue);
            else res.externalAssetUrls.add(issue);
            return;
        }

        if (!checkLocalTarget(root, srcRel, raw)) {
            StaticIssue issue = new StaticIssue(srcRel, raw, ctx, isNav ? "broken_local_nav" : "missing_local_asset");
            if (isNav) res.brokenLocalNavLinks.add(issue);
            else res.missingLocalAssets.add(issue);
        }
    }

    private static boolean checkLocalTarget(Path root, String sourceRelPosix, String ref) {
        String pathOnly = ref;
        int hashIdx = pathOnly.indexOf('#');
        if (hashIdx >= 0) pathOnly = pathOnly.substring(0, hashIdx);
        int qIdx = pathOnly.indexOf('?');
        if (qIdx >= 0) pathOnly = pathOnly.substring(0, qIdx);
        if (pathOnly.isEmpty()) return true;

        String decoded = PathMapper.decodePercentSafe(pathOnly);
        Path target;
        if (decoded.startsWith("/")) {
            target = root.resolve(decoded.substring(1)).normalize();
        } else {
            Path srcPath = root.resolve(sourceRelPosix).normalize();
            Path baseDir = srcPath.getParent() != null ? srcPath.getParent() : root;
            target = baseDir.resolve(decoded).normalize();
        }

        if (!target.startsWith(root)) {
            return false;
        }
        if (Files.isRegularFile(target)) {
            return true;
        }
        return Files.isDirectory(target) && Files.isRegularFile(target.resolve("index.html"));
    }

    public static BrowserVerifyResult runBrowserVerification(
            Path outputDir,
            int maxPages,
            int timeoutMs
    ) {
        Path root = outputDir.toAbsolutePath().normalize();
        List<String> htmlFiles;
        try (Stream<Path> walk = Files.walk(root)) {
            htmlFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".html"))
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            BrowserVerifyResult bRes = new BrowserVerifyResult();
            bRes.skippedReason = "Không thể liệt kê trang HTML: " + e.getMessage();
            return bRes;
        }

        BrowserVerifyResult bRes = new BrowserVerifyResult();
        bRes.totalHtmlPages = htmlFiles.size();
        if (htmlFiles.isEmpty()) {
            bRes.skippedReason = "Không tìm thấy trang HTML nào trong thư mục bản sao.";
            return bRes;
        }

        List<String> orderedHtml = new ArrayList<>(htmlFiles.size());
        if (htmlFiles.contains("index.html")) {
            orderedHtml.add("index.html");
        }
        for (String f : htmlFiles) {
            if (!"index.html".equals(f)) {
                orderedHtml.add(f);
            }
        }

        List<String> toCheck = orderedHtml.subList(0, Math.min(orderedHtml.size(), maxPages));
        bRes.partialCheck = orderedHtml.size() > toCheck.size();

        try (MirrorHttpServer server = new MirrorHttpServer(new ServeConfig(root, "127.0.0.1", 0))) {
            server.start();
            String localOrigin = server.getOrigin();

            try (Playwright playwright = Playwright.create()) {
                Browser browser;
                try {
                    browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
                } catch (Exception launchEx) {
                    bRes.skippedReason = "Không thể khởi chạy Chromium của Playwright Java (" + launchEx.getMessage()
                            + "). Hãy cài trình duyệt bằng lệnh: .\\mvnw.cmd exec:java -e -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args=\"install chromium\"";
                    return bRes;
                }

                bRes.executed = true;
                try {
                    for (String relPath : toCheck) {
                        String pageUrl = localOrigin + "/" + relPath;
                        BrowserPageResult pageRes = new BrowserPageResult(relPath, pageUrl);
                        try (BrowserContext context = browser.newContext()) {
                            context.route("**/*", route -> {
                                String reqUrl = route.request().url();
                                if (reqUrl.startsWith("data:") || reqUrl.startsWith("blob:") || reqUrl.startsWith("about:")) {
                                    route.resume();
                                    return;
                                }
                                String reqOrigin = "";
                                try {
                                    reqOrigin = UrlUtils.extractOrigin(reqUrl);
                                } catch (Exception ignored) {
                                }
                                if (localOrigin.equals(reqOrigin)) {
                                    route.resume();
                                } else {
                                    pageRes.blockedExternalRequests.add(reqUrl);
                                    route.abort("blockedbyclient");
                                }
                            });

                            Page page = context.newPage();
                            page.onResponse(resp -> {
                                if (resp.url().startsWith(localOrigin) && resp.status() >= 400) {
                                    Map<String, Object> err = new LinkedHashMap<>();
                                    err.put("url", resp.url());
                                    err.put("status", resp.status());
                                    pageRes.localHttpErrors.add(err);
                                }
                            });
                            page.onRequestFailed(req -> {
                                if (!pageRes.blockedExternalRequests.contains(req.url())) {
                                    Map<String, Object> err = new LinkedHashMap<>();
                                    err.put("url", req.url());
                                    err.put("failure", req.failure() != null ? req.failure() : "failed");
                                    pageRes.failedRequests.add(err);
                                }
                            });
                            page.onConsoleMessage(msg -> {
                                if ("error".equals(msg.type())) {
                                    pageRes.consoleErrors.add(msg.text());
                                }
                            });
                            page.onPageError(err -> pageRes.pageErrors.add(err));

                            try {
                                Response resp = page.navigate(
                                        pageUrl,
                                        new Page.NavigateOptions().setTimeout(timeoutMs)
                                );
                                pageRes.httpStatus = resp != null ? resp.status() : null;
                            } catch (Exception navEx) {
                                pageRes.status = "error";
                                pageRes.error = navEx.getMessage();
                            }
                        }

                        bRes.pages.add(pageRes);
                        bRes.pagesCheckedCount++;
                        bRes.totalBlockedExternal += pageRes.blockedExternalRequests.size();
                        bRes.totalLocalHttpErrors += pageRes.localHttpErrors.size();
                        bRes.totalConsoleErrors += pageRes.consoleErrors.size() + pageRes.pageErrors.size();
                    }
                } finally {
                    browser.close();
                }
            } catch (Exception pwEx) {
                if (!bRes.executed) {
                    bRes.skippedReason = "Playwright Java chưa sẵn sàng (" + pwEx.getMessage() + ").";
                }
            }
        } catch (IOException e) {
            bRes.skippedReason = "Không thể khởi chạy server cục bộ kiểm chứng: " + e.getMessage();
        }

        return bRes;
    }

    public static String renderMarkdownReport(OfflineVerifyReport report) {
        StaticVerifyResult st = report.staticResult;
        BrowserVerifyResult br = report.browser;
        StringBuilder sb = new StringBuilder();
        sb.append("# Báo cáo Kiểm chứng Bản sao Ngoại tuyến (WebMirror)\n\n");
        sb.append("- **Thời điểm**: ").append(report.generatedAt).append('\n');
        sb.append("- **Thư mục bản sao**: `").append(report.outputDir).append("`\n");
        sb.append("- **Kết luận**: ").append(report.summaryMessage).append("\n\n");

        sb.append("## Lớp 1 — Kiểm tra tĩnh HTML/CSS\n");
        sb.append("- Trang HTML đã quét: **").append(st.htmlFilesScanned).append("**\n");
        sb.append("- Tệp CSS đã quét: **").append(st.cssFilesScanned).append("**\n");
        sb.append("- Tài nguyên cục bộ bị thiếu tệp: **").append(st.missingLocalAssets.size()).append("**\n");
        sb.append("- Tài nguyên hiển thị (CSS/JS/ảnh/font) còn trỏ ra Internet: **").append(st.externalAssetUrls.size()).append("**\n");
        sb.append("- Liên kết điều hướng cục bộ gãy: **").append(st.brokenLocalNavLinks.size()).append("**\n");
        sb.append("- Liên kết điều hướng ngoài phạm vi (`<a href>` ra ngoài, không tính lỗi tài nguyên): **")
                .append(st.externalNavigationLinks.size()).append("**\n\n");

        if (!st.externalAssetUrls.isEmpty()) {
            sb.append("### Danh sách tài nguyên hiển thị còn trỏ ra Internet\n");
            for (int i = 0; i < Math.min(30, st.externalAssetUrls.size()); i++) {
                StaticIssue item = st.externalAssetUrls.get(i);
                sb.append("- `").append(item.sourceFile).append("` (").append(item.tagOrContext)
                        .append(") -> `").append(item.reference).append("`\n");
            }
            sb.append('\n');
        }
        if (!st.missingLocalAssets.isEmpty()) {
            sb.append("### Danh sách tài nguyên cục bộ bị thiếu tệp\n");
            for (int i = 0; i < Math.min(30, st.missingLocalAssets.size()); i++) {
                StaticIssue item = st.missingLocalAssets.get(i);
                sb.append("- `").append(item.sourceFile).append("` (").append(item.tagOrContext)
                        .append(") -> `").append(item.reference).append("`\n");
            }
            sb.append('\n');
        }

        sb.append("## Lớp 2 — Kiểm tra bằng trình duyệt (Playwright Java, chặn mạng ngoài)\n");
        if (!br.executed) {
            sb.append("- **Chưa thực thi**: ").append(br.skippedReason).append('\n');
        } else {
            String coverage = br.partialCheck
                    ? br.pagesCheckedCount + "/" + br.totalHtmlPages + " trang (kiểm tra một phần)"
                    : br.pagesCheckedCount + "/" + br.totalHtmlPages + " trang";
            sb.append("- Phạm vi kiểm tra: **").append(coverage).append("**\n");
            sb.append("- Request ra ngoài origin cục bộ bị chặn: **").append(br.totalBlockedExternal).append("**\n");
            sb.append("- Lỗi HTTP cục bộ (>= 400): **").append(br.totalLocalHttpErrors).append("**\n");
            sb.append("- Lỗi Console / JavaScript: **").append(br.totalConsoleErrors).append("**\n");
            sb.append("- *Lưu ý*: ").append(br.disclaimer).append('\n');

            if (br.totalBlockedExternal > 0) {
                sb.append("\n### Mẫu các request ngoài mạng bị chặn trên trình duyệt\n");
                int shown = 0;
                for (BrowserPageResult p : br.pages) {
                    for (String blocked : p.blockedExternalRequests) {
                        sb.append("- `").append(p.localPath).append("` -> `").append(blocked).append("`\n");
                        if (++shown >= 20) break;
                    }
                    if (shown >= 20) break;
                }
            }
            if (br.totalLocalHttpErrors > 0) {
                sb.append("\n### Mẫu các lỗi HTTP cục bộ (>= 400)\n");
                int shown = 0;
                for (BrowserPageResult p : br.pages) {
                    for (Map<String, Object> err : p.localHttpErrors) {
                        sb.append("- `").append(p.localPath).append("` -> `")
                                .append(err.get("url")).append("` (HTTP ").append(err.get("status")).append(")\n");
                        if (++shown >= 20) break;
                    }
                    if (shown >= 20) break;
                }
            }
        }
        sb.append('\n');
        return sb.toString();
    }
}
