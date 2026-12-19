package vn.edu.webmirror.parse;

import java.util.ArrayList;
import java.util.List;

/**
 * Phân tích thuộc tính HTML srcset theo đúng thuật toán đặc tả HTML.
 * Hỗ trợ URL chứa dấu phẩy (vd: /assets/img/banner-400,w.png 400w, /assets/img/banner-800,w.png 800w)
 * và bảo toàn descriptor (1x, 2x, 400w, 800w...).
 */
public final class SrcsetParser {
    private SrcsetParser() {}

    public record SrcsetCandidate(String url, String descriptor) {}

    public static List<SrcsetCandidate> parseSrcset(String value) {
        List<SrcsetCandidate> candidates = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return candidates;
        }
        int n = value.length();
        int i = 0;

        while (i < n) {
            // 1. Bỏ qua khoảng trắng và dấu phẩy thừa ở đầu
            while (i < n && (Character.isWhitespace(value.charAt(i)) || value.charAt(i) == ',')) {
                i++;
            }
            if (i >= n) break;

            // 2. Đọc URL cho tới khoảng trắng tiếp theo
            int urlStart = i;
            while (i < n && !Character.isWhitespace(value.charAt(i))) {
                i++;
            }
            String urlToken = value.substring(urlStart, i);

            // Nếu URL kết thúc bằng dấu phẩy -> dấu ngăn cách ứng viên (không có descriptor)
            if (urlToken.endsWith(",")) {
                int end = urlToken.length();
                while (end > 0 && urlToken.charAt(end - 1) == ',') {
                    end--;
                }
                String urlClean = urlToken.substring(0, end);
                if (!urlClean.isEmpty()) {
                    candidates.add(new SrcsetCandidate(urlClean, ""));
                }
                continue;
            }

            // 3. Đọc phần descriptor đến dấu phẩy kế tiếp (bỏ qua dấu phẩy trong ngoặc đơn)
            StringBuilder desc = new StringBuilder();
            boolean inParens = false;
            while (i < n) {
                char ch = value.charAt(i);
                if (ch == '(') {
                    inParens = true;
                    desc.append(ch);
                } else if (ch == ')') {
                    inParens = false;
                    desc.append(ch);
                } else if (ch == ',' && !inParens) {
                    i++;
                    break;
                } else {
                    desc.append(ch);
                }
                i++;
            }

            String descriptor = desc.toString().trim();
            if (!urlToken.isEmpty()) {
                candidates.add(new SrcsetCandidate(urlToken, descriptor));
            }
        }
        return candidates;
    }
}
