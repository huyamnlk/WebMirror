package vn.edu.webmirror.rewrite;

import com.helger.css.ECSSVersion;
import com.helger.css.decl.*;
import com.helger.css.decl.visit.CSSVisitor;
import com.helger.css.decl.visit.DefaultCSSUrlVisitor;
import com.helger.css.reader.CSSReader;
import com.helger.css.reader.CSSReaderDeclarationList;
import com.helger.css.writer.CSSWriter;
import com.helger.css.writer.CSSWriterSettings;
import vn.edu.webmirror.net.UrlUtils;
import vn.edu.webmirror.parse.CssParserUtil;
import vn.edu.webmirror.parse.SrcsetParser;
import org.jsoup.Jsoup;
import org.jsoup.nodes.DataNode;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Giai đoạn 2: Viết lại liên kết trong CSS (ph-css AST) và HTML (jsoup) dựa trên các tệp tải thành công.
 * - Chỉ trỏ local tới tệp đã tải thành công (urlToLocal).
 * - URL lỗi, bỏ qua hoặc ngoài phạm vi -> URL trực tuyến tuyệt đối hợp lệ.
 * - Giữ nguyên #fragment và descriptor trong srcset.
 * - Gỡ thẻ &lt;base href&gt; sau khi phân giải.
 * - Gỡ thuộc tính integrity (SRI) trên thẻ &lt;link&gt; trỏ tới CSS cục bộ đã sửa nội dung.
 * - Vô hiệu hóa &lt;meta http-equiv="Content-Security-Policy"&gt;.
 */
public final class LinkRewriter {
    private LinkRewriter() {}

    public record RewriteOutcome(String newRef, String targetLocalRelPath) {}

    public record HtmlRewriteResult(String html, List<String> notes) {}

    /**
     * Tính đường dẫn tương đối POSIX từ tệp nguồn tới tệp đích và percent-encode an toàn cho URL.
     */
    public static String computeRelativeLink(String fromRelPosix, String toRelPosix) {
        List<String> fromDirs = splitDirSegments(fromRelPosix);
        List<String> toParts = splitPathSegments(toRelPosix);

        int common = 0;
        int minLen = Math.min(fromDirs.size(), toParts.size() - 1);
        while (common < minLen && fromDirs.get(common).equals(toParts.get(common))) {
            common++;
        }

        List<String> relParts = new ArrayList<>();
        for (int i = common; i < fromDirs.size(); i++) {
            relParts.add("..");
        }
        for (int i = common; i < toParts.size(); i++) {
            relParts.add(toParts.get(i));
        }

        String rel = String.join("/", relParts);
        return quotePathSegmentSafe(rel);
    }

    private static List<String> splitDirSegments(String relPosix) {
        List<String> all = splitPathSegments(relPosix);
        if (all.size() <= 1) return List.of();
        return all.subList(0, all.size() - 1);
    }

    private static List<String> splitPathSegments(String relPosix) {
        List<String> out = new ArrayList<>();
        for (String p : relPosix.split("/")) {
            if (!p.isEmpty() && !".".equals(p)) {
                out.add(p);
            }
        }
        return out;
    }

