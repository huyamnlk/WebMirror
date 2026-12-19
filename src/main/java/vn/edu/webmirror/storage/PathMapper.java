package vn.edu.webmirror.storage;

import vn.edu.webmirror.net.UrlUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Quản lý ánh xạ duy nhất và thread-safe từ URL chuẩn hóa -> đường dẫn cục bộ tương đối (POSIX).
 * An toàn trên Windows: lọc ký tự cấm, tên thiết bị dành riêng (CON/NUL/COM1..9/LPT1..9),
 * giới hạn độ dài đoạn, chống xung đột hoa/thường, xung đột query, xung đột tệp/thư mục,
 * chống path traversal và symlink thoát khỏi output_dir.
 */
public class PathMapper {
    private static final Pattern INVALID_WIN_CHARS = Pattern.compile("[<>:\"\\\\|?*\\x00-\\x1f]");
    private static final int MAX_SEGMENT_LEN = 100;

    private static final Set<String> WIN_RESERVED_NAMES = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    );

    private static final Map<String, String> CONTENT_TYPE_EXT_MAP = Map.ofEntries(
            Map.entry("text/html", ".html"),
            Map.entry("application/xhtml+xml", ".html"),
            Map.entry("text/css", ".css"),
            Map.entry("application/javascript", ".js"),
            Map.entry("text/javascript", ".js"),
            Map.entry("application/x-javascript", ".js"),
            Map.entry("image/png", ".png"),
            Map.entry("image/jpeg", ".jpg"),
            Map.entry("image/gif", ".gif"),
            Map.entry("image/webp", ".webp"),
            Map.entry("image/svg+xml", ".svg"),
            Map.entry("image/x-icon", ".ico"),
            Map.entry("image/vnd.microsoft.icon", ".ico"),
            Map.entry("font/woff2", ".woff2"),
            Map.entry("font/woff", ".woff"),
            Map.entry("font/ttf", ".ttf"),
            Map.entry("font/otf", ".otf"),
            Map.entry("application/font-woff", ".woff"),
            Map.entry("application/font-woff2", ".woff2"),
            Map.entry("application/json", ".json"),
            Map.entry("application/xml", ".xml"),
            Map.entry("text/xml", ".xml"),
            Map.entry("text/plain", ".txt")
    );

    private final Path outputDir;
    private final String primaryHostname;
    private final Object lock = new Object();
    private final Map<String, String> urlToRelPath = new HashMap<>();
    private final Set<String> usedFilesLower = new HashSet<>();
    private final Set<String> usedDirsLower = new HashSet<>();

    public PathMapper(Path outputDir, String primaryHostname) {
        this.outputDir = outputDir.toAbsolutePath().normalize();
        this.primaryHostname = primaryHostname.toLowerCase(Locale.ROOT);
    }

    public static String shortHash(String value, int length) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.substring(0, Math.min(length, sb.length()));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String decodePercentSafe(String segment) {
        try {
            // Không đổi '+' thành khoảng trắng như URLDecoder cho path segment
            return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return segment;
        }
    }

    public static String sanitizeSegment(String segment) {
        String decoded = decodePercentSafe(segment);
        String cleaned = decoded.replace('/', '_').replace('\\', '_');
        cleaned = INVALID_WIN_CHARS.matcher(cleaned).replaceAll("_");
        while (!cleaned.isEmpty() && (cleaned.endsWith(" ") || cleaned.endsWith("."))) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            cleaned = "_seg_" + shortHash(segment, 8);
        }

        int dotIdx = cleaned.indexOf('.');
        String stem = dotIdx >= 0 ? cleaned.substring(0, dotIdx) : cleaned;
        String dotExt = dotIdx >= 0 ? cleaned.substring(dotIdx) : "";
        if (WIN_RESERVED_NAMES.contains(stem.toLowerCase(Locale.ROOT))) {
            cleaned = "_" + stem + dotExt;
        }

        if (cleaned.length() > MAX_SEGMENT_LEN) {
            String h = shortHash(segment, 10);
            String[] parts = splitExt(cleaned);
            String pStem = parts[0];
            String pExt = parts[1];
            if (pExt.length() > 16) {
                pExt = "";
            }
            int keep = Math.max(16, MAX_SEGMENT_LEN - h.length() - pExt.length() - 1);
            if (keep > pStem.length()) keep = pStem.length();
            cleaned = pStem.substring(0, keep) + "_" + h + pExt;
        }

        return cleaned;
    }

    public static boolean isReservedWinName(String name) {
        return WIN_RESERVED_NAMES.contains(name.toLowerCase(Locale.ROOT));
    }

    public static String guessExtension(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return "";
        }
        String mime = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return CONTENT_TYPE_EXT_MAP.getOrDefault(mime, "");
    }

    public String getExisting(String normalizedUrl) {
        synchronized (lock) {
            return urlToRelPath.get(normalizedUrl);
        }
    }

    public void registerExisting(String normalizedUrl, String relPosix) {
        synchronized (lock) {
            toAbsolutePath(relPosix);
            registerPath(normalizedUrl, relPosix);
        }
    }

    public String allocate(String normalizedUrl, String contentType, boolean isHtml) {
        synchronized (lock) {
            String existing = urlToRelPath.get(normalizedUrl);
            if (existing != null) {
                return existing;
            }

            URI parsed;
            try {
                parsed = UrlUtils.parseLenientUri(normalizedUrl);
            } catch (Exception e) {
                throw new IllegalArgumentException("URL không hợp lệ khi cấp phát đường dẫn: " + normalizedUrl, e);
            }

            String hostname = parsed.getHost() != null ? parsed.getHost().toLowerCase(Locale.ROOT) : "unknown";
            if (hostname.startsWith("[") && hostname.endsWith("]")) {
                hostname = hostname.substring(1, hostname.length() - 1);
            }
            String rawPath = parsed.getRawPath();
            if (rawPath == null || rawPath.isEmpty()) {
                rawPath = "/";
            }
            String query = parsed.getRawQuery();

            boolean trailingSlash = rawPath.endsWith("/");
            List<String> rawSegments = new ArrayList<>();
            for (String s : rawPath.split("/")) {
                if (!s.isEmpty() && !".".equals(s) && !"..".equals(s)) {
                    rawSegments.add(s);
                }
            }

            List<String> prefixSegments = new ArrayList<>();
            if (!hostname.equals(primaryHostname)) {
                String hostLabel = sanitizeSegment(hostname);
                if (parsed.getPort() != -1) {
                    hostLabel = hostLabel + "_" + parsed.getPort();
                }
                prefixSegments.add("_external");
                prefixSegments.add(hostLabel);
            }

            List<String> sanitizedSegments = new ArrayList<>(rawSegments.size());
            for (String s : rawSegments) {
                sanitizedSegments.add(sanitizeSegment(s));
            }

            List<String> dirParts = new ArrayList<>(prefixSegments);
            String filename;
            if (sanitizedSegments.isEmpty()) {
                filename = isHtml ? "index.html" : "index";
            } else if (trailingSlash) {
                dirParts.addAll(sanitizedSegments);
                filename = isHtml ? "index.html" : "index";
            } else {
                dirParts.addAll(sanitizedSegments.subList(0, sanitizedSegments.size() - 1));
                filename = sanitizedSegments.get(sanitizedSegments.size() - 1);
            }

            String[] se = splitExt(filename);
            String stem = se[0];
            String ext = se[1];
            if (isHtml) {
                String extLow = ext.toLowerCase(Locale.ROOT);
                if (!".html".equals(extLow) && !".htm".equals(extLow)) {
                    filename = filename + ".html";
                    se = splitExt(filename);
                    stem = se[0];
                    ext = se[1];
                }
            } else if (ext.isEmpty()) {
                String guessed = guessExtension(contentType);
                if (!guessed.isEmpty()) {
                    filename = filename + guessed;
                    se = splitExt(filename);
                    stem = se[0];
                    ext = se[1];
                }
            }

            if (query != null && !query.isEmpty()) {
                String qHash = shortHash(query, 10);
                filename = stem + "__q_" + qHash + ext;
            }

            String relPosix = resolveCollisions(dirParts, filename, normalizedUrl);
            toAbsolutePath(relPosix);
            registerPath(normalizedUrl, relPosix);
            return relPosix;
        }
    }

    private String resolveCollisions(List<String> dirParts, String filename, String normalizedUrl) {
        List<String> resolvedDirs = new ArrayList<>(dirParts.size());
        for (String part : dirParts) {
            String candidateDir = resolvedDirs.isEmpty()
                    ? part
                    : String.join("/", resolvedDirs) + "/" + part;
            if (usedFilesLower.contains(candidateDir.toLowerCase(Locale.ROOT))) {
                part = part + "_dir_" + shortHash(candidateDir, 6);
            }
            resolvedDirs.add(part);
        }

        String[] se = splitExt(filename);
        String stem = se[0];
        String ext = se[1];
        String candidateFilename = filename;
        int attempt = 0;

        while (true) {
            String relPosix = resolvedDirs.isEmpty()
                    ? candidateFilename
                    : String.join("/", resolvedDirs) + "/" + candidateFilename;
            String relLower = relPosix.toLowerCase(Locale.ROOT);
            if (!usedFilesLower.contains(relLower) && !usedDirsLower.contains(relLower)) {
                return relPosix;
            }
            attempt++;
            String suffix = shortHash(normalizedUrl + "#" + attempt, 8);
            candidateFilename = stem + "_" + suffix + ext;
        }
    }

    private void registerPath(String normalizedUrl, String relPosix) {
        urlToRelPath.put(normalizedUrl, relPosix);
        usedFilesLower.add(relPosix.toLowerCase(Locale.ROOT));
        String[] parts = relPosix.split("/");
        StringBuilder acc = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) acc.append('/');
            acc.append(parts[i]);
            usedDirsLower.add(acc.toString().toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Chuyển đường dẫn POSIX tương đối sang Path tuyệt đối và chặn path traversal + symlink thoát root.
     */
    public Path toAbsolutePath(String relPosix) {
        if (relPosix == null || relPosix.isEmpty() || relPosix.startsWith("/") || relPosix.contains("\\")) {
            throw new IllegalArgumentException("Đường dẫn tương đối không hợp lệ: " + relPosix);
        }
        String[] segments = relPosix.split("/");
        Path target = outputDir;
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new IllegalArgumentException("Phát hiện đường dẫn thoát khỏi thư mục output: " + relPosix);
            }
            target = target.resolve(seg);
        }
        Path normalizedTarget = target.toAbsolutePath().normalize();
        if (!normalizedTarget.startsWith(outputDir)) {
            throw new IllegalArgumentException("Phát hiện đường dẫn thoát khỏi thư mục output: " + relPosix);
        }

        // Kiểm tra symlink trên các thành phần cha đã tồn tại để chặn symlink escape
        try {
            Path realRoot = Files.exists(outputDir) ? outputDir.toRealPath() : outputDir;
            Path probe = normalizedTarget;
            while (probe != null && !Files.exists(probe)) {
                probe = probe.getParent();
            }
            if (probe != null && Files.exists(probe)) {
                Path realProbe = probe.toRealPath();
                if (!realProbe.startsWith(realRoot)) {
                    throw new IllegalArgumentException("Phát hiện symlink thoát khỏi thư mục output: " + relPosix);
                }
            }
        } catch (IOException ignored) {
        }

        return normalizedTarget;
    }

    private static String[] splitExt(String filename) {
        int lastDot = filename.lastIndexOf('.');
        if (lastDot <= 0) {
            return new String[]{filename, ""};
        }
        return new String[]{filename.substring(0, lastDot), filename.substring(lastDot)};
    }
}
