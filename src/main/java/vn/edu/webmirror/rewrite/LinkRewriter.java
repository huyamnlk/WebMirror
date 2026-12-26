package vn.edu.webmirror.rewrite;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.helger.css.ECSSVersion;
import com.helger.css.decl.*;
import com.helger.css.decl.visit.CSSVisitor;
import com.helger.css.decl.visit.DefaultCSSUrlVisitor;
import com.helger.css.reader.CSSReader;
import com.helger.css.reader.CSSReaderDeclarationList;
import com.helger.css.writer.CSSWriter;
import com.helger.css.writer.CSSWriterSettings;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.net.UrlUtils;
import vn.edu.webmirror.parse.CssParserUtil;
import vn.edu.webmirror.parse.HtmlParserUtil;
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
 * - Tài nguyên ngoài phạm vi bị bỏ qua (skipped) -> giữ URL trực tuyến tuyệt đối để kiểm chứng phát hiện đúng.
 * - Tài nguyên trong phạm vi nhưng máy chủ nguồn lỗi (failed: HTTP 404/ConnectException) -> trung hòa an toàn
 *   bằng data URI / thuộc tính đánh dấu để không rò rỉ request ra Internet khi duyệt ngoại tuyến.
 * - Khôi phục ảnh lazy-load từ dữ liệu SSR JSON (__NEXT_DATA__), đóng băng các gói JS Hydration/Tracker gây
 *   ghi đè DOM cục bộ và tiêm lớp bảo vệ runtime ngoại tuyến (Offline Runtime Guard).
 * - Giữ nguyên #fragment và descriptor trong srcset, gỡ &lt;base href&gt;, gỡ integrity (SRI) cho CSS đã sửa,
 *   và vô hiệu hóa &lt;meta http-equiv="Content-Security-Policy"&gt;.
 */
public final class LinkRewriter {
    public static final String TRANSPARENT_GIF_DATA_URI =
            "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7";
    public static final String EMPTY_CSS_DATA_URI = "data:text/css,";
    public static final String INACTIVE_SCRIPT_TYPE = "application/x-webmirror-inactive";

    private static final Set<String> EXTERNAL_HINT_LINK_RELS = Set.of(
            "dns-prefetch", "preconnect", "prefetch", "prerender"
    );

    private static final List<String> THIRD_PARTY_TRACKER_HOST_SUFFIXES = List.of(
            "googletagmanager.com",
            "google-analytics.com",
            "googlesyndication.com",
            "googletagservices.com",
            "doubleclick.net",
            "connect.facebook.net",
            "sp.zalo.me",
            "za.zdn.vn",
            "zaloapp.com",
            "stc-sp.zadn.vn",
            "adtima-static.zascdn.me",
            "adtima-static.zadn.vn",
            "adtima-media.zascdn.me",
            "adtima-media.zadn.vn",
            "adtimaserver.vn",
            "hotjar.com",
            "clarity.ms"
    );

