package vn.edu.webmirror.parse;

import com.helger.css.ECSSVersion;
import com.helger.css.decl.*;
import com.helger.css.decl.visit.CSSVisitor;
import com.helger.css.decl.visit.DefaultCSSUrlVisitor;
import com.helger.css.reader.CSSReader;
import com.helger.css.reader.CSSReaderDeclarationList;
import com.helger.css.reader.CSSReaderSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phân tích CSS chuẩn W3C bằng ph-css (AST/Visitor) để trích xuất @import và url(...).
 * Hỗ trợ stylesheet ngoài, thẻ &lt;style&gt;, thuộc tính style="..." (declaration list),
 * cũng như @media, @supports, @font-face lồng nhau.
 * Tự động fallback sang Regex chuẩn hóa nếu tệp CSS dùng cú pháp CSS4 mới mà ph-css chưa hỗ trợ.
 */
public final class CssParserUtil {
    public static final Pattern CSS_IMPORT_PATTERN = Pattern.compile(
            "@import\\s*(?:url\\(\\s*)?(?:\"([^\"]+)\"|'([^']+)'|([^)\\s;'\"]+))\\s*\\)?",
            Pattern.CASE_INSENSITIVE
    );
    public static final Pattern CSS_URL_PATTERN = Pattern.compile(
            "url\\(\\s*(?:\"([^\"]+)\"|'([^']+)'|([^)'\"\\s]+))\\s*\\)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CSS_COMMENT_PATTERN = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);

    private CssParserUtil() {}

    public record CssReference(String url, String kind) {} // kind: "import" | "url"

    public static CSSReaderSettings createReaderSettings() {
        return new CSSReaderSettings()
                .setCSSVersion(ECSSVersion.CSS30)
                .setUseSourceLocation(false);
    }

    public static List<CssReference> extractCssReferences(String cssText, boolean isDeclarationList) {
        List<CssReference> refs = new ArrayList<>();
        if (cssText == null || cssText.isBlank()) {
            return refs;
        }

        if (isDeclarationList) {
            CSSDeclarationList declList = CSSReaderDeclarationList.readFromString(cssText, createReaderSettings());
            if (declList == null) {
                extractWithRegexFallback(cssText, true, refs);
                return refs;
            }
            CSSVisitor.visitAllDeclarationUrls(declList, new DefaultCSSUrlVisitor() {
                @Override
                public void onUrlDeclaration(
                        ICSSTopLevelRule topLevelRule,
                        CSSDeclaration declaration,
                        CSSExpressionMemberTermURI uri
                ) {
                    String val = uri.getURIString();
                    if (val != null && !val.isBlank()) {
                        refs.add(new CssReference(val.trim(), "url"));
                    }
                }
            });
            return refs;
        }

        CascadingStyleSheet sheet = CSSReader.readFromStringReader(cssText, createReaderSettings());
        if (sheet == null) {
            extractWithRegexFallback(cssText, false, refs);
            return refs;
        }
        CSSVisitor.visitCSSUrl(sheet, new DefaultCSSUrlVisitor() {
            @Override
            public void onImport(CSSImportRule importRule) {
                String loc = importRule.getLocationString();
                if (loc != null && !loc.isBlank()) {
                    refs.add(new CssReference(loc.trim(), "import"));
                }
            }

            @Override
            public void onUrlDeclaration(
                    ICSSTopLevelRule topLevelRule,
                    CSSDeclaration declaration,
                    CSSExpressionMemberTermURI uri
            ) {
                String val = uri.getURIString();
                if (val != null && !val.isBlank()) {
                    refs.add(new CssReference(val.trim(), "url"));
                }
            }
        });
        return refs;
    }

    private static void extractWithRegexFallback(String cssText, boolean isDeclarationList, List<CssReference> refs) {
        String noComments = CSS_COMMENT_PATTERN.matcher(cssText).replaceAll("");
        if (!isDeclarationList) {
            Matcher imp = CSS_IMPORT_PATTERN.matcher(noComments);
            while (imp.find()) {
                String u = imp.group(1) != null ? imp.group(1) : (imp.group(2) != null ? imp.group(2) : imp.group(3));
                if (u != null && !u.isBlank()) {
                    refs.add(new CssReference(u.trim(), "import"));
                }
            }
        }
        Matcher urlM = CSS_URL_PATTERN.matcher(noComments);
        while (urlM.find()) {
            String u = urlM.group(1) != null ? urlM.group(1) : (urlM.group(2) != null ? urlM.group(2) : urlM.group(3));
            if (u != null && !u.isBlank()) {
                refs.add(new CssReference(u.trim(), "url"));
            }
        }
    }
}
