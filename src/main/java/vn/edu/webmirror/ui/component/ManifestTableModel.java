package vn.edu.webmirror.ui.component;

import vn.edu.webmirror.model.ManifestEntry;
import vn.edu.webmirror.storage.ManifestWriter;

import javax.swing.table.AbstractTableModel;
import java.util.List;

/**
 * TableModel cho bảng hiển thị danh sách URL / Manifest trong giao diện Swing.
 */
public final class ManifestTableModel extends AbstractTableModel {
    private final String[] cols = {
            "URL", "Loại", "Độ sâu", "Trạng thái", "HTTP", "Dung lượng", "Lần thử", "Đường dẫn cục bộ / Nguyên nhân"
    };
    private List<ManifestEntry> rows = List.of();

    public void setEntries(List<ManifestEntry> entries) {
        this.rows = entries != null ? entries : List.of();
        fireTableDataChanged();
    }

    @Override
    public int getRowCount() {
        return rows.size();
    }

    @Override
    public int getColumnCount() {
        return cols.length;
    }

    @Override
    public String getColumnName(int c) {
        return cols[c];
    }

    @Override
    public Object getValueAt(int r, int c) {
        ManifestEntry e = rows.get(r);
        return switch (c) {
            case 0 -> e.getNormalizedUrl();
            case 1 -> e.getResourceType();
            case 2 -> e.getDepth() != null ? e.getDepth() : "-";
            case 3 -> e.getStatus();
            case 4 -> e.getHttpStatus() != null ? e.getHttpStatus() : "-";
            case 5 -> ManifestWriter.formatBytes(e.getSizeBytes());
            case 6 -> e.getAttempts();
            case 7 -> e.getError() != null ? e.getError() : (e.getLocalPath() != null ? e.getLocalPath() : "");
            default -> "";
        };
    }
}
