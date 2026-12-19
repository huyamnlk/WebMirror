package vn.edu.webmirror.net;

import vn.edu.webmirror.config.CrawlConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Đọc, cache theo origin và kiểm tra quy tắc robots.txt (thread-safe).
 * Kiểm tra phạm vi hostname khi robots.txt redirect; giữ đúng chính sách HTTP status của WebMirror:
 * - 404 / 410 -> cho phép
 * - 401 / 403 -> chặn origin này
 * - 2xx       -> phân tích quy tắc User-agent / Allow / Disallow
 * - Lỗi mạng / 5xx / redirect ngoài phạm vi -> cho phép kèm cảnh báo
 */
public class RobotsChecker {
    private static final Logger logger = LoggerFactory.getLogger(RobotsChecker.class);
    private static final Set<Integer> REDIRECT_CODES = Set.of(301, 302, 303, 307, 308);

    private final HttpClient httpClient;
    private final CrawlConfig config;
    private final Map<String, Policy> cache = new HashMap<>();
    private final List<String> warnings = new CopyOnWriteArrayList<>();

    public RobotsChecker(HttpClient httpClient, CrawlConfig config) {
        this.httpClient = httpClient;
        this.config = config;
    }

    public List<String> getWarnings() {
        return List.copyOf(warnings);
    }

    public boolean isAllowed(String url) {
        if (!config.isRespectRobots()) {
            return true;
        }
        String origin = UrlUtils.extractOrigin(url);
        Policy policy;
        synchronized (cache) {
            policy = cache.get(origin);
            if (policy == null) {
                policy = loadOrigin(origin);
                cache.put(origin, policy);
            }
        }
        return policy.isAllowed(url, config.getUserAgent());
    }

    private Policy loadOrigin(String origin) {
        String originHost = UrlUtils.extractHostname(origin);
        String currentUrl = origin + "/robots.txt";
        Set<String> visited = new HashSet<>();
        visited.add(currentUrl);
        Duration timeout = Duration.ofMillis(Math.max(1000L, (long) (config.getTimeoutSeconds() * 1000)));

        try {
            for (int hop = 0; hop <= config.getMaxRedirects(); hop++) {
                HttpRequest req = HttpRequest.newBuilder(UrlUtils.parseLenientUri(currentUrl))
                        .GET()
                        .timeout(timeout)
                        .header("User-Agent", config.getUserAgent())
                        .header("Accept", "text/plain, */*")
                        .build();

                HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                int code = resp.statusCode();

                if (REDIRECT_CODES.contains(code)) {
                    String location = resp.headers().firstValue("Location").orElse(null);
                    if (location == null || location.isBlank()) {
                        break;
                    }
                    UrlUtils.ResolvedUrl resolved = UrlUtils.resolveReference(location, currentUrl);
                    if (!"http".equals(resolved.kind()) || resolved.normalizedUrl() == null) {
                        addWarning("robots.txt tại " + currentUrl + " trả Location không hợp lệ; áp dụng cho phép kèm cảnh báo.");
                        return Policy.ALLOW_ALL;
                    }
                    String nextUrl = resolved.normalizedUrl();
                    if (!UrlUtils.isSameHostname(nextUrl, originHost)) {
                        addWarning("robots.txt tại " + currentUrl + " redirect ra ngoài phạm vi (" + nextUrl + "); không theo redirect, áp dụng cho phép kèm cảnh báo.");
                        return Policy.ALLOW_ALL;
                    }
                    if (!visited.add(nextUrl) || hop == config.getMaxRedirects()) {
                        addWarning("robots.txt tại " + currentUrl + " gặp vòng lặp hoặc vượt giới hạn redirect; áp dụng cho phép kèm cảnh báo.");
                        return Policy.ALLOW_ALL;
                    }
                    currentUrl = nextUrl;
                    continue;
                }

                if (code == 404 || code == 410) {
                    return Policy.ALLOW_ALL;
                }
                if (code == 401 || code == 403) {
                    addWarning("robots.txt tại " + currentUrl + " trả về HTTP " + code + " -> chặn thu thập origin này.");
                    return Policy.DENY_ALL;
                }
                if (code >= 200 && code < 300) {
                    String text = new String(resp.body(), StandardCharsets.UTF_8);
                    logger.info("Đã đọc robots.txt từ {}.", currentUrl);
                    return parseRobotsTxt(text);
                }

                addWarning("robots.txt tại " + currentUrl + " trả về HTTP " + code + "; áp dụng chính sách cho phép kèm cảnh báo.");
                return Policy.ALLOW_ALL;
            }
        } catch (Exception e) {
            addWarning("Không thể tải " + currentUrl + " (" + e.getMessage() + "); áp dụng chính sách cho phép kèm cảnh báo.");
        }
        return Policy.ALLOW_ALL;
    }

    private void addWarning(String msg) {
        logger.warn(msg);
        warnings.add(msg);
    }

