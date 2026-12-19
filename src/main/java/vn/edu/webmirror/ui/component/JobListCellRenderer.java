package vn.edu.webmirror.ui.component;

import vn.edu.webmirror.model.JobModels.JobRecord;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.util.Map;

/**
 * Renderer hiển thị từng mục tác vụ trong danh sách JList của giao diện Swing.
 */
public final class JobListCellRenderer extends DefaultListCellRenderer {
    public static final Map<String, String> PHASE_LABELS = Map.ofEntries(
            Map.entry("initializing", "Khởi tạo"),
            Map.entry("crawl_html", "Thu thập HTML (BFS)"),
            Map.entry("crawl_assets", "Tải tài nguyên"),
            Map.entry("rewrite", "Viết lại liên kết"),
            Map.entry("completed", "Đã tải xong"),
            Map.entry("stopped", "Đã tạm dừng"),
            Map.entry("stopping", "Đang dừng an toàn"),
            Map.entry("verify_offline", "Kiểm chứng offline"),
            Map.entry("verified", "Đã kiểm chứng offline"),
            Map.entry("failed", "Thất bại")
    );

    @Override
    public Component getListCellRendererComponent(
            JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus
    ) {
        JLabel lbl = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
        if (value instanceof JobRecord j) {
            String ph = PHASE_LABELS.getOrDefault(j.phase, j.phase);
            lbl.setText("<html><b>" + escapeHtml(j.mirrorName) + "</b> [" + escapeHtml(j.status) + "]<br>"
                    + "<span style='font-size:10px;color:gray'>" + escapeHtml(j.startUrl) + " • " + escapeHtml(ph) + "</span></html>");
            lbl.setBorder(new EmptyBorder(4, 6, 4, 6));
        }
        return lbl;
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