    private static final String OFFLINE_RUNTIME_GUARD_JS = """
            (function(){
              if (typeof window === 'undefined' || !window.location) return;
              var loc = window.location;
              if (loc.protocol !== 'http:' && loc.protocol !== 'https:') return;
              var localOrigin = loc.origin;
              var BLANK_IMG = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';
              function isExt(u) {
                if (!u || typeof u !== 'string') return false;
                var s = u.trim();
                if (!s || s.indexOf('data:') === 0 || s.indexOf('blob:') === 0 || s.indexOf('about:') === 0 || s.indexOf('javascript:') === 0 || s.indexOf('#') === 0) return false;
                try {
                  var parsed = new URL(s, document.baseURI || loc.href);
                  return (parsed.protocol === 'http:' || parsed.protocol === 'https:') && parsed.origin !== localOrigin;
                } catch (e) { return false; }
              }
              if (typeof navigator !== 'undefined' && typeof navigator.sendBeacon === 'function') {
                var origBeacon = navigator.sendBeacon.bind(navigator);
                navigator.sendBeacon = function(url, data) {
                  if (isExt(url)) return true;
                  return origBeacon(url, data);
                };
              }
              if (typeof window.fetch === 'function') {
                var origFetch = window.fetch.bind(window);
                window.fetch = function(input, init) {
                  var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                  if (isExt(url)) {
                    return Promise.resolve(new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } }));
                  }
                  return origFetch(input, init);
                };
              }
              if (typeof XMLHttpRequest !== 'undefined') {
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                  this.__wmExt = isExt(typeof url === 'string' ? url : (url ? String(url) : ''));
                  if (this.__wmExt) {
                    return origOpen.call(this, 'GET', 'data:application/json,%7B%7D', true);
                  }
                  return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function(body) {
                  if (this.__wmExt) return origSend.call(this, null);
                  return origSend.apply(this, arguments);
                };
              }
              function sanitizeNode(node) {
                if (!node || node.nodeType !== 1) return;
                var tag = node.tagName ? node.tagName.toUpperCase() : '';
                if (tag === 'SCRIPT') {
                  var s = node.getAttribute('src') || node.src;
                  if (isExt(s)) {
                    node.setAttribute('data-webmirror-blocked-src', s);
                    node.removeAttribute('src');
                    node.type = 'application/x-webmirror-inactive';
                  }
                } else if (tag === 'IMG') {
                  var im = node.getAttribute('src') || node.src;
                  if (isExt(im)) {
                    node.setAttribute('data-webmirror-blocked-src', im);
                    node.src = BLANK_IMG;
                  }
                } else if (tag === 'IFRAME') {
                  var fr = node.getAttribute('src') || node.src;
                  if (isExt(fr)) {
                    node.setAttribute('data-webmirror-blocked-src', fr);
                    node.src = 'about:blank';
                  }
                } else if (tag === 'LINK') {
                  var hr = node.getAttribute('href') || node.href;
                  var rel = (node.getAttribute('rel') || '').toLowerCase();
                  if (isExt(hr) && (rel.indexOf('stylesheet') !== -1 || rel.indexOf('preload') !== -1 || rel.indexOf('prefetch') !== -1 || rel.indexOf('preconnect') !== -1 || rel.indexOf('icon') !== -1)) {
                    node.setAttribute('data-webmirror-blocked-href', hr);
                    node.removeAttribute('href');
                  }
                }
                if (node.querySelectorAll) {
                  var kids = node.querySelectorAll('script[src],img[src],iframe[src],link[href]');
                  for (var i = 0; i < kids.length; i++) sanitizeNode(kids[i]);
                }
              }
              var origAppend = Node.prototype.appendChild;
              Node.prototype.appendChild = function(child) { sanitizeNode(child); return origAppend.call(this, child); };
              var origInsert = Node.prototype.insertBefore;
              Node.prototype.insertBefore = function(child, ref) { sanitizeNode(child); return origInsert.call(this, child, ref); };
              var origReplace = Node.prototype.replaceChild;
              Node.prototype.replaceChild = function(child, old) { sanitizeNode(child); return origReplace.call(this, child, old); };
              if (typeof window.Image === 'function') {
                var OrigImage = window.Image;
                window.Image = function(w, h) {
                  var img = (arguments.length === 0) ? new OrigImage() : (arguments.length === 1 ? new OrigImage(w) : new OrigImage(w, h));
                  try {
                    var desc = Object.getOwnPropertyDescriptor(HTMLImageElement.prototype, 'src');
                    if (desc && desc.set) {
                      Object.defineProperty(img, 'src', {
                        get: function() { return desc.get.call(img); },
                        set: function(v) { desc.set.call(img, isExt(v) ? BLANK_IMG : v); },
                        configurable: true
                      });
                    }
                  } catch (e) {}
                  return img;
                };
                window.Image.prototype = OrigImage.prototype;
              }
            })();""";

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

    private static boolean isFailedAssetUrl(
            String rawRef,
            String baseUrl,
            Map<String, String> urlToLocal,
            Set<String> failedAssetUrls
    ) {
        if (failedAssetUrls == null || failedAssetUrls.isEmpty() || rawRef == null || rawRef.isBlank()) {
            return false;
        }
        UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(rawRef, baseUrl);
        if (!"http".equals(resolved.kind()) || resolved.normalizedUrl() == null) {
            return false;
        }
        String norm = resolved.normalizedUrl();
        return !urlToLocal.containsKey(norm) && failedAssetUrls.contains(norm);
    }

    public static String rewriteCssContent(
            String cssText,
            String cssBaseUrl,
            String currentRelPath,
            Map<String, String> urlToLocal,
            boolean isDeclarationList
    ) {
        return rewriteCssContent(cssText, cssBaseUrl, currentRelPath, urlToLocal, Set.of(), isDeclarationList);
    }

