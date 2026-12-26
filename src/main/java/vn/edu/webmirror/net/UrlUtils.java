package vn.edu.webmirror.net;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chuẩn hóa URL, phân giải liên kết tương đối và kiểm tra phạm vi hostname.
 */
public final class UrlUtils {
    public static final Set<String> SUPPORTED_SCHEMES = Set.of("http", "https");
    public static final Set<String> IGNORED_SCHEMES = Set.of(
            "mailto", "tel", "javascript", "about", "ftp", "ftps", "file", "ws", "wss"
    );

    private static final Pattern SCHEME_PREFIX = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*):(.*)$", Pattern.DOTALL);

    private UrlUtils() {}

    public record NormalizedUrl(String normalizedUrl, String fragment) {}

    public record ResolvedUrl(
            String raw,
            String kind, // "http", "data", "blob", "fragment_only", "ignored", "invalid"
            String normalizedUrl,
            String fullUrl,
            String fragment,
            String reason
    ) {
        public static ResolvedUrl ignored(String raw, String reason) {
            return new ResolvedUrl(raw, "ignored", null, null, "", reason);
        }

        public static ResolvedUrl invalid(String raw, String reason) {
            return new ResolvedUrl(raw, "invalid", null, null, "", reason);
        }
    }

    /**
     * Trích xuất hostname dạng chữ thường từ URL (không có ngoặc vuông cho IPv6).
     */
    public static String extractHostname(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            URI uri = parseLenientUri(url.trim());
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            return host.toLowerCase(Locale.ROOT);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /**
     * Kiểm tra URL có cùng chính xác hostname (không mở rộng sang subdomain).
     */
    public static boolean isSameHostname(String url, String targetHostname) {
        if (targetHostname == null || targetHostname.isBlank()) {
            return false;
        }
        String host = extractHostname(url);
        return host != null && host.equals(targetHostname.toLowerCase(Locale.ROOT));
    }

    /**
     * Kiểm tra URL có thuộc phạm vi tải tài nguyên (cùng hostname hoặc allowlist CDN).
     * Hỗ trợ wildcard "*" (cho phép mọi CDN ngoài) và "*.domain.com" (khớp domain và mọi subdomain).
     */
    public static boolean isAllowedAssetHost(
            String url,
            String primaryHostname,
            Set<String> allowedAssetHosts
    ) {
        String host = extractHostname(url);
        if (host == null) {
            return false;
        }
        if (primaryHostname != null && host.equals(primaryHostname.toLowerCase(Locale.ROOT))) {
            return true;
        }
        if (allowedAssetHosts == null || allowedAssetHosts.isEmpty()) {
            return false;
        }
        if (allowedAssetHosts.contains("*") || allowedAssetHosts.contains("all") || allowedAssetHosts.contains(host)) {
            return true;
        }
        for (String pattern : allowedAssetHosts) {
            if (pattern != null && pattern.startsWith("*.") && pattern.length() > 2) {
                String suffix = pattern.substring(1).toLowerCase(Locale.ROOT); // ".domain.com"
                String rootDomain = suffix.substring(1); // "domain.com"
                if (host.equals(rootDomain) || host.endsWith(suffix)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Chuẩn hóa URL HTTP/HTTPS:
     * - Scheme & hostname về chữ thường.
     * - Bỏ cổng mặc định (:80 cho http, :443 cho https).
     * - Path rỗng -> "/".
     * - Giữ nguyên query string (không xóa, không sắp xếp lại).
     * - Không tự thêm/bỏ trailing slash ở path khác "/".
     * - Không giải mã percent-encoding bừa bãi (%2F, %3F...).
     * - Tách fragment khỏi khóa tải nhưng trả về để giữ lại khi rewrite.
     */
    /**
     * Loại bỏ ký tự TAB, LF, CR trong chuỗi URL thô theo chuẩn WHATWG URL Standard (§4.4),
     * xử lý trường hợp tác giả HTML xuống dòng ngay giữa thuộc tính href/src (ví dụ "animate.\ncss").
     */
    public static String stripAsciiTabAndNewline(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        boolean hasTabOrNewline = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r') {
                hasTabOrNewline = true;
                break;
            }
        }
        if (!hasTabOrNewline) {
            return raw;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\t' && c != '\n' && c != '\r') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static NormalizedUrl normalizeHttpUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("URL không được để trống");
        }
        String trimmed = stripAsciiTabAndNewline(url).trim();
        URI uri;
        try {
            uri = parseLenientUri(trimmed);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("URL không hợp lệ: " + url, e);
        }

        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException("Scheme không hỗ trợ: null");
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!SUPPORTED_SCHEMES.contains(scheme)) {
            throw new IllegalArgumentException("Scheme không hỗ trợ: " + scheme);
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL thiếu hostname hợp lệ: " + url);
        }
        String hostLower = host.toLowerCase(Locale.ROOT);
        String hostDisplay = (hostLower.contains(":") && !hostLower.startsWith("["))
                ? "[" + hostLower + "]"
                : hostLower;

        int port = uri.getPort();
        boolean isDefaultPort = (scheme.equals("http") && port == 80)
                || (scheme.equals("https") && port == 443);

        StringBuilder authority = new StringBuilder();
        String rawUserInfo = uri.getRawUserInfo();
        if (rawUserInfo != null) {
            authority.append(rawUserInfo).append('@');
        }
        authority.append(hostDisplay);
        if (port != -1 && !isDefaultPort) {
            authority.append(':').append(port);
        }

        String rawPath = uri.getRawPath();
        String path = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
        String rawQuery = uri.getRawQuery();
        String rawFragment = uri.getRawFragment();
        String fragment = rawFragment != null ? rawFragment : "";

        StringBuilder out = new StringBuilder();
        out.append(scheme).append("://").append(authority).append(path);
        if (rawQuery != null) {
            out.append('?').append(rawQuery);
        }
        return new NormalizedUrl(out.toString(), fragment);
    }

    /**
     * Phân giải tham chiếu URL thô (từ HTML/CSS) dựa trên URL cơ sở.
     */
    public static ResolvedUrl resolveReference(String rawRef, String baseUrl) {
        if (rawRef == null) {
            return ResolvedUrl.ignored("", "empty_reference");
        }
        String stripped = stripAsciiTabAndNewline(rawRef).trim();
        if (stripped.isEmpty()) {
            return ResolvedUrl.ignored(rawRef, "empty_reference");
        }

        String lower = stripped.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:")) {
            return new ResolvedUrl(rawRef, "data", null, stripped, "", null);
        }
        if (lower.startsWith("blob:")) {
            return new ResolvedUrl(rawRef, "blob", null, stripped, "", "blob_url_not_supported");
        }

        if (stripped.startsWith("#")) {
            try {
                NormalizedUrl baseNorm = normalizeHttpUrl(baseUrl);
                String frag = stripped.substring(1);
                String full = frag.isEmpty() ? baseNorm.normalizedUrl() : baseNorm.normalizedUrl() + "#" + frag;
                return new ResolvedUrl(rawRef, "fragment_only", baseNorm.normalizedUrl(), full, frag, null);
            } catch (IllegalArgumentException e) {
                return ResolvedUrl.invalid(rawRef, "invalid_base_url");
            }
        }

        Matcher schemeMatcher = SCHEME_PREFIX.matcher(stripped);
        if (schemeMatcher.matches()) {
            String schemeLower = schemeMatcher.group(1).toLowerCase(Locale.ROOT);
            if (!SUPPORTED_SCHEMES.contains(schemeLower)) {
                return ResolvedUrl.ignored(rawRef, "unsupported_scheme:" + schemeLower);
            }
        }

        try {
            URI baseUri = parseLenientUri(baseUrl.trim());
            URI resolvedUri = resolveLenient(baseUri, stripped);
            NormalizedUrl norm = normalizeHttpUrl(resolvedUri.toString());
            String full = norm.fragment().isEmpty()
                    ? norm.normalizedUrl()
                    : norm.normalizedUrl() + "#" + norm.fragment();
            return new ResolvedUrl(rawRef, "http", norm.normalizedUrl(), full, norm.fragment(), null);
        } catch (IllegalArgumentException | URISyntaxException e) {
            return ResolvedUrl.invalid(rawRef, e.getMessage());
        }
    }

    /**
     * Tính URL cơ sở hiệu lực của trang HTML sau khi xét redirect và thẻ &lt;base href&gt;.
     */
    public static String computeEffectiveBaseUrl(String finalPageUrl, String baseHref) {
        if (baseHref == null || baseHref.isBlank()) {
            return finalPageUrl;
        }
        ResolvedUrl resolved = resolveReference(baseHref, finalPageUrl);
        if ("http".equals(resolved.kind()) && resolved.normalizedUrl() != null) {
            return resolved.normalizedUrl();
        }
        return finalPageUrl;
    }

    public static String extractOrigin(String url) {
        try {
            URI uri = parseLenientUri(url.trim());
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean isDefault = (scheme.equals("http") && port == 80)
                    || (scheme.equals("https") && port == 443);
            if (port != -1 && !isDefault) {
                return scheme + "://" + host + ":" + port;
            }
            return scheme + "://" + host;
        } catch (Exception e) {
            throw new IllegalArgumentException("Không thể trích xuất origin từ: " + url, e);
        }
    }

    private static URI resolveLenient(URI baseUri, String ref) throws URISyntaxException {
        // Xử lý protocol-relative URL: //cdn.example.com/app.js
        if (ref.startsWith("//")) {
            return parseLenientUri(baseUri.getScheme() + ":" + ref);
        }
        // Xử lý query-only: ?page=2 (Java URI.resolve có bug cổ điển với ?query trên path có file)
        if (ref.startsWith("?")) {
            String baseStr = baseUri.toString();
            int hashIdx = baseStr.indexOf('#');
            if (hashIdx >= 0) baseStr = baseStr.substring(0, hashIdx);
            int qIdx = baseStr.indexOf('?');
            if (qIdx >= 0) baseStr = baseStr.substring(0, qIdx);
            return parseLenientUri(baseStr + ref);
        }
        URI refUri = parseLenientUri(ref);
        URI resolved = baseUri.resolve(refUri);
        // Chuẩn hóa dot segments (./ và ../) giữ nguyên raw encoding
        return resolved;
    }

    public static URI parseLenientUri(String raw) throws URISyntaxException {
        String cleaned = stripAsciiTabAndNewline(raw);
        try {
            return new URI(cleaned);
        } catch (URISyntaxException first) {
            // Mã hóa các ký tự không hợp lệ trong URI như khoảng trắng, |, ^, `, [, ] (ngoài IPv6), {, }
            StringBuilder sb = new StringBuilder(cleaned.length() + 16);
            for (int i = 0; i < cleaned.length(); i++) {
                char c = cleaned.charAt(i);
                if (c == ' ') {
                    sb.append("%20");
                } else if (c == '"' || c == '<' || c == '>' || c == '\\' || c == '^' || c == '`'
                        || c == '{' || c == '|' || c == '}') {
                    sb.append(String.format("%%%02X", (int) c));
                } else {
                    sb.append(c);
                }
            }
            return new URI(sb.toString());
        }
    }
}
