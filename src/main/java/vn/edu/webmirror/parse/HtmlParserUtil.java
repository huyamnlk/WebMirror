package vn.edu.webmirror.parse;

import com.fasterxml.jackson.databind.JsonNode;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.net.UrlUtils;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.*;

/**
 * Phân tích HTML bằng jsoup: trích xuất &lt;base href&gt;, meta CSP, liên kết điều hướng (a[href]),
 * và tài nguyên (link[href], script[src], img[src/srcset], source[src/srcset], video[poster],
 * thẻ &lt;style&gt; và thuộc tính style="...").
 */
public final class HtmlParserUtil {
    public static final Set<String> ASSET_LINK_RELS = Set.of(
            "stylesheet",
            "icon",
            "shortcut",
            "apple-touch-icon",
            "apple-touch-icon-precomposed",
            "mask-icon",
            "manifest",
            "preload",
            "modulepreload"
    );

    private static final Set<String> SKIPPED_JSON_URL_KEYS = Set.of(
            "originurl",
            "originalurl",
            "ogurl",
            "canonicalurl",
            "shareurl",
            "redirecturl",
            "ogimage"
    );

    private HtmlParserUtil() {}

    public record ExtractedAsset(
            String rawUrl,
            String normalizedUrl,
            String resourceHint, // "css" | "js" | "image" | "font" | "other"
            String sourceTag
    ) {}

    public static class HtmlParseResult {
        public final String effectiveBaseUrl;
        public final String baseHref;
        public final List<String> navigationUrls = new ArrayList<>();
        public final List<ExtractedAsset> assets = new ArrayList<>();
        public final List<String> blobUrls = new ArrayList<>();
        public boolean hasMetaCsp = false;

        public HtmlParseResult(String effectiveBaseUrl, String baseHref) {
            this.effectiveBaseUrl = effectiveBaseUrl;
            this.baseHref = baseHref;
        }
    }

    public static String classifyLinkRel(Element tag) {
        String relAttr = tag.attr("rel");
        if (relAttr == null || relAttr.isBlank()) {
            return null;
        }
        Set<String> rels = new HashSet<>();
        for (String r : relAttr.trim().split("\\s+")) {
            if (!r.isBlank()) rels.add(r.toLowerCase(Locale.ROOT));
        }
        if (rels.contains("stylesheet")) {
            return "css";
        }
        if (rels.contains("modulepreload")) {
            return "js";
        }
        boolean matchesAssetRel = false;
        for (String r : rels) {
            if (ASSET_LINK_RELS.contains(r)) {
                matchesAssetRel = true;
                break;
            }
        }
        if (!matchesAssetRel) {
            return null;
        }

        String asAttr = tag.attr("as").trim().toLowerCase(Locale.ROOT);
        if ("style".equals(asAttr)) return "css";
        if ("script".equals(asAttr)) return "js";
        if ("image".equals(asAttr)) return "image";
        if ("font".equals(asAttr)) return "font";
        if (rels.contains("icon") || rels.contains("apple-touch-icon") || rels.contains("mask-icon")) {
            return "image";
        }
        return "other";
    }