    private static String quotePathSegmentSafe(String path) {
        byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 16);
        for (byte b : bytes) {
            int c = b & 0xFF;
            boolean safe = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '/' || c == '-' || c == '_' || c == '.' || c == '~';
            if (safe) {
                sb.append((char) c);
            } else {
                sb.append(String.format("%%%02X", c));
            }
        }
        return sb.toString();
    }

    public static RewriteOutcome rewriteUrlReference(
            String rawRef,
            String baseUrl,
            String currentRelPath,
            Map<String, String> urlToLocal
    ) {
        UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(rawRef, baseUrl);
        String kind = resolved.kind();
        if ("fragment_only".equals(kind) || "data".equals(kind) || "blob".equals(kind)
                || "ignored".equals(kind) || "invalid".equals(kind)) {
            return new RewriteOutcome(rawRef, null);
        }

        String norm = resolved.normalizedUrl();
        String targetLocal = norm != null ? urlToLocal.get(norm) : null;
        if (targetLocal != null) {
            String relLink = computeRelativeLink(currentRelPath, targetLocal);
            if (resolved.fragment() != null && !resolved.fragment().isEmpty()) {
                relLink = relLink + "#" + resolved.fragment();
            }
            return new RewriteOutcome(relLink, targetLocal);
        }

        return new RewriteOutcome(resolved.fullUrl() != null ? resolved.fullUrl() : rawRef, null);
    }

    public static String rewriteCssContent(
            String cssText,
            String cssBaseUrl,
            String currentRelPath,
            Map<String, String> urlToLocal,
            boolean isDeclarationList
    ) {
        if (cssText == null || cssText.isBlank()) {
            return cssText;
        }
        CSSWriterSettings writerSettings = new CSSWriterSettings(ECSSVersion.CSS30, false)
                .setRemoveUnnecessaryCode(false)
                .setQuoteURLs(true);

        if (isDeclarationList) {
            CSSDeclarationList declList = CSSReaderDeclarationList.readFromString(
                    cssText, CssParserUtil.createReaderSettings()
            );
            if (declList == null) {
                return cssText;
            }
            CSSVisitor.visitAllDeclarationUrls(declList, new DefaultCSSUrlVisitor() {
                @Override
                public void onUrlDeclaration(
                        ICSSTopLevelRule topLevelRule,
                        CSSDeclaration declaration,
                        CSSExpressionMemberTermURI uri
                ) {
                    String orig = uri.getURIString();
                    if (orig != null && !orig.isBlank()) {
                        String rewritten = rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal).newRef();
                        uri.setURIString(rewritten);
                    }
                }
            });
            return new CSSWriter(writerSettings).getCSSAsString(declList);
        }

        CascadingStyleSheet sheet = CSSReader.readFromStringReader(cssText, CssParserUtil.createReaderSettings());
        if (sheet == null) {
            return cssText;
        }
        CSSVisitor.visitCSSUrl(sheet, new DefaultCSSUrlVisitor() {
            @Override
            public void onImport(CSSImportRule importRule) {
                String orig = importRule.getLocationString();
                if (orig != null && !orig.isBlank()) {
                    String rewritten = rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal).newRef();
                    importRule.setLocationString(rewritten);
                }
            }

            @Override
            public void onUrlDeclaration(
                    ICSSTopLevelRule topLevelRule,
                    CSSDeclaration declaration,
                    CSSExpressionMemberTermURI uri
            ) {
                String orig = uri.getURIString();
                if (orig != null && !orig.isBlank()) {
                    String rewritten = rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal).newRef();
                    uri.setURIString(rewritten);
                }
            }
        });
        return new CSSWriter(writerSettings).getCSSAsString(sheet);
    }

    public static String rewriteSrcsetValue(
            String srcsetValue,
            String baseUrl,
            String currentRelPath,
            Map<String, String> urlToLocal
    ) {
        List<SrcsetParser.SrcsetCandidate> candidates = SrcsetParser.parseSrcset(srcsetValue);
        if (candidates.isEmpty()) {
            return srcsetValue;
        }
        List<String> rebuilt = new ArrayList<>(candidates.size());
        for (SrcsetParser.SrcsetCandidate cand : candidates) {
            String newUrl = rewriteUrlReference(cand.url(), baseUrl, currentRelPath, urlToLocal).newRef();
            if (cand.descriptor() != null && !cand.descriptor().isEmpty()) {
                rebuilt.add(newUrl + " " + cand.descriptor());
            } else {
                rebuilt.add(newUrl);
            }
        }
        return String.join(", ", rebuilt);
    }

    public static HtmlRewriteResult rewriteHtmlContent(
            String htmlText,
            String finalPageUrl,
            String currentRelPath,
            Map<String, String> urlToLocal,
            Set<String> modifiedCssRelPaths
    ) {
        Document doc = Jsoup.parse(htmlText);
        doc.outputSettings().prettyPrint(false);
        List<String> notes = new ArrayList<>();

        Elements baseTags = doc.select("base[href]");
        String baseHref = null;
        if (!baseTags.isEmpty()) {
            String rawBase = baseTags.first().attr("href").trim();
            if (!rawBase.isEmpty()) {
                baseHref = rawBase;
            }
        }
        String effectiveBase = UrlUtils.computeEffectiveBaseUrl(finalPageUrl, baseHref);

        // 1. a[href]
        for (Element tag : doc.select("a[href]")) {
            RewriteOutcome out = rewriteUrlReference(tag.attr("href"), effectiveBase, currentRelPath, urlToLocal);
            tag.attr("href", out.newRef());
        }

        // 2. link[href] + gỡ integrity (SRI) cho CSS cục bộ đã bị sửa
        for (Element tag : doc.select("link[href]")) {
            RewriteOutcome out = rewriteUrlReference(tag.attr("href"), effectiveBase, currentRelPath, urlToLocal);
            tag.attr("href", out.newRef());
            if (out.targetLocalRelPath() != null
                    && modifiedCssRelPaths.contains(out.targetLocalRelPath())
                    && tag.hasAttr("integrity")) {
                tag.removeAttr("integrity");
                notes.add("Đã gỡ thuộc tính integrity cho stylesheet cục bộ đã sửa: " + out.targetLocalRelPath());
            }
        }

        // 3. script[src]
        for (Element tag : doc.select("script[src]")) {
            RewriteOutcome out = rewriteUrlReference(tag.attr("src"), effectiveBase, currentRelPath, urlToLocal);
            tag.attr("src", out.newRef());
        }

        // 4. img[src], img[srcset]
        for (Element tag : doc.select("img")) {
            if (tag.hasAttr("src")) {
                RewriteOutcome out = rewriteUrlReference(tag.attr("src"), effectiveBase, currentRelPath, urlToLocal);
                tag.attr("src", out.newRef());
            }
            if (tag.hasAttr("srcset")) {
                tag.attr("srcset", rewriteSrcsetValue(tag.attr("srcset"), effectiveBase, currentRelPath, urlToLocal));
            }
        }

        // 5. source[src], source[srcset]
        for (Element tag : doc.select("source")) {
            if (tag.hasAttr("src")) {
                RewriteOutcome out = rewriteUrlReference(tag.attr("src"), effectiveBase, currentRelPath, urlToLocal);
                tag.attr("src", out.newRef());
            }
            if (tag.hasAttr("srcset")) {
                tag.attr("srcset", rewriteSrcsetValue(tag.attr("srcset"), effectiveBase, currentRelPath, urlToLocal));
            }
        }

        // 6. video[poster]
        for (Element tag : doc.select("video[poster]")) {
            RewriteOutcome out = rewriteUrlReference(tag.attr("poster"), effectiveBase, currentRelPath, urlToLocal);
            tag.attr("poster", out.newRef());
        }

        // 7. Thẻ <style>
        for (Element styleTag : doc.select("style")) {
            String cssText = styleTag.data();
            if (cssText == null || cssText.isBlank()) {
                cssText = styleTag.text();
            }
            if (cssText != null && !cssText.isBlank()) {
                String rewrittenCss = rewriteCssContent(cssText, effectiveBase, currentRelPath, urlToLocal, false);
                styleTag.empty();
                styleTag.appendChild(new DataNode(rewrittenCss));
            }
        }

        // 8. Thuộc tính style="..."
        for (Element tag : doc.select("[style]")) {
            String inlineCss = tag.attr("style");
            if (inlineCss != null && !inlineCss.isBlank()) {
                tag.attr("style", rewriteCssContent(inlineCss, effectiveBase, currentRelPath, urlToLocal, true));
            }
        }

        // 9. Gỡ thẻ <base href> sau khi đã phân giải toàn bộ liên kết
        for (Element btag : baseTags) {
            btag.remove();
            notes.add("Đã gỡ <base href='" + baseHref + "'> để không làm hỏng liên kết cục bộ.");
        }

        // 10. Vô hiệu hóa <meta http-equiv="Content-Security-Policy">
        for (Element meta : doc.select("meta[http-equiv]")) {
            if ("content-security-policy".equalsIgnoreCase(meta.attr("http-equiv").trim())) {
                meta.attr("data-webmirror-disabled-http-equiv", meta.attr("http-equiv"));
                meta.removeAttr("http-equiv");
                notes.add("Đã vô hiệu hóa <meta http-equiv='Content-Security-Policy'> để bản sao chạy trên localhost.");
            }
        }

        return new HtmlRewriteResult(doc.outerHtml(), notes);
    }
}