    static Policy parseRobotsTxt(String content) {
        List<Group> groups = new ArrayList<>();
        List<String> currentAgents = new ArrayList<>();
        List<Rule> currentRules = new ArrayList<>();
        boolean seenRuleInGroup = false;

        for (String rawLine : content.split("\\R")) {
            int commentIdx = rawLine.indexOf('#');
            String line = (commentIdx >= 0 ? rawLine.substring(0, commentIdx) : rawLine).trim();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String directive = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();

            if ("user-agent".equals(directive)) {
                if (seenRuleInGroup && !currentAgents.isEmpty()) {
                    groups.add(new Group(List.copyOf(currentAgents), List.copyOf(currentRules)));
                    currentAgents = new ArrayList<>();
                    currentRules = new ArrayList<>();
                    seenRuleInGroup = false;
                }
                if (!value.isEmpty()) {
                    currentAgents.add(value.toLowerCase(Locale.ROOT));
                }
            } else if ("disallow".equals(directive)) {
                seenRuleInGroup = true;
                if (!value.isEmpty()) {
                    currentRules.add(new Rule(false, value));
                }
            } else if ("allow".equals(directive)) {
                seenRuleInGroup = true;
                if (!value.isEmpty()) {
                    currentRules.add(new Rule(true, value));
                }
            }
        }
        if (!currentAgents.isEmpty()) {
            groups.add(new Group(List.copyOf(currentAgents), List.copyOf(currentRules)));
        }
        return new ParsedPolicy(groups);
    }

    private record Rule(boolean allow, String pattern) {
        boolean matches(String pathAndQuery) {
            if (pattern.equals("/")) {
                return true;
            }
            boolean endAnchor = pattern.endsWith("$");
            String pat = endAnchor ? pattern.substring(0, pattern.length() - 1) : pattern;
            if (!pat.contains("*")) {
                return endAnchor ? pathAndQuery.equals(pat) : pathAndQuery.startsWith(pat);
            }
            // Hỗ trợ wildcard '*' theo RFC 9309
            String[] parts = pat.split("\\*", -1);
            int idx = 0;
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i];
                if (i == 0 && !p.isEmpty()) {
                    if (!pathAndQuery.startsWith(p)) return false;
                    idx = p.length();
                } else {
                    int found = pathAndQuery.indexOf(p, idx);
                    if (found < 0) return false;
                    idx = found + p.length();
                }
            }
            return !endAnchor || idx == pathAndQuery.length();
        }
    }

    private record Group(List<String> agents, List<Rule> rules) {}

    interface Policy {
        Policy ALLOW_ALL = (url, ua) -> true;
        Policy DENY_ALL = (url, ua) -> false;

        boolean isAllowed(String url, String userAgent);
    }

    private static final class ParsedPolicy implements Policy {
        private final List<Group> groups;

        ParsedPolicy(List<Group> groups) {
            this.groups = groups;
        }

        @Override
        public boolean isAllowed(String url, String userAgent) {
            String uaLower = userAgent == null ? "" : userAgent.toLowerCase(Locale.ROOT);
            String productToken = uaLower.split("[/\\s]", 2)[0];

            List<Rule> specificRules = new ArrayList<>();
            List<Rule> wildcardRules = new ArrayList<>();
            int bestSpecificLen = 0;

            for (Group g : groups) {
                for (String agent : g.agents()) {
                    if ("*".equals(agent)) {
                        wildcardRules.addAll(g.rules());
                    } else if (!agent.isEmpty() && (uaLower.contains(agent) || productToken.equals(agent))) {
                        if (agent.length() > bestSpecificLen) {
                            bestSpecificLen = agent.length();
                            specificRules.clear();
                            specificRules.addAll(g.rules());
                        } else if (agent.length() == bestSpecificLen) {
                            specificRules.addAll(g.rules());
                        }
                    }
                }
            }

            List<Rule> activeRules = !specificRules.isEmpty() ? specificRules : wildcardRules;
            if (activeRules.isEmpty()) {
                return true;
            }

            String pathAndQuery = "/";
            try {
                URI uri = UrlUtils.parseLenientUri(url);
                String rawPath = uri.getRawPath();
                String rawQuery = uri.getRawQuery();
                pathAndQuery = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
                if (rawQuery != null) {
                    pathAndQuery += "?" + rawQuery;
                }
            } catch (Exception ignored) {
            }

            // RFC 9309: quy tắc khớp dài nhất thắng; nếu bằng độ dài, Allow thắng Disallow
            Rule best = null;
            for (Rule r : activeRules) {
                if (r.matches(pathAndQuery)) {
                    if (best == null
                            || r.pattern().length() > best.pattern().length()
                            || (r.pattern().length() == best.pattern().length() && r.allow() && !best.allow())) {
                        best = r;
                    }
                }
            }
            return best == null || best.allow();
        }
    }
}