    public static HtmlParseResult parseHtml(String htmlText, String finalPageUrl) {
        Document doc = Jsoup.parse(htmlText);

        String baseHref = null;
        Element baseTag = doc.selectFirst("base[href]");
        if (baseTag != null) {
            String rawBase = baseTag.attr("href").trim();
            if (!rawBase.isEmpty()) {
                baseHref = rawBase;
            }
        }

        String effectiveBase = UrlUtils.computeEffectiveBaseUrl(finalPageUrl, baseHref);
        HtmlParseResult result = new HtmlParseResult(effectiveBase, baseHref);

        for (Element meta : doc.select("meta[http-equiv]")) {
            if ("content-security-policy".equalsIgnoreCase(meta.attr("http-equiv").trim())) {
                result.hasMetaCsp = true;
                break;
            }
        }

        // 1. Liên kết điều hướng: a[href]
        for (Element tag : doc.select("a[href]")) {
            String rawHref = tag.attr("href");
            UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(rawHref, effectiveBase);
            if ("blob".equals(resolved.kind())) {
                result.blobUrls.add(rawHref);
            } else if ("http".equals(resolved.kind()) && resolved.normalizedUrl() != null) {
                result.navigationUrls.add(resolved.normalizedUrl());
            }
        }

        // 2. link[href]
        for (Element tag : doc.select("link[href]")) {
            String hint = classifyLinkRel(tag);
            if (hint != null) {
                recordAsset(result, tag.attr("href"), hint, "link[href]", effectiveBase);
            }
        }

        // 3. script[src]
        for (Element tag : doc.select("script[src]")) {
            recordAsset(result, tag.attr("src"), "js", "script[src]", effectiveBase);
        }

        // 4. img[src], img[srcset] và các thuộc tính lazy-load phổ biến
        for (Element tag : doc.select("img")) {
            if (tag.hasAttr("src") && !tag.attr("src").isBlank()) {
                recordAsset(result, tag.attr("src"), "image", "img[src]", effectiveBase);
            }
            for (String lazyAttr : List.of("data-src", "data-original", "data-lazy-src")) {
                if (tag.hasAttr(lazyAttr) && !tag.attr(lazyAttr).isBlank()) {
                    recordAsset(result, tag.attr(lazyAttr), "image", "img[" + lazyAttr + "]", effectiveBase);
                }
            }
            for (String srcsetAttr : List.of("srcset", "data-srcset")) {
                if (tag.hasAttr(srcsetAttr) && !tag.attr(srcsetAttr).isBlank()) {
                    for (SrcsetParser.SrcsetCandidate cand : SrcsetParser.parseSrcset(tag.attr(srcsetAttr))) {
                        recordAsset(result, cand.url(), "image", "img[" + srcsetAttr + "]", effectiveBase);
                    }
                }
            }
        }

        // 5. source[src], source[srcset], source[data-srcset]
        for (Element tag : doc.select("source")) {
            if (tag.hasAttr("src") && !tag.attr("src").isBlank()) {
                recordAsset(result, tag.attr("src"), "other", "source[src]", effectiveBase);
            }
            for (String srcsetAttr : List.of("srcset", "data-srcset")) {
                if (tag.hasAttr(srcsetAttr) && !tag.attr(srcsetAttr).isBlank()) {
                    for (SrcsetParser.SrcsetCandidate cand : SrcsetParser.parseSrcset(tag.attr(srcsetAttr))) {
                        recordAsset(result, cand.url(), "image", "source[" + srcsetAttr + "]", effectiveBase);
                    }
                }
            }
        }

        // 6. video[poster]
        for (Element tag : doc.select("video[poster]")) {
            recordAsset(result, tag.attr("poster"), "image", "video[poster]", effectiveBase);
        }

        // 7. Thẻ <style>
        for (Element styleTag : doc.select("style")) {
            String cssText = styleTag.data();
            if (cssText == null || cssText.isBlank()) {
                cssText = styleTag.text();
            }
            if (cssText != null && !cssText.isBlank()) {
                for (CssParserUtil.CssReference ref : CssParserUtil.extractCssReferences(cssText, false)) {
                    String hint = "import".equals(ref.kind()) ? "css" : "other";
                    recordAsset(result, ref.url(), hint, "style-tag", effectiveBase);
                }
            }
        }

        // 8. Thuộc tính style="..."
        for (Element tag : doc.select("[style]")) {
            String inlineCss = tag.attr("style");
            if (inlineCss != null && !inlineCss.isBlank()) {
                for (CssParserUtil.CssReference ref : CssParserUtil.extractCssReferences(inlineCss, true)) {
                    recordAsset(result, ref.url(), "other", "style-attr", effectiveBase);
                }
            }
        }

        // 9. Dữ liệu JSON SSR nhúng trong <script id="__NEXT_DATA__"> / <script type="application/json">
        extractJsonStateAssets(doc, result, effectiveBase);

        return result;
    }

