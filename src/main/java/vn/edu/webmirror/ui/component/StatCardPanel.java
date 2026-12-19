package vn.edu.webmirror.ui.component;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;

/**
 * Thẻ hiển thị một chỉ số thống kê thời gian thực trong giao diện Swing.
 */
public final class StatCardPanel extends JPanel {
    private final JLabel valueLabel = new JLabel("0");

    public StatCardPanel(String title, String initialValue) {
        super(new BorderLayout(2, 2));
        setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(220, 224, 230)),
                new EmptyBorder(4, 8, 4, 8)
        ));
        JLabel titleLabel = new JLabel(title);
        titleLabel.setFont(titleLabel.getFont().deriveFont(11f));
        titleLabel.setForeground(new Color(100, 110, 125));
        valueLabel.setText(initialValue);
        valueLabel.setFont(valueLabel.getFont().deriveFont(Font.BOLD, 14f));
        add(titleLabel, BorderLayout.NORTH);
        add(valueLabel, BorderLayout.CENTER);
    }

    public void setValueText(String text) {
        valueLabel.setText(text);
    }

    public String getValueText() {
        return valueLabel.getText();
    }
}
