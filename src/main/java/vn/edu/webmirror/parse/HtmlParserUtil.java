package vn.edu.webmirror.parse;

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
            "preload"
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

        // 4. img[src], img[srcset]
        for (Element tag : doc.select("img")) {
            if (tag.hasAttr("src") && !tag.attr("src").isBlank()) {
                recordAsset(result, tag.attr("src"), "image", "img[src]", effectiveBase);
            }
            if (tag.hasAttr("srcset") && !tag.attr("srcset").isBlank()) {
                for (SrcsetParser.SrcsetCandidate cand : SrcsetParser.parseSrcset(tag.attr("srcset"))) {
                    recordAsset(result, cand.url(), "image", "img[srcset]", effectiveBase);
                }
            }
        }

        // 5. source[src], source[srcset]
        for (Element tag : doc.select("source")) {
            if (tag.hasAttr("src") && !tag.attr("src").isBlank()) {
                recordAsset(result, tag.attr("src"), "other", "source[src]", effectiveBase);
            }
            if (tag.hasAttr("srcset") && !tag.attr("srcset").isBlank()) {
                for (SrcsetParser.SrcsetCandidate cand : SrcsetParser.parseSrcset(tag.attr("srcset"))) {
                    recordAsset(result, cand.url(), "image", "source[srcset]", effectiveBase);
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

        return result;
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