    private static void extractJsonStateAssets(Document doc, HtmlParseResult result, String effectiveBase) {
        for (Element script : doc.select("script")) {
            String id = script.id();
            String type = script.attr("type").trim().toLowerCase(Locale.ROOT);
            boolean isJsonBlock = "__NEXT_DATA__".equals(id)
                    || "application/json".equals(type)
                    || "application/ld+json".equals(type);
            if (!isJsonBlock) {
                continue;
            }
            String jsonText = script.data();
            if (jsonText == null || jsonText.isBlank()) {
                jsonText = script.html();
            }
            if (jsonText == null || jsonText.isBlank()) {
                continue;
            }
            try {
                JsonNode root = JsonUtil.MAPPER.readTree(jsonText);
                walkJsonForAssets(root, null, 0, result, effectiveBase);
            } catch (Exception ignored) {
            }
        }
    }

    private static void walkJsonForAssets(
            JsonNode node,
            String parentKey,
            int depth,
            HtmlParseResult result,
            String effectiveBase
    ) {
        if (node == null || depth > 40) {
            return;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                String keyLow = key != null ? key.toLowerCase(Locale.ROOT) : "";
                if (SKIPPED_JSON_URL_KEYS.contains(keyLow)) {
                    continue;
                }
                if ("meta".equalsIgnoreCase(parentKey) && "imageurl".equals(keyLow)) {
                    continue;
                }
                walkJsonForAssets(entry.getValue(), key, depth + 1, result, effectiveBase);
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                walkJsonForAssets(item, parentKey, depth + 1, result, effectiveBase);
            }
        } else if (node.isTextual()) {
            String val = node.asText();
            String hint = classifyJsonAssetUrlHint(val);
            if (hint != null) {
                recordAsset(result, val.trim(), hint, "script[json]", effectiveBase);
            }
        }
    }

    public static String classifyJsonAssetUrlHint(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 2048) {
            return null;
        }
        String s = raw.trim();
        if (!(s.startsWith("http://") || s.startsWith("https://") || s.startsWith("//") || s.startsWith("/"))) {
            return null;
        }
        if (s.startsWith("/ ") || s.contains(" ") || s.contains("\n")) {
            return null;
        }
        String pathPart = s;
        int hashIdx = pathPart.indexOf('#');
        if (hashIdx >= 0) pathPart = pathPart.substring(0, hashIdx);
        int qIdx = pathPart.indexOf('?');
        if (qIdx >= 0) pathPart = pathPart.substring(0, qIdx);
        String low = pathPart.toLowerCase(Locale.ROOT);
        if (low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg")
                || low.endsWith(".gif") || low.endsWith(".webp") || low.endsWith(".avif")
                || low.endsWith(".svg") || low.endsWith(".ico")) {
            return "image";
        }
        if (low.endsWith(".woff2") || low.endsWith(".woff") || low.endsWith(".ttf")
                || low.endsWith(".otf") || low.endsWith(".eot")) {
            return "font";
        }
        if (low.endsWith(".css")) {
            return "css";
        }
        return null;
    }

    private static void recordAsset(
            HtmlParseResult result,
            String rawUrl,
            String hint,
            String sourceTag,
            String effectiveBase
    ) {
        UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(rawUrl, effectiveBase);
        if ("blob".equals(resolved.kind())) {
            result.blobUrls.add(rawUrl);
        } else if ("http".equals(resolved.kind()) && resolved.normalizedUrl() != null) {
            result.assets.add(new ExtractedAsset(rawUrl, resolved.normalizedUrl(), hint, sourceTag));
        }
    }
}
