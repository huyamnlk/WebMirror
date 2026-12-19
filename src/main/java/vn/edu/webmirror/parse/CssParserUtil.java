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

/**
 * Phân tích CSS chuẩn W3C bằng ph-css (AST/Visitor) để trích xuất @import và url(...).
 * Hỗ trợ stylesheet ngoài, thẻ &lt;style&gt;, thuộc tính style="..." (declaration list),
 * cũng như @media, @supports, @font-face lồng nhau.
 */
public final class CssParserUtil {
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
}