    public static String rewriteCssContent(
            String cssText,
            String cssBaseUrl,
            String currentRelPath,
            Map<String, String> urlToLocal,
            Set<String> failedAssetUrls,
            boolean isDeclarationList
    ) {
        if (cssText == null || cssText.isBlank()) {
            return cssText;
        }
        Set<String> safeFailed = failedAssetUrls != null ? failedAssetUrls : Set.of();
        CSSWriterSettings writerSettings = new CSSWriterSettings(ECSSVersion.CSS30, false)
                .setRemoveUnnecessaryCode(false)
                .setQuoteURLs(true);

        if (isDeclarationList) {
            CSSDeclarationList declList = CSSReaderDeclarationList.readFromString(
                    cssText, CssParserUtil.createReaderSettings()
            );
            if (declList == null) {
                return rewriteCssWithRegexFallback(cssText, cssBaseUrl, currentRelPath, urlToLocal, safeFailed, true);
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
                        if (isFailedAssetUrl(orig, cssBaseUrl, urlToLocal, safeFailed)) {
                            uri.setURIString(TRANSPARENT_GIF_DATA_URI);
                        } else {
                            String rewritten = rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal).newRef();
                            uri.setURIString(rewritten);
                        }
                    }
                }
            });
            return new CSSWriter(writerSettings).getCSSAsString(declList);
        }

        CascadingStyleSheet sheet = CSSReader.readFromStringReader(cssText, CssParserUtil.createReaderSettings());
        if (sheet == null) {
            return rewriteCssWithRegexFallback(cssText, cssBaseUrl, currentRelPath, urlToLocal, safeFailed, false);
        }
        Map<CSSFontFaceRule, List<CSSExpressionMemberTermURI>> failedFontUris = new IdentityHashMap<>();
        Map<CSSFontFaceRule, String> validFontSample = new IdentityHashMap<>();

        CSSVisitor.visitCSSUrl(sheet, new DefaultCSSUrlVisitor() {
            @Override
            public void onImport(CSSImportRule importRule) {
                String orig = importRule.getLocationString();
                if (orig != null && !orig.isBlank()) {
                    if (isFailedAssetUrl(orig, cssBaseUrl, urlToLocal, safeFailed)) {
                        importRule.setLocationString(EMPTY_CSS_DATA_URI);
                    } else {
                        String rewritten = rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal).newRef();
                        importRule.setLocationString(rewritten);
                    }
                }
            }

            @Override
            public void onUrlDeclaration(
                    ICSSTopLevelRule topLevelRule,
                    CSSDeclaration declaration,
                    CSSExpressionMemberTermURI uri
            ) {
                String orig = uri.getURIString();
                if (orig == null || orig.isBlank()) {
                    return;
                }
                if (topLevelRule instanceof CSSFontFaceRule fontFaceRule) {
                    if (isFailedAssetUrl(orig, cssBaseUrl, urlToLocal, safeFailed)) {
                        failedFontUris.computeIfAbsent(fontFaceRule, k -> new ArrayList<>()).add(uri);
                    } else {
                        RewriteOutcome out = rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal);
                        uri.setURIString(out.newRef());
                        if (out.targetLocalRelPath() != null) {
                            validFontSample.putIfAbsent(fontFaceRule, out.newRef());
                        }
                    }
                    return;
                }
                if (isFailedAssetUrl(orig, cssBaseUrl, urlToLocal, safeFailed)) {
                    uri.setURIString(TRANSPARENT_GIF_DATA_URI);
                } else {
                    String rewritten = rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal).newRef();
                    uri.setURIString(rewritten);
                }
            }
        });

        for (Map.Entry<CSSFontFaceRule, List<CSSExpressionMemberTermURI>> entry : failedFontUris.entrySet()) {
            CSSFontFaceRule ff = entry.getKey();
            String validLocal = validFontSample.get(ff);
            if (validLocal != null) {
                for (CSSExpressionMemberTermURI badUri : entry.getValue()) {
                    badUri.setURIString(validLocal);
                }
            } else {
                sheet.removeRule(ff);
            }
        }

        return new CSSWriter(writerSettings).getCSSAsString(sheet);
    }

    private static String rewriteCssWithRegexFallback(
            String cssText,
            String cssBaseUrl,
            String currentRelPath,
            Map<String, String> urlToLocal,
            Set<String> safeFailed,
            boolean isDeclarationList
    ) {
        String working = cssText;
        if (!isDeclarationList) {
            java.util.regex.Matcher imp = CssParserUtil.CSS_IMPORT_PATTERN.matcher(working);
            StringBuilder impOut = new StringBuilder();
            while (imp.find()) {
                String orig = imp.group(1) != null ? imp.group(1) : (imp.group(2) != null ? imp.group(2) : imp.group(3));
                if (orig == null || orig.isBlank()) {
                    imp.appendReplacement(impOut, java.util.regex.Matcher.quoteReplacement(imp.group(0)));
                    continue;
                }
                String target = isFailedAssetUrl(orig, cssBaseUrl, urlToLocal, safeFailed)
                        ? EMPTY_CSS_DATA_URI
                        : rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal).newRef();
                imp.appendReplacement(impOut, java.util.regex.Matcher.quoteReplacement("@import url(\"" + target + "\")"));
            }
            imp.appendTail(impOut);
            working = impOut.toString();
        }
        java.util.regex.Matcher urlM = CssParserUtil.CSS_URL_PATTERN.matcher(working);
        StringBuilder urlOut = new StringBuilder();
        while (urlM.find()) {
            String orig = urlM.group(1) != null ? urlM.group(1) : (urlM.group(2) != null ? urlM.group(2) : urlM.group(3));
            if (orig == null || orig.isBlank()) {
                urlM.appendReplacement(urlOut, java.util.regex.Matcher.quoteReplacement(urlM.group(0)));
                continue;
            }
            String target = isFailedAssetUrl(orig, cssBaseUrl, urlToLocal, safeFailed)
                    ? TRANSPARENT_GIF_DATA_URI
                    : rewriteUrlReference(orig, cssBaseUrl, currentRelPath, urlToLocal).newRef();
            urlM.appendReplacement(urlOut, java.util.regex.Matcher.quoteReplacement("url(\"" + target + "\")"));
        }
        urlM.appendTail(urlOut);
        return urlOut.toString();
    }

    public static String rewriteSrcsetValue(
            String srcsetValue,
            String baseUrl,
            String currentRelPath,
            Map<String, String> urlToLocal
    ) {
        return rewriteSrcsetValue(srcsetValue, baseUrl, currentRelPath, urlToLocal, Set.of(), true);
    }

    public static String rewriteSrcsetValue(
            String srcsetValue,
            String baseUrl,
            String currentRelPath,
            Map<String, String> urlToLocal,
            Set<String> failedAssetUrls,
            boolean fallbackToBlankGif
    ) {
        List<SrcsetParser.SrcsetCandidate> candidates = SrcsetParser.parseSrcset(srcsetValue);
        if (candidates.isEmpty()) {
            return srcsetValue;
        }
        Set<String> safeFailed = failedAssetUrls != null ? failedAssetUrls : Set.of();
        List<String> rebuilt = new ArrayList<>(candidates.size());
        boolean sawFailed = false;
        for (SrcsetParser.SrcsetCandidate cand : candidates) {
            if (isFailedAssetUrl(cand.url(), baseUrl, urlToLocal, safeFailed)) {
                sawFailed = true;
                continue;
            }
            String newUrl = rewriteUrlReference(cand.url(), baseUrl, currentRelPath, urlToLocal).newRef();
            if (cand.descriptor() != null && !cand.descriptor().isEmpty()) {
                rebuilt.add(newUrl + " " + cand.descriptor());
            } else {
                rebuilt.add(newUrl);
            }
        }
        if (rebuilt.isEmpty() && sawFailed) {
            return fallbackToBlankGif ? TRANSPARENT_GIF_DATA_URI : "";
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
        return rewriteHtmlContent(htmlText, finalPageUrl, currentRelPath, urlToLocal, modifiedCssRelPaths, Set.of());
    }

    public static HtmlRewriteResult rewriteHtmlContent(
            String htmlText,
            String finalPageUrl,
            String currentRelPath,
            Map<String, String> urlToLocal,
            Set<String> modifiedCssRelPaths,
            Set<String> failedAssetUrls
    ) {
        Document doc = Jsoup.parse(htmlText);
        doc.outputSettings().prettyPrint(false);
        List<String> notes = new ArrayList<>();
        Set<String> safeFailed = failedAssetUrls != null ? failedAssetUrls : Set.of();
        Set<String> safeModifiedCss = modifiedCssRelPaths != null ? modifiedCssRelPaths : Set.of();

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

        // 2. link[href] + gỡ integrity (SRI) cho CSS cục bộ đã bị sửa + vô hiệu hóa dns-prefetch/preconnect ngoài
        for (Element tag : doc.select("link[href]")) {
            String rawHref = tag.attr("href");
            if (hasExternalHintRel(tag)) {
                RewriteOutcome hintOut = rewriteUrlReference(rawHref, effectiveBase, currentRelPath, urlToLocal);
                if (hintOut.targetLocalRelPath() == null) {
                    tag.attr("data-webmirror-disabled-rel", tag.attr("rel"));
                    tag.removeAttr("rel");
                    tag.attr("data-webmirror-disabled-href", hintOut.newRef());
                    tag.removeAttr("href");
                    continue;
                }
            }

            String assetHint = HtmlParserUtil.classifyLinkRel(tag);
            RewriteOutcome out = rewriteUrlReference(rawHref, effectiveBase, currentRelPath, urlToLocal);
            if (assetHint != null && out.targetLocalRelPath() == null
                    && isFailedAssetUrl(rawHref, effectiveBase, urlToLocal, safeFailed)) {
                tag.attr("data-webmirror-failed-href", out.newRef());
                tag.removeAttr("href");
                notes.add("Đã trung hòa thẻ <link> lỗi từ nguồn gốc: " + out.newRef());
                continue;
            }

            tag.attr("href", out.newRef());
            if (out.targetLocalRelPath() != null
                    && safeModifiedCss.contains(out.targetLocalRelPath())
                    && tag.hasAttr("integrity")) {
                tag.removeAttr("integrity");
                notes.add("Đã gỡ thuộc tính integrity cho stylesheet cục bộ đã sửa: " + out.targetLocalRelPath());
            }
        }

        // 3. script[src] + đóng băng gói SSR Hydration/Tracker đã tải để không ghi đè DOM tĩnh cục bộ
        Element nextRoot = doc.getElementById("__next");
        boolean hasRenderedNextSsr = doc.getElementById("__NEXT_DATA__") != null
                && nextRoot != null
                && !nextRoot.children().isEmpty();
        Element nuxtRoot = doc.getElementById("__nuxt");
        boolean hasRenderedNuxtSsr = nuxtRoot != null && !nuxtRoot.children().isEmpty();

        for (Element tag : doc.select("script[src]")) {
            String rawSrc = tag.attr("src");
            RewriteOutcome out = rewriteUrlReference(rawSrc, effectiveBase, currentRelPath, urlToLocal);
            if (out.targetLocalRelPath() == null && isFailedAssetUrl(rawSrc, effectiveBase, urlToLocal, safeFailed)) {
                tag.attr("data-webmirror-failed-src", out.newRef());
                tag.removeAttr("src");
                tag.attr("type", INACTIVE_SCRIPT_TYPE);
                notes.add("Đã trung hòa <script> lỗi từ nguồn gốc: " + out.newRef());
                continue;
            }

            tag.attr("src", out.newRef());
            if (out.targetLocalRelPath() != null) {
                boolean isNextHydration = hasRenderedNextSsr && out.newRef().contains("/_next/static/");
                boolean isNuxtHydration = hasRenderedNuxtSsr && out.newRef().contains("/_nuxt/");
                boolean isThirdPartyTracker = isThirdPartyTrackerUrl(rawSrc, effectiveBase);
                if (isNextHydration || isNuxtHydration || isThirdPartyTracker) {
                    tag.attr("type", INACTIVE_SCRIPT_TYPE);
                    tag.attr("data-webmirror-disabled",
                            (isNextHydration || isNuxtHydration) ? "ssr-hydration" : "third-party-tracker");
                }
            }
        }

        // 4. img[src], img[srcset] và các thuộc tính lazy-load (data-src, data-original, data-lazy-src, data-srcset)
        for (Element tag : doc.select("img")) {
            if (tag.hasAttr("src")) {
                String rawSrc = tag.attr("src");
                RewriteOutcome out = rewriteUrlReference(rawSrc, effectiveBase, currentRelPath, urlToLocal);
                if (out.targetLocalRelPath() == null && isFailedAssetUrl(rawSrc, effectiveBase, urlToLocal, safeFailed)) {
                    tag.attr("data-webmirror-failed-src", out.newRef());
                    tag.attr("src", TRANSPARENT_GIF_DATA_URI);
                } else {
                    tag.attr("src", out.newRef());
                }
            }
            String firstLocalLazySrc = null;
            for (String lazyAttr : List.of("data-src", "data-original", "data-lazy-src")) {
                if (tag.hasAttr(lazyAttr) && !tag.attr(lazyAttr).isBlank()) {
                    String rawLazy = tag.attr(lazyAttr);
                    RewriteOutcome out = rewriteUrlReference(rawLazy, effectiveBase, currentRelPath, urlToLocal);
                    if (out.targetLocalRelPath() == null && isFailedAssetUrl(rawLazy, effectiveBase, urlToLocal, safeFailed)) {
                        tag.attr("data-webmirror-failed-" + lazyAttr, out.newRef());
                        tag.attr(lazyAttr, TRANSPARENT_GIF_DATA_URI);
                    } else {
                        tag.attr(lazyAttr, out.newRef());
                        if (firstLocalLazySrc == null && out.targetLocalRelPath() != null) {
                            firstLocalLazySrc = out.newRef();
                        }
                    }
                }
            }
            if (firstLocalLazySrc != null) {
                String currentSrc = tag.hasAttr("src") ? tag.attr("src").trim() : "";
                if (currentSrc.isEmpty() || currentSrc.toLowerCase(Locale.ROOT).startsWith("data:")) {
                    tag.attr("src", firstLocalLazySrc);
                }
            }
            if (tag.hasAttr("srcset")) {
                tag.attr("srcset", rewriteSrcsetValue(
                        tag.attr("srcset"), effectiveBase, currentRelPath, urlToLocal, safeFailed, true));
            }
            if (tag.hasAttr("data-srcset")) {
                String rewrittenDataSrcset = rewriteSrcsetValue(
                        tag.attr("data-srcset"), effectiveBase, currentRelPath, urlToLocal, safeFailed, true);
                tag.attr("data-srcset", rewrittenDataSrcset);
                if (!tag.hasAttr("srcset") || tag.attr("srcset").isBlank()) {
                    tag.attr("srcset", rewrittenDataSrcset);
                }
            }
        }

        // 5. source[src], source[srcset], source[data-srcset]
        for (Element tag : doc.select("source")) {
            if (tag.hasAttr("src")) {
                String rawSrc = tag.attr("src");
                RewriteOutcome out = rewriteUrlReference(rawSrc, effectiveBase, currentRelPath, urlToLocal);
                if (out.targetLocalRelPath() == null && isFailedAssetUrl(rawSrc, effectiveBase, urlToLocal, safeFailed)) {
                    tag.attr("data-webmirror-failed-src", out.newRef());
                    tag.removeAttr("src");
                } else {
                    tag.attr("src", out.newRef());
                }
            }
            if (tag.hasAttr("srcset")) {
                String rawSrcset = tag.attr("srcset");
                String rewritten = rewriteSrcsetValue(
                        rawSrcset, effectiveBase, currentRelPath, urlToLocal, safeFailed, false);
                if (rewritten.isEmpty() && !rawSrcset.isBlank()) {
                    tag.attr("data-webmirror-failed-srcset", rawSrcset);
                    tag.removeAttr("srcset");
                } else {
                    tag.attr("srcset", rewritten);
                }
            }
            if (tag.hasAttr("data-srcset")) {
                String rawDataSrcset = tag.attr("data-srcset");
                String rewrittenDataSrcset = rewriteSrcsetValue(
                        rawDataSrcset, effectiveBase, currentRelPath, urlToLocal, safeFailed, false);
                if (rewrittenDataSrcset.isEmpty() && !rawDataSrcset.isBlank()) {
                    tag.attr("data-webmirror-failed-data-srcset", rawDataSrcset);
                    tag.removeAttr("data-srcset");
                } else {
                    tag.attr("data-srcset", rewrittenDataSrcset);
                    if (!tag.hasAttr("srcset") || tag.attr("srcset").isBlank()) {
                        tag.attr("srcset", rewrittenDataSrcset);
                    }
                }
            }
        }

        // 6. video[poster]
        for (Element tag : doc.select("video[poster]")) {
            String rawPoster = tag.attr("poster");
            RewriteOutcome out = rewriteUrlReference(rawPoster, effectiveBase, currentRelPath, urlToLocal);
            if (out.targetLocalRelPath() == null && isFailedAssetUrl(rawPoster, effectiveBase, urlToLocal, safeFailed)) {
                tag.attr("data-webmirror-failed-poster", out.newRef());
                tag.attr("poster", TRANSPARENT_GIF_DATA_URI);
            } else {
                tag.attr("poster", out.newRef());
            }
        }

        // 6b. iframe[src] ngoài phạm vi (ví dụ Google Tag Manager / Ads iframe) -> cô lập về about:blank
        for (Element tag : doc.select("iframe[src]")) {
            String rawSrc = tag.attr("src").trim();
            if (rawSrc.isEmpty()) continue;
            RewriteOutcome out = rewriteUrlReference(rawSrc, effectiveBase, currentRelPath, urlToLocal);
            if (out.targetLocalRelPath() != null) {
                tag.attr("src", out.newRef());
            } else {
                String low = out.newRef().toLowerCase(Locale.ROOT);
                if (low.startsWith("http://") || low.startsWith("https://")) {
                    tag.attr("data-webmirror-external-src", out.newRef());
                    tag.attr("src", "about:blank");
                }
            }
        }

        // 7. Thẻ <style>
        for (Element styleTag : doc.select("style")) {
            String cssText = styleTag.data();
            if (cssText == null || cssText.isBlank()) {
                cssText = styleTag.text();
            }
            if (cssText != null && !cssText.isBlank()) {
                String rewrittenCss = rewriteCssContent(cssText, effectiveBase, currentRelPath, urlToLocal, safeFailed, false);
                styleTag.empty();
                styleTag.appendChild(new DataNode(rewrittenCss));
            }
        }

        // 8. Thuộc tính style="..."
        for (Element tag : doc.select("[style]")) {
            String inlineCss = tag.attr("style");
            if (inlineCss != null && !inlineCss.isBlank()) {
                tag.attr("style", rewriteCssContent(inlineCss, effectiveBase, currentRelPath, urlToLocal, safeFailed, true));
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

        // 11. Khôi phục ảnh lazy-load từ dữ liệu SSR (__NEXT_DATA__) và viết lại URL cục bộ trong JSON state
        hydrateSsrPlaceholderImagesAndRewriteJson(doc, effectiveBase, currentRelPath, urlToLocal, notes);

        // 12. Hiển thị các khung .lazy-image đã có ảnh thật nhưng bị ẩn bởi class opacity-0 của SSR
        revealHydratedLazyContainers(doc);

        // 13. Tiêm Offline Runtime Guard ở đầu <head> để chặn rò rỉ fetch/XHR/beacon/script động ra Internet
        injectOfflineRuntimeGuard(doc);

        return new HtmlRewriteResult(doc.outerHtml(), notes);
    }

    private static boolean hasExternalHintRel(Element linkTag) {
        String relAttr = linkTag.attr("rel");
        if (relAttr == null || relAttr.isBlank()) return false;
        for (String r : relAttr.trim().split("\\s+")) {
            if (EXTERNAL_HINT_LINK_RELS.contains(r.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isThirdPartyTrackerUrl(String rawUrl, String effectiveBase) {
        UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(rawUrl, effectiveBase);
        String host = resolved.normalizedUrl() != null ? UrlUtils.extractHostname(resolved.normalizedUrl()) : null;
        if (host == null) return false;
        for (String suffix : THIRD_PARTY_TRACKER_HOST_SUFFIXES) {
            if (host.equals(suffix) || host.endsWith("." + suffix)) {
                return true;
            }
        }
        return false;
    }

    private static void hydrateSsrPlaceholderImagesAndRewriteJson(
            Document doc,
            String effectiveBase,
            String currentRelPath,
            Map<String, String> urlToLocal,
            List<String> notes
    ) {
        Map<String, String> publisherLogoByName = new LinkedHashMap<>();
        List<String> bodyLocalImages = new ArrayList<>();

        Element nextDataScript = doc.getElementById("__NEXT_DATA__");
        if (nextDataScript != null) {
            String rawJson = nextDataScript.data();
            if (rawJson == null || rawJson.isBlank()) rawJson = nextDataScript.html();
            if (rawJson != null && !rawJson.isBlank()) {
                try {
                    JsonNode root = JsonUtil.MAPPER.readTree(rawJson);
                    collectSsrImageMappings(root, effectiveBase, currentRelPath, urlToLocal, publisherLogoByName, bodyLocalImages, 0);
                } catch (Exception ignored) {
                }
            }
        }

        if (!publisherLogoByName.isEmpty() || !bodyLocalImages.isEmpty()) {
            int bodyImgIdx = 0;
            int hydratedCount = 0;
            for (Element img : doc.select("img")) {
                String currentSrc = img.attr("src").trim();
                boolean isPlaceholder = currentSrc.isEmpty()
                        || currentSrc.toLowerCase(Locale.ROOT).startsWith("data:image/");
                if (!isPlaceholder) {
                    continue;
                }

                String alt = img.attr("alt").trim();
                String matchedLocal = !alt.isEmpty() ? publisherLogoByName.get(alt) : null;
                if (matchedLocal == null) {
                    Element parentLink = img.closest("a[title]");
                    if (parentLink != null) {
                        matchedLocal = publisherLogoByName.get(parentLink.attr("title").trim());
                    }
                }

                if (matchedLocal == null) {
                    Element lazyBox = img.closest(".lazy-image");
                    boolean isPublisherSlot = img.closest(".bm-card-source") != null;
                    if (lazyBox != null && !isPublisherSlot && bodyImgIdx < bodyLocalImages.size()) {
                        matchedLocal = bodyLocalImages.get(bodyImgIdx++);
                    }
                }

                if (matchedLocal != null) {
                    img.attr("src", matchedLocal);
                    Element picture = img.closest("picture");
                    if (picture != null) {
                        for (Element source : picture.select("source[srcset]")) {
                            String ss = source.attr("srcset").trim();
                            if (ss.isEmpty() || ss.toLowerCase(Locale.ROOT).startsWith("data:image/")) {
                                source.attr("srcset", matchedLocal);
                            }
                        }
                    }
                    hydratedCount++;
                }
            }
            if (hydratedCount > 0) {
                notes.add("Đã khôi phục tĩnh " + hydratedCount + " ảnh SSR lazy-load từ __NEXT_DATA__.");
            }
        }

        // Viết lại URL đã tải cục bộ bên trong các khối <script type="application/json"> / ld+json / __NEXT_DATA__
        for (Element script : doc.select("script")) {
            String id = script.id();
            String type = script.attr("type").trim().toLowerCase(Locale.ROOT);
            boolean isJsonBlock = "__NEXT_DATA__".equals(id)
                    || "application/json".equals(type)
                    || "application/ld+json".equals(type);
            if (!isJsonBlock) continue;
            String rawJson = script.data();
            if (rawJson == null || rawJson.isBlank()) rawJson = script.html();
            if (rawJson == null || rawJson.isBlank()) continue;
            try {
                JsonNode root = JsonUtil.MAPPER.readTree(rawJson);
                if (rewriteJsonNodeUrls(root, effectiveBase, currentRelPath, urlToLocal, 0)) {
                    String updatedJson = JsonUtil.MAPPER.writeValueAsString(root);
                    script.empty();
                    script.appendChild(new DataNode(updatedJson));
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static void collectSsrImageMappings(
            JsonNode node,
            String effectiveBase,
            String currentRelPath,
            Map<String, String> urlToLocal,
            Map<String, String> publisherLogoByName,
            List<String> bodyLocalImages,
            int depth
    ) {
        if (node == null || depth > 40) return;
        if (node.isObject()) {
            JsonNode nameNode = node.get("name");
            JsonNode logoNode = node.get("logo");
            if (nameNode != null && nameNode.isTextual() && logoNode != null && logoNode.isTextual()) {
                String name = nameNode.asText().trim();
                RewriteOutcome out = rewriteUrlReference(logoNode.asText().trim(), effectiveBase, currentRelPath, urlToLocal);
                if (!name.isEmpty() && out.targetLocalRelPath() != null) {
                    publisherLogoByName.putIfAbsent(name, out.newRef());
                }
            }

            JsonNode bodysNode = node.get("bodys");
            if (bodysNode != null && bodysNode.isArray() && bodyLocalImages.isEmpty()) {
                for (JsonNode item : bodysNode) {
                    if (item != null && item.isObject() && "image".equalsIgnoreCase(item.path("type").asText())) {
                        String imgUrl = item.path("content").asText("");
                        if (!imgUrl.isBlank()) {
                            RewriteOutcome out = rewriteUrlReference(imgUrl, effectiveBase, currentRelPath, urlToLocal);
                            if (out.targetLocalRelPath() != null) {
                                bodyLocalImages.add(out.newRef());
                            }
                        }
                    }
                }
            }

            Iterator<JsonNode> elements = node.elements();
            while (elements.hasNext()) {
                collectSsrImageMappings(elements.next(), effectiveBase, currentRelPath, urlToLocal,
                        publisherLogoByName, bodyLocalImages, depth + 1);
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                collectSsrImageMappings(item, effectiveBase, currentRelPath, urlToLocal,
                        publisherLogoByName, bodyLocalImages, depth + 1);
            }
        }
    }

    private static boolean rewriteJsonNodeUrls(
            JsonNode node,
            String effectiveBase,
            String currentRelPath,
            Map<String, String> urlToLocal,
            int depth
    ) {
        if (node == null || depth > 40) return false;
        boolean changed = false;
        if (node instanceof ObjectNode obj) {
            List<String> fieldNames = new ArrayList<>();
            obj.fieldNames().forEachRemaining(fieldNames::add);
            for (String key : fieldNames) {
                JsonNode val = obj.get(key);
                if ("assetPrefix".equals(key) && val != null && val.isTextual() && !val.asText().isEmpty()) {
                    obj.put(key, "");
                    changed = true;
                } else if (val != null && val.isTextual()) {
                    String replaced = tryRewriteJsonStringToLocal(val.asText(), effectiveBase, currentRelPath, urlToLocal);
                    if (replaced != null) {
                        obj.put(key, replaced);
                        changed = true;
                    }
                } else if (val != null && (val.isObject() || val.isArray())) {
                    if (rewriteJsonNodeUrls(val, effectiveBase, currentRelPath, urlToLocal, depth + 1)) {
                        changed = true;
                    }
                }
            }
        } else if (node instanceof ArrayNode arr) {
            for (int i = 0; i < arr.size(); i++) {
                JsonNode val = arr.get(i);
                if (val != null && val.isTextual()) {
                    String replaced = tryRewriteJsonStringToLocal(val.asText(), effectiveBase, currentRelPath, urlToLocal);
                    if (replaced != null) {
                        arr.set(i, TextNode.valueOf(replaced));
                        changed = true;
                    }
                } else if (val != null && (val.isObject() || val.isArray())) {
                    if (rewriteJsonNodeUrls(val, effectiveBase, currentRelPath, urlToLocal, depth + 1)) {
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private static String tryRewriteJsonStringToLocal(
            String text,
            String effectiveBase,
            String currentRelPath,
            Map<String, String> urlToLocal
    ) {
        if (text == null || text.isBlank() || text.length() > 2048) return null;
        String s = text.trim();
        if (!(s.startsWith("http://") || s.startsWith("https://") || s.startsWith("//") || s.startsWith("/"))) {
            return null;
        }
        if (s.equals("/") || s.contains(" ") || s.contains("\n")) {
            return null;
        }
        RewriteOutcome out = rewriteUrlReference(s, effectiveBase, currentRelPath, urlToLocal);
        return out.targetLocalRelPath() != null ? out.newRef() : null;
    }

    private static void revealHydratedLazyContainers(Document doc) {
        for (Element lazy : doc.select(".lazy-image")) {
            Element img = lazy.selectFirst("img[src]");
            if (img != null) {
                String src = img.attr("src").trim().toLowerCase(Locale.ROOT);
                if (!src.isEmpty() && !src.startsWith("data:")) {
                    lazy.removeClass("opacity-0");
                }
            }
        }
    }

    private static void injectOfflineRuntimeGuard(Document doc) {
        if (!doc.select("script[data-webmirror-offline-guard]").isEmpty()) {
            return;
        }
        Element head = doc.head();
        Element guard = new Element("script");
        guard.attr("data-webmirror-offline-guard", "true");
        guard.appendChild(new DataNode(OFFLINE_RUNTIME_GUARD_JS));
        head.prependChild(guard);
    }
}
