package vn.edu.webmirror.ui.view;

import vn.edu.webmirror.api.WebMirrorApiServer;
import vn.edu.webmirror.model.JobModels.*;
import vn.edu.webmirror.model.ManifestData;
import vn.edu.webmirror.model.ManifestEntry;
import vn.edu.webmirror.model.ProgressEvent;
import vn.edu.webmirror.model.VerifyModels.*;
import vn.edu.webmirror.storage.ManifestWriter;
import vn.edu.webmirror.ui.component.JobListCellRenderer;
import vn.edu.webmirror.ui.component.ManifestTableModel;
import vn.edu.webmirror.ui.component.StatCardPanel;
import vn.edu.webmirror.ui.controller.MirrorUiController;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.List;

import static vn.edu.webmirror.ui.component.JobListCellRenderer.PHASE_LABELS;

/**
 * Cửa sổ giao diện desktop Java Swing cho WebMirror.
 * Tách biệt hoàn toàn View khỏi Controller/Client và không thực hiện tác vụ mạng trên EDT.
 */
public class WebMirrorFrame extends JFrame {
    private static final int MAX_UI_LOGS = 150;

    private final MirrorUiController controller;

    // Header
    private final JLabel sseStatusLabel = new JLabel("SSE: Chờ");
    private final JLabel serverInfoLabel = new JLabel();

    // Left: Form tạo tác vụ mới
    private final JTextField urlField = new JTextField("http://127.0.0.1:9000");
    private final JTextField mirrorNameField = new JTextField();
    private final JSpinner maxDepthSpinner = new JSpinner(new SpinnerNumberModel(2, 0, 5, 1));
    private final JSpinner concurrencySpinner = new JSpinner(new SpinnerNumberModel(4, 1, 16, 1));
    private final JSpinner timeoutSpinner = new JSpinner(new SpinnerNumberModel(15.0, 1.0, 120.0, 0.5));
    private final JSpinner retriesSpinner = new JSpinner(new SpinnerNumberModel(3, 0, 10, 1));
    private final JSpinner delaySpinner = new JSpinner(new SpinnerNumberModel(0.2, 0.0, 30.0, 0.1));
    private final JSpinner maxPagesSpinner = new JSpinner(new SpinnerNumberModel(100, 1, 1000, 10));
    private final JSpinner maxSizeMbSpinner = new JSpinner(new SpinnerNumberModel(10, 1, 100, 1));
    private final JTextField cdnHostsField = new JTextField();
    private final JCheckBox allowExternalAssetsCheck = new JCheckBox("Tự động tải ảnh & tài nguyên CDN", true);
    private final JCheckBox respectRobotsCheck = new JCheckBox("Tôn trọng robots.txt", true);
    private final JButton startBtn = new JButton("Bắt đầu thu thập");

    // Left: Danh sách tác vụ
    private final DefaultListModel<JobRecord> jobListModel = new DefaultListModel<>();
    private final JList<JobRecord> jobList = new JList<>(jobListModel);
    private final JButton refreshJobsBtn = new JButton("Làm mới");
    private final JButton selectDeleteBtn = new JButton("Chọn xóa...");
    private final JButton deleteAllBtn = new JButton("Xóa tất cả");

    // Right: Banner lỗi + Thông tin tác vụ
    private final JLabel errorBanner = new JLabel();
    private final JLabel jobTitleLabel = new JLabel("Chưa chọn tác vụ");
    private final JLabel jobSubtitleLabel = new JLabel("Hãy tạo tác vụ mới hoặc chọn tác vụ ở cột bên trái.");
    private final JLabel statusBadgeLabel = new JLabel("");
    private final JLabel phaseLabel = new JLabel("Giai đoạn: -");

    // Thống kê thực tế (StatCardPanel)
    private final StatCardPanel statDiscovered = new StatCardPanel("Đã tìm thấy", "0");
    private final StatCardPanel statProcessed = new StatCardPanel("Đã xử lý", "0");
    private final StatCardPanel statPendingInFlight = new StatCardPanel("Chờ / Đang tải", "0 / 0");
    private final StatCardPanel statHtmlAssets = new StatCardPanel("HTML / Tài nguyên", "0 / 0");
    private final StatCardPanel statDuplicates = new StatCardPanel("Trùng đã tránh", "0");
    private final StatCardPanel statFailedSkipped = new StatCardPanel("Lỗi / Bỏ qua", "0 / 0");
    private final StatCardPanel statBytes = new StatCardPanel("Dung lượng", "0 B");
    private final StatCardPanel statElapsed = new StatCardPanel("Thời gian", "-");

    // Nút điều khiển
    private final JButton stopBtn = new JButton("Dừng an toàn");
    private final JButton resumeBtn = new JButton("Tiếp tục (Resume)");
    private final JButton openMirrorBtn = new JButton("Mở bản sao local");
    private final JButton verifyBtn = new JButton("Kiểm chứng offline");
    private final JButton exportZipBtn = new JButton("Xuất ZIP");
    private final JButton saveMdBtn = new JButton("Lưu báo cáo MD");
    private final JButton saveJsonBtn = new JButton("Lưu báo cáo JSON");

    // Retry CDN panel
    private final JPanel retryPanel = new JPanel(new BorderLayout(8, 6));
    private final JTextArea missingAssetsArea = new JTextArea(3, 40);
    private final JTextField retryCdnField = new JTextField();
    private final JButton retryBtn = new JButton("Thử lại mục lỗi & Viết lại liên kết");

    // Tabs: Bảng URL/Manifest, Nhật ký SSE, Kiểm chứng Offline, Cây BFS
    private final JTextArea sseLogArea = new JTextArea();
    private final Deque<String> logLines = new ArrayDeque<>(MAX_UI_LOGS);

    private final JComboBox<String> statusFilterCombo = new JComboBox<>(
            new String[]{"Tất cả", "Thành công (downloaded)", "Thất bại (failed)", "Bỏ qua (skipped)", "Chuyển hướng (alias)"}
    );
    private final JTextField searchUrlField = new JTextField();
    private final ManifestTableModel manifestTableModel = new ManifestTableModel();
    private final JTable manifestTable = new JTable(manifestTableModel);
    private final JLabel manifestCountLabel = new JLabel("0 / 0 URL");

    private final JTextArea bfsTreeArea = new JTextArea();
    private final JTextArea verifyReportArea = new JTextArea();

    // State
    private String selectedJobId = null;
    private JobDetailDto currentDetail = null;
    private List<ManifestEntry> allEntries = List.of();
    private boolean busyAction = false;

    public WebMirrorFrame(String apiBaseUrl, WebMirrorApiServer ownedServer) {
        super("WebMirror 2.0 — Hệ thống Thu thập & Lưu trữ Website Tĩnh (Java Swing)");
        this.controller = new MirrorUiController(apiBaseUrl, ownedServer);

        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setSize(1320, 840);
        setMinimumSize(new Dimension(1080, 680));
        setLocationRelativeTo(null);

        initUi();
        wireEvents();
        updateControlStates();

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                controller.close();
            }
        });

        loadJobs(true);
    }

    private void initUi() {
        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(new EmptyBorder(10, 10, 10, 10));
        setContentPane(root);

        // Header
        JPanel header = new JPanel(new BorderLayout(10, 4));
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(210, 215, 222)),
                new EmptyBorder(4, 4, 8, 4)
        ));
        JLabel title = new JLabel("WebMirror — Hệ thống Thu thập & Lưu trữ Website Tĩnh (Java 21)");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 17f));
        JLabel subtitle = new JLabel("Đồ án Lập trình mạng • Client–Server • BFS đồng thời • SQLite Checkpoint • SSE • Kiểm chứng Offline 2 lớp");
        subtitle.setForeground(new Color(90, 100, 115));
        JPanel titleBox = new JPanel(new GridLayout(2, 1));
        titleBox.add(title);
        titleBox.add(subtitle);
        header.add(titleBox, BorderLayout.WEST);

        JPanel rightHeader = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 4));
        String mode = controller.hasOwnedServer() ? "Server tích hợp: " : "Server độc lập: ";
        serverInfoLabel.setText(mode + controller.getApiBaseUrl());
        serverInfoLabel.setForeground(new Color(60, 80, 100));
        sseStatusLabel.setOpaque(true);
        sseStatusLabel.setBackground(new Color(230, 240, 255));
        sseStatusLabel.setBorder(new EmptyBorder(4, 8, 4, 8));
        rightHeader.add(serverInfoLabel);
        rightHeader.add(sseStatusLabel);
        header.add(rightHeader, BorderLayout.EAST);
        root.add(header, BorderLayout.NORTH);

        JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, buildLeftPanel(), buildRightPanel());
        splitPane.setDividerLocation(370);
        splitPane.setResizeWeight(0.28);
        root.add(splitPane, BorderLayout.CENTER);
    }

    private JPanel buildLeftPanel() {
        JPanel left = new JPanel(new BorderLayout(8, 8));

        JPanel formPanel = new JPanel(new GridBagLayout());
        formPanel.setBorder(new TitledBorder("Tạo tác vụ thu thập mới"));
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(3, 4, 3, 4);
        gc.fill = GridBagConstraints.HORIZONTAL;
        gc.weightx = 1.0;

        int row = 0;
        addLabeledRow(formPanel, gc, row++, "URL trang chủ:", urlField);
        addLabeledRow(formPanel, gc, row++, "Tên bản sao (tùy chọn):", mirrorNameField);

        JPanel gridParams = new JPanel(new GridLayout(4, 2, 6, 4));
        gridParams.add(labeledControl("Độ sâu tối đa (0–5):", maxDepthSpinner));
        gridParams.add(labeledControl("Đồng thời (1–16):", concurrencySpinner));
        gridParams.add(labeledControl("Timeout (giây):", timeoutSpinner));
        gridParams.add(labeledControl("Số lần retry:", retriesSpinner));
        gridParams.add(labeledControl("Delay/host (giây):", delaySpinner));
        gridParams.add(labeledControl("Giới hạn trang HTML:", maxPagesSpinner));
        gridParams.add(labeledControl("Giới hạn tệp (MiB):", maxSizeMbSpinner));
        gridParams.add(respectRobotsCheck);

        gc.gridx = 0;
        gc.gridy = row++;
        gc.gridwidth = 2;
        formPanel.add(gridParams, gc);

        gc.gridx = 0;
        gc.gridy = row++;
        gc.gridwidth = 2;
        allowExternalAssetsCheck.setToolTipText(
                "Tự động tải ảnh, CSS, JS, font từ mọi CDN ngoài (*). Bỏ chọn để chỉ tải theo CDN allowlist."
        );
        cdnHostsField.setEnabled(!allowExternalAssetsCheck.isSelected());
        cdnHostsField.setToolTipText("Nhập tên miền CDN cách nhau bởi dấu phẩy (hỗ trợ wildcard *.domain.com hoặc *)");
        formPanel.add(allowExternalAssetsCheck, gc);

        gc.gridwidth = 1;
        addLabeledRow(formPanel, gc, row++, "CDN allowlist (dấu phẩy):", cdnHostsField);

        gc.gridx = 0;
        gc.gridy = row;
        gc.gridwidth = 2;
        startBtn.setFont(startBtn.getFont().deriveFont(Font.BOLD));
        formPanel.add(startBtn, gc);

        left.add(formPanel, BorderLayout.NORTH);

        JPanel listPanel = new JPanel(new BorderLayout(4, 4));
        listPanel.setBorder(new TitledBorder("Lịch sử tác vụ"));
        jobList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        jobList.setCellRenderer(new JobListCellRenderer());
        listPanel.add(new JScrollPane(jobList), BorderLayout.CENTER);

        JPanel listActions = new JPanel(new GridLayout(1, 3, 4, 0));
        selectDeleteBtn.setToolTipText("Chọn chính xác từng tác vụ muốn xóa tận gốc và giữ lại các tác vụ khác");
        deleteAllBtn.setToolTipText("Xóa sạch toàn bộ lịch sử tác vụ, thư mục bản sao trong var/mirrors và tệp ZIP");
        deleteAllBtn.setForeground(new Color(185, 28, 28));
        listActions.add(refreshJobsBtn);
        listActions.add(selectDeleteBtn);
        listActions.add(deleteAllBtn);
        listPanel.add(listActions, BorderLayout.SOUTH);

        left.add(listPanel, BorderLayout.CENTER);
        return left;
    }

    private JPanel buildRightPanel() {
        JPanel right = new JPanel(new BorderLayout(8, 8));

        JPanel topBox = new JPanel();
        topBox.setLayout(new BoxLayout(topBox, BoxLayout.Y_AXIS));

        errorBanner.setOpaque(true);
        errorBanner.setBackground(new Color(254, 226, 226));
        errorBanner.setForeground(new Color(153, 27, 27));
        errorBanner.setBorder(new EmptyBorder(6, 10, 6, 10));
        errorBanner.setVisible(false);
        errorBanner.setAlignmentX(Component.LEFT_ALIGNMENT);
        topBox.add(errorBanner);

        JPanel infoCard = new JPanel(new BorderLayout(8, 6));
        infoCard.setBorder(new TitledBorder("Chi tiết tác vụ"));
        infoCard.setAlignmentX(Component.LEFT_ALIGNMENT);

        JPanel titleRow = new JPanel(new BorderLayout(8, 2));
        jobTitleLabel.setFont(jobTitleLabel.getFont().deriveFont(Font.BOLD, 15f));
        jobSubtitleLabel.setForeground(new Color(90, 100, 115));
        JPanel leftTitle = new JPanel(new GridLayout(2, 1));
        leftTitle.add(jobTitleLabel);
        leftTitle.add(jobSubtitleLabel);
        titleRow.add(leftTitle, BorderLayout.CENTER);

        JPanel statusRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 2));
        statusBadgeLabel.setOpaque(true);
        statusBadgeLabel.setBorder(new EmptyBorder(3, 8, 3, 8));
        statusRight.add(phaseLabel);
        statusRight.add(statusBadgeLabel);
        titleRow.add(statusRight, BorderLayout.EAST);
        infoCard.add(titleRow, BorderLayout.NORTH);

        JPanel statsGrid = new JPanel(new GridLayout(2, 4, 6, 6));
        statsGrid.setBorder(new EmptyBorder(6, 0, 6, 0));
        statsGrid.add(statDiscovered);
        statsGrid.add(statProcessed);
        statsGrid.add(statPendingInFlight);
        statsGrid.add(statHtmlAssets);
        statsGrid.add(statDuplicates);
        statsGrid.add(statFailedSkipped);
        statsGrid.add(statBytes);
        statsGrid.add(statElapsed);
        infoCard.add(statsGrid, BorderLayout.CENTER);

        JPanel actionsRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        actionsRow.add(stopBtn);
        actionsRow.add(resumeBtn);
        actionsRow.add(openMirrorBtn);
        actionsRow.add(verifyBtn);
        actionsRow.add(exportZipBtn);
        actionsRow.add(saveMdBtn);
        actionsRow.add(saveJsonBtn);
        infoCard.add(actionsRow, BorderLayout.SOUTH);

        topBox.add(infoCard);

        retryPanel.setBorder(new TitledBorder("Cảnh báo tài nguyên lỗi / ngoài phạm vi CDN"));
        retryPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        missingAssetsArea.setEditable(false);
        missingAssetsArea.setLineWrap(true);
        missingAssetsArea.setWrapStyleWord(true);
        missingAssetsArea.setBackground(new Color(255, 251, 235));
        retryPanel.add(new JScrollPane(missingAssetsArea), BorderLayout.CENTER);
        JPanel retryControls = new JPanel(new BorderLayout(6, 4));
        retryControls.add(new JLabel("Bổ sung CDN allowlist:"), BorderLayout.WEST);
        retryControls.add(retryCdnField, BorderLayout.CENTER);
        retryControls.add(retryBtn, BorderLayout.EAST);
        retryPanel.add(retryControls, BorderLayout.SOUTH);
        retryPanel.setVisible(false);
        topBox.add(retryPanel);

        right.add(topBox, BorderLayout.NORTH);

        JTabbedPane tabs = new JTabbedPane();

        JPanel manifestTab = new JPanel(new BorderLayout(6, 6));
        JPanel filterBar = new JPanel(new BorderLayout(6, 4));
        JPanel filterLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        filterLeft.add(new JLabel("Lọc trạng thái:"));
        filterLeft.add(statusFilterCombo);
        filterLeft.add(manifestCountLabel);
        filterBar.add(filterLeft, BorderLayout.WEST);
        searchUrlField.setToolTipText("Tìm theo URL, loại tài nguyên hoặc nguyên nhân lỗi...");
        filterBar.add(searchUrlField, BorderLayout.CENTER);
        manifestTab.add(filterBar, BorderLayout.NORTH);

        manifestTable.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        manifestTable.setRowHeight(22);
        manifestTab.add(new JScrollPane(manifestTable), BorderLayout.CENTER);
        tabs.addTab("Bảng URL / Manifest", manifestTab);

        sseLogArea.setEditable(false);
        sseLogArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        tabs.addTab("Nhật ký thời gian thực (SSE)", new JScrollPane(sseLogArea));

        verifyReportArea.setEditable(false);
        verifyReportArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        verifyReportArea.setText("Chưa chạy kiểm chứng offline cho tác vụ này.");
        tabs.addTab("Kiểm chứng Offline", new JScrollPane(verifyReportArea));

        bfsTreeArea.setEditable(false);
        bfsTreeArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        tabs.addTab("Cây BFS (Độ sâu 0–2)", new JScrollPane(bfsTreeArea));

        right.add(tabs, BorderLayout.CENTER);
        return right;
    }

    private void wireEvents() {
        allowExternalAssetsCheck.addActionListener(e ->
                cdnHostsField.setEnabled(!allowExternalAssetsCheck.isSelected())
        );
        startBtn.addActionListener(e -> handleCreateJob());
        refreshJobsBtn.addActionListener(e -> loadJobs(false));
        selectDeleteBtn.addActionListener(e -> handleSelectiveDeleteDialog());
        deleteAllBtn.addActionListener(e -> handleDeleteAllJobs());
        jobList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                JobRecord sel = jobList.getSelectedValue();
                if (sel != null && !sel.jobId.equals(selectedJobId)) {
                    selectJob(sel.jobId);
                }
            }
        });

        stopBtn.addActionListener(e -> {
            if (selectedJobId == null) return;
            clearError();
            setBusy(true);
            controller.stopJobAsync(selectedJobId, this::onControlSuccess, this::onControlError);
        });
        resumeBtn.addActionListener(e -> {
            if (selectedJobId == null) return;
            clearError();
            setBusy(true);
            controller.resumeJobAsync(selectedJobId, this::onControlSuccess, this::onControlError);
        });
        retryBtn.addActionListener(e -> {
            if (selectedJobId == null) return;
            clearError();
            setBusy(true);
            List<String> hosts = parseCommaHosts(retryCdnField.getText());
            controller.retryFailedAsync(selectedJobId, hosts, this::onControlSuccess, this::onControlError);
        });
        openMirrorBtn.addActionListener(e -> handleOpenMirror());
        verifyBtn.addActionListener(e -> handleVerify());
        exportZipBtn.addActionListener(e -> handleExportZip());
        saveMdBtn.addActionListener(e -> handleSaveReport("md"));
        saveJsonBtn.addActionListener(e -> handleSaveReport("json"));

        statusFilterCombo.addActionListener(e -> applyManifestFilter());
        searchUrlField.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { applyManifestFilter(); }
            @Override public void removeUpdate(DocumentEvent e) { applyManifestFilter(); }
            @Override public void changedUpdate(DocumentEvent e) { applyManifestFilter(); }
        });
    }

    private void onControlSuccess() {
        setBusy(false);
        loadJobDetail(selectedJobId);
        loadJobs(false);
    }

    private void onControlError(String msg) {
        setBusy(false);
        showError(msg);
    }

    private void handleCreateJob() {
        String url = urlField.getText().trim();
        if (url.isEmpty()) {
            showError("Vui lòng nhập URL trang chủ (http:// hoặc https://).");
            return;
        }
        CreateJobRequest req = new CreateJobRequest();
        req.url = url;
        req.mirrorName = mirrorNameField.getText().trim().isEmpty() ? null : mirrorNameField.getText().trim();
        req.maxDepth = ((Number) maxDepthSpinner.getValue()).intValue();
        req.concurrency = ((Number) concurrencySpinner.getValue()).intValue();
        req.timeout = ((Number) timeoutSpinner.getValue()).doubleValue();
        req.retries = ((Number) retriesSpinner.getValue()).intValue();
        req.delay = ((Number) delaySpinner.getValue()).doubleValue();
        req.maxPages = ((Number) maxPagesSpinner.getValue()).intValue();
        req.maxSizeBytes = ((Number) maxSizeMbSpinner.getValue()).longValue() * 1024L * 1024L;
        req.allowedAssetHosts = allowExternalAssetsCheck.isSelected()
                ? List.of("*")
                : parseCommaHosts(cdnHostsField.getText());
        req.respectRobots = respectRobotsCheck.isSelected();

        clearError();
        setBusy(true);
        controller.createJobAsync(req, created -> {
            setBusy(false);
            loadJobs(false);
            selectJob(created.jobId);
        }, this::onControlError);
    }

    private void loadJobs(boolean selectFirstIfNone) {
        controller.fetchJobsAsync(jobs -> {
            clearError();
            String prevSelected = selectedJobId;
            jobListModel.clear();
            int selIdx = -1;
            for (int i = 0; i < jobs.size(); i++) {
                jobListModel.addElement(jobs.get(i));
                if (jobs.get(i).jobId.equals(prevSelected)) {
                    selIdx = i;
                }
            }
            if (selIdx >= 0) {
                jobList.setSelectedIndex(selIdx);
                JobRecord refreshed = jobs.get(selIdx);
                if (currentDetail == null
                        || !Objects.equals(currentDetail.status, refreshed.status)
                        || !Objects.equals(currentDetail.phase, refreshed.phase)) {
                    loadJobDetail(prevSelected);
                }
            } else if (selectFirstIfNone && !jobs.isEmpty()) {
                jobList.setSelectedIndex(0);
                selectJob(jobs.get(0).jobId);
            } else if (jobs.isEmpty()) {
                resetDetailView();
            }
            updateControlStates();
        }, this::showError);
    }

    private void selectJob(String jobId) {
        this.selectedJobId = jobId;
        logLines.clear();
        sseLogArea.setText("");
        retryCdnField.setText("");
        loadJobDetail(jobId);

        controller.subscribeJobEvents(
                jobId,
                ev -> handleSseEvent(jobId, ev),
                this::updateSseBadge
        );
    }

    private void loadJobDetail(String jobId) {
        if (jobId == null) return;
        controller.fetchJobDetailAsync(jobId, detail -> {
            if (!jobId.equals(selectedJobId)) return;
            applyJobDetail(detail);
        });
    }

    private void applyJobDetail(JobDetailDto detail) {
        this.currentDetail = detail;
        jobTitleLabel.setText(detail.mirrorName);
        jobSubtitleLabel.setText("URL: " + detail.startUrl + "  •  Thư mục: " + detail.outputDir);
        statusBadgeLabel.setText(detail.status);
        styleStatusBadge(detail.status);
        phaseLabel.setText("Giai đoạn: " + PHASE_LABELS.getOrDefault(detail.phase, detail.phase));

        if (detail.error != null && !detail.error.isBlank()) {
            showError("Lỗi tác vụ: " + detail.error);
        } else {
            clearError();
        }

        ManifestData manifest = detail.manifest;
        this.allEntries = (manifest != null && manifest.entries != null) ? manifest.entries : List.of();
        applyManifestFilter();
        updateBfsTree(manifest);
        updateVerifyReport(detail.verifyReport);

        if (detail.latestProgress != null) {
            applyProgressStats(detail.latestProgress);
            if (manifest != null && manifest.summary != null && manifest.summary.elapsedSeconds > 0) {
                statElapsed.setValueText(manifest.summary.elapsedSeconds + "s");
            } else if (detail.summary != null && detail.summary.get("elapsed_seconds") != null) {
                statElapsed.setValueText(detail.summary.get("elapsed_seconds") + "s");
            } else {
                statElapsed.setValueText("-");
            }
        } else if (manifest != null && manifest.summary != null) {
            ManifestData.ManifestSummary s = manifest.summary;
            statDiscovered.setValueText(String.valueOf(allEntries.size()));
            statProcessed.setValueText(String.valueOf(allEntries.size()));
            statPendingInFlight.setValueText("0 / 0");
            statHtmlAssets.setValueText(s.htmlDownloaded + " / " + s.assetsDownloaded);
            statDuplicates.setValueText(String.valueOf(s.duplicatesSkipped));
            statFailedSkipped.setValueText(s.failedCount + " / " + s.skippedCount);
            statBytes.setValueText(ManifestWriter.formatBytes(s.totalBytes));
            statElapsed.setValueText(s.elapsedSeconds > 0 ? s.elapsedSeconds + "s" : "-");
        } else if (detail.summary != null && !detail.summary.isEmpty()) {
            statHtmlAssets.setValueText(detail.summary.getOrDefault("html_downloaded", 0)
                    + " / " + detail.summary.getOrDefault("assets_downloaded", 0));
            statDuplicates.setValueText(String.valueOf(detail.summary.getOrDefault("duplicates_skipped", 0)));
            statFailedSkipped.setValueText(detail.summary.getOrDefault("failed_count", 0)
                    + " / " + detail.summary.getOrDefault("skipped_count", 0));
            Object tb = detail.summary.get("total_bytes");
            statBytes.setValueText(tb instanceof Number n ? ManifestWriter.formatBytes(n.longValue()) : "0 B");
            Object el = detail.summary.get("elapsed_seconds");
            statElapsed.setValueText(el != null ? el + "s" : "-");
        }

        List<ManifestEntry> retryableOrSkippedAssets = allEntries.stream()
                .filter(e -> {
                    boolean isAsset = Set.of("css", "js", "image", "font").contains(e.getResourceType())
                            || ("failed".equals(e.getStatus()) && e.getDepth() == null);
                    if (!isAsset) return false;
                    if ("skipped".equals(e.getStatus())) return true;
                    if ("failed".equals(e.getStatus())) {
                        Integer code = e.getHttpStatus();
                        // Chỉ cảnh báo retry cho lỗi mạng tạm thời / timeout / 429 / 5xx;
                        // tài nguyên 404/410 chết từ máy chủ gốc đã được LinkRewriter trung hòa an toàn.
                        return code == null || code == 429 || code >= 500;
                    }
                    return false;
                })
                .toList();
        boolean isRunning = "running".equals(detail.status) || "stopping".equals(detail.status);
        boolean verifyPassed = detail.verifyReport != null && detail.verifyReport.passedOfflineAssets;
        boolean verifyFailed = detail.verifyReport != null && !detail.verifyReport.passedOfflineAssets;
        boolean hasUnmirroredCdn = allEntries.stream()
                .anyMatch(e -> "skipped".equals(e.getStatus())
                        && Set.of("css", "js", "image", "font").contains(e.getResourceType()));
        if (!isRunning && (verifyFailed || (!verifyPassed && !retryableOrSkippedAssets.isEmpty()) || hasUnmirroredCdn)) {
            StringBuilder sb = new StringBuilder();
            if (!retryableOrSkippedAssets.isEmpty()) {
                sb.append("Có ").append(retryableOrSkippedAssets.size())
                        .append(" tài nguyên (CSS/JS/ảnh/font) lỗi mạng tạm thời hoặc ngoài phạm vi CDN:\n");
                for (int i = 0; i < Math.min(5, retryableOrSkippedAssets.size()); i++) {
                    ManifestEntry item = retryableOrSkippedAssets.get(i);
                    sb.append(" • [").append(item.getResourceType()).append("] ").append(item.getNormalizedUrl())
                            .append(" — ").append(item.getError() != null ? item.getError() : item.getStatus());
                    if (item.getReferencedBy() != null && !item.getReferencedBy().isEmpty()) {
                        sb.append(" (từ: ").append(item.getReferencedBy().get(0)).append(")");
                    }
                    sb.append('\n');
                }
            }
            if (verifyFailed) {
                sb.append("Bản sao chưa đạt kiểm chứng offline — bấm 'Thử lại mục lỗi & Viết lại liên kết' (kèm '*' ở ô CDN nếu cần tải mọi CDN) rồi chạy lại 'Kiểm chứng offline'.");
            }
            missingAssetsArea.setText(sb.toString().trim());
            if (retryCdnField.getText().isBlank()
                    && manifest != null && manifest.summary != null
                    && manifest.summary.suggestedAllowAssetHosts != null
                    && !manifest.summary.suggestedAllowAssetHosts.isEmpty()) {
                retryCdnField.setText(String.join(", ", manifest.summary.suggestedAllowAssetHosts));
            }
            retryPanel.setVisible(true);
        } else {
            retryPanel.setVisible(false);
        }

        updateControlStates();
    }

    private void handleSseEvent(String jobId, ProgressEvent ev) {
        if (!jobId.equals(selectedJobId)) return;
        applyProgressStats(ev);
        if (ev.phase != null) {
            phaseLabel.setText("Giai đoạn: " + PHASE_LABELS.getOrDefault(ev.phase, ev.phase));
        }
        if (ev.message != null && !ev.message.isBlank()) {
            String ph = PHASE_LABELS.getOrDefault(ev.phase, ev.phase != null ? ev.phase : "");
            appendLog("[" + ph + "] " + ev.message);
        }
        if ("completed".equals(ev.type) || "stopped".equals(ev.type)
                || "verified".equals(ev.type) || "error".equals(ev.type) || "phase".equals(ev.type)) {
            loadJobDetail(jobId);
            loadJobs(false);
        }
    }

    private void applyProgressStats(ProgressEvent ev) {
        if (ev.discovered != null) statDiscovered.setValueText(String.valueOf(ev.discovered));
        if (ev.processed != null) statProcessed.setValueText(String.valueOf(ev.processed));
        if (ev.pending != null || ev.inFlight != null) {
            statPendingInFlight.setValueText((ev.pending != null ? ev.pending : 0) + " / " + (ev.inFlight != null ? ev.inFlight : 0));
        }
        if (ev.htmlDownloaded != null || ev.assetsDownloaded != null) {
            statHtmlAssets.setValueText((ev.htmlDownloaded != null ? ev.htmlDownloaded : 0)
                    + " / " + (ev.assetsDownloaded != null ? ev.assetsDownloaded : 0));
        }
        if (ev.duplicatesSkipped != null) statDuplicates.setValueText(String.valueOf(ev.duplicatesSkipped));
        if (ev.failedCount != null || ev.skippedCount != null) {
            statFailedSkipped.setValueText((ev.failedCount != null ? ev.failedCount : 0)
                    + " / " + (ev.skippedCount != null ? ev.skippedCount : 0));
        }
        if (ev.totalBytes != null) statBytes.setValueText(ManifestWriter.formatBytes(ev.totalBytes));
    }

    private void appendLog(String line) {
        if (logLines.size() >= MAX_UI_LOGS) {
            logLines.pollFirst();
        }
        logLines.addLast(line);
        sseLogArea.setText(String.join("\n", logLines));
        sseLogArea.setCaretPosition(sseLogArea.getDocument().getLength());
    }

    private void updateSseBadge(String state) {
        switch (state) {
            case "connected" -> {
                sseStatusLabel.setText("SSE: Đã kết nối");
                sseStatusLabel.setBackground(new Color(220, 252, 231));
            }
            case "reconnecting" -> {
                sseStatusLabel.setText("SSE: Đang kết nối lại...");
                sseStatusLabel.setBackground(new Color(254, 243, 199));
            }
            default -> {
                sseStatusLabel.setText("SSE: Chờ");
                sseStatusLabel.setBackground(new Color(230, 240, 255));
            }
        }
    }

    private void updateControlStates() {
        boolean hasJob = currentDetail != null;
        boolean isRunning = hasJob && ("running".equals(currentDetail.status) || "stopping".equals(currentDetail.status));
        boolean isStopped = hasJob && "stopped".equals(currentDetail.status);

        startBtn.setEnabled(!busyAction);
        refreshJobsBtn.setEnabled(!busyAction);
        selectDeleteBtn.setEnabled(!busyAction && !jobListModel.isEmpty());
        deleteAllBtn.setEnabled(!busyAction && !jobListModel.isEmpty());
        stopBtn.setEnabled(hasJob && isRunning && !busyAction);
        resumeBtn.setEnabled(hasJob && isStopped && !busyAction);
        openMirrorBtn.setEnabled(hasJob && !isRunning && !busyAction);
        verifyBtn.setEnabled(hasJob && !isRunning && !busyAction);
        exportZipBtn.setEnabled(hasJob && !isRunning && !busyAction);
        saveMdBtn.setEnabled(hasJob && !isRunning && !busyAction);
        saveJsonBtn.setEnabled(hasJob && !isRunning && !busyAction);
        retryBtn.setEnabled(hasJob && !isRunning && !busyAction);
    }

    private void handleOpenMirror() {
        if (selectedJobId == null) return;
        clearError();
        setBusy(true);
        controller.openMirrorAsync(selectedJobId, mirrorUrl -> {
            setBusy(false);
            try {
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    Desktop.getDesktop().browse(URI.create(mirrorUrl));
                } else {
                    JOptionPane.showMessageDialog(this, "Mở trình duyệt tới: " + mirrorUrl,
                            "Bản sao cục bộ", JOptionPane.INFORMATION_MESSAGE);
                }
            } catch (Exception openEx) {
                JOptionPane.showMessageDialog(this,
                        "Server bản sao đang chạy tại:\n" + mirrorUrl,
                        "Mở bản sao cục bộ", JOptionPane.INFORMATION_MESSAGE);
            }
            loadJobDetail(selectedJobId);
        }, this::onControlError);
    }

    private void handleVerify() {
        if (selectedJobId == null) return;
        int choice = JOptionPane.showOptionDialog(
                this,
                "Chọn chế độ kiểm chứng bản sao offline:",
                "Kiểm chứng Offline",
                JOptionPane.YES_NO_CANCEL_OPTION,
                JOptionPane.QUESTION_MESSAGE,
                null,
                new Object[]{"Đầy đủ (Tĩnh + Playwright)", "Chỉ kiểm tra tĩnh (nhanh)", "Hủy"},
                "Đầy đủ (Tĩnh + Playwright)"
        );
        if (choice == 2 || choice == JOptionPane.CLOSED_OPTION) return;
        boolean runBrowser = (choice == 0);
        clearError();
        setBusy(true);
        controller.verifyJobAsync(selectedJobId, runBrowser, 15, this::onControlSuccess, this::onControlError);
    }

    private void handleExportZip() {
        if (selectedJobId == null || currentDetail == null) return;
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new File(currentDetail.mirrorName + ".zip"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path dest = fc.getSelectedFile().toPath();

        setBusy(true);
        controller.exportZipAsync(selectedJobId, dest, () -> {
            setBusy(false);
            JOptionPane.showMessageDialog(this, "Đã xuất tệp ZIP sạch tại:\n" + dest,
                    "Xuất ZIP thành công", JOptionPane.INFORMATION_MESSAGE);
        }, this::onControlError);
    }

    private void handleSaveReport(String format) {
        if (selectedJobId == null || currentDetail == null) return;
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new File(currentDetail.mirrorName + "_report." + format));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path dest = fc.getSelectedFile().toPath();

        setBusy(true);
        controller.saveReportAsync(selectedJobId, format, dest, () -> {
            setBusy(false);
            JOptionPane.showMessageDialog(this, "Đã lưu báo cáo tại:\n" + dest,
                    "Lưu báo cáo thành công", JOptionPane.INFORMATION_MESSAGE);
        }, this::onControlError);
    }

    private void handleSelectiveDeleteDialog() {
        if (jobListModel.isEmpty()) return;

        List<JobRecord> jobs = new ArrayList<>();
        for (int i = 0; i < jobListModel.size(); i++) {
            jobs.add(jobListModel.getElementAt(i));
        }

        JDialog dialog = new JDialog(this, "Chọn tác vụ cần xóa tận gốc", true);
        dialog.setLayout(new BorderLayout(10, 10));
        dialog.setSize(660, 440);
        dialog.setLocationRelativeTo(this);

        JLabel hintLabel = new JLabel(
                "<html>Tích chọn các tác vụ bạn muốn <b>XÓA VĨNH VIỄN</b> (bỏ tích để giữ lại). "
                        + "Thao tác xóa sẽ dọn sạch lịch sử SQLite, thư mục bản sao trong <code>var/mirrors</code> và tệp ZIP.</html>"
        );
        hintLabel.setBorder(new EmptyBorder(10, 12, 4, 12));
        dialog.add(hintLabel, BorderLayout.NORTH);

        JPanel checkListPanel = new JPanel();
        checkListPanel.setLayout(new BoxLayout(checkListPanel, BoxLayout.Y_AXIS));
        checkListPanel.setBorder(new EmptyBorder(6, 10, 6, 10));

        Map<JCheckBox, JobRecord> checkMap = new LinkedHashMap<>();
        JLabel countLabel = new JLabel();

        Runnable updateCount = () -> {
            long sel = checkMap.keySet().stream().filter(JCheckBox::isSelected).count();
            long keep = jobs.size() - sel;
            countLabel.setText("Đã chọn xóa: " + sel + " tác vụ  •  Giữ lại: " + keep + " tác vụ");
        };

        for (JobRecord job : jobs) {
            boolean running = "running".equals(job.status) || "stopping".equals(job.status);
            String sizeText = "";
            if (job.summary != null && job.summary.get("total_bytes") instanceof Number n && n.longValue() > 0) {
                sizeText = " • " + ManifestWriter.formatBytes(n.longValue());
            }
            String label = job.mirrorName + "  [" + job.status + "]" + sizeText + "  —  " + job.startUrl;
            JCheckBox cb = new JCheckBox(label);
            cb.setAlignmentX(Component.LEFT_ALIGNMENT);
            cb.setBorder(new EmptyBorder(4, 2, 4, 2));
            if (running) {
                cb.setEnabled(false);
                cb.setToolTipText("Tác vụ đang chạy — hãy bấm 'Dừng an toàn' trước khi xóa.");
            } else if (job.jobId.equals(selectedJobId)) {
                cb.setSelected(true);
            }
            cb.addActionListener(e -> updateCount.run());
            checkMap.put(cb, job);
            checkListPanel.add(cb);
        }
        updateCount.run();

        dialog.add(new JScrollPane(checkListPanel), BorderLayout.CENTER);

        JPanel bottom = new JPanel(new BorderLayout(8, 6));
        bottom.setBorder(new EmptyBorder(4, 12, 10, 12));
        bottom.add(countLabel, BorderLayout.NORTH);

        JPanel leftBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        JButton selectAllCbBtn = new JButton("Chọn tất cả");
        JButton clearAllCbBtn = new JButton("Bỏ chọn hết");
        selectAllCbBtn.addActionListener(e -> {
            checkMap.keySet().stream().filter(JCheckBox::isEnabled).forEach(cb -> cb.setSelected(true));
            updateCount.run();
        });
        clearAllCbBtn.addActionListener(e -> {
            checkMap.keySet().forEach(cb -> cb.setSelected(false));
            updateCount.run();
        });
        leftBtns.add(selectAllCbBtn);
        leftBtns.add(clearAllCbBtn);

        JPanel rightBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        JButton cancelBtn = new JButton("Hủy");
        JButton confirmDeleteBtn = new JButton("Xóa tận gốc mục đã chọn");
        confirmDeleteBtn.setForeground(new Color(185, 28, 28));
        confirmDeleteBtn.setFont(confirmDeleteBtn.getFont().deriveFont(Font.BOLD));

        cancelBtn.addActionListener(e -> dialog.dispose());
        confirmDeleteBtn.addActionListener(e -> {
            List<String> idsToDelete = new ArrayList<>();
            for (Map.Entry<JCheckBox, JobRecord> en : checkMap.entrySet()) {
                if (en.getKey().isSelected()) {
                    idsToDelete.add(en.getValue().jobId);
                }
            }
            if (idsToDelete.isEmpty()) {
                JOptionPane.showMessageDialog(dialog, "Bạn chưa chọn tác vụ nào để xóa.",
                        "Chưa chọn tác vụ", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            int confirm = JOptionPane.showConfirmDialog(
                    dialog,
                    "Xác nhận XÓA TẬN GỐC " + idsToDelete.size() + " tác vụ đã chọn?\n"
                            + "Toàn bộ dữ liệu HTML/CSS/ảnh/checkpoint của các tác vụ này sẽ bị xóa vĩnh viễn khỏi ổ đĩa.",
                    "Xác nhận xóa vĩnh viễn",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE
            );
            if (confirm != JOptionPane.YES_OPTION) return;
            dialog.dispose();
            executeDeleteJobs(idsToDelete, false);
        });

        rightBtns.add(cancelBtn);
        rightBtns.add(confirmDeleteBtn);
        bottom.add(leftBtns, BorderLayout.WEST);
        bottom.add(rightBtns, BorderLayout.EAST);
        dialog.add(bottom, BorderLayout.SOUTH);

        dialog.setVisible(true);
    }

    private void handleDeleteAllJobs() {
        if (jobListModel.isEmpty()) return;
        int total = jobListModel.size();
        int confirm = JOptionPane.showConfirmDialog(
                this,
                "Bạn có chắc chắn muốn XÓA SẠCH TẤT CẢ " + total + " tác vụ trong lịch sử?\n"
                        + "• Xóa toàn bộ bản ghi trong var/data/jobs.sqlite\n"
                        + "• Xóa tận gốc toàn bộ thư mục bản sao trong var/mirrors\n"
                        + "• Xóa toàn bộ tệp ZIP trong var/exports\n"
                        + "(Các tác vụ đang chạy sẽ được bỏ qua.)",
                "Xác nhận xóa sạch toàn bộ",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE
        );
        if (confirm != JOptionPane.YES_OPTION) return;
        executeDeleteJobs(List.of(), true);
    }

    private void executeDeleteJobs(List<String> jobIds, boolean deleteAll) {
        clearError();
        if (deleteAll || (selectedJobId != null && jobIds.contains(selectedJobId))) {
            controller.closeActiveSse();
            selectedJobId = null;
            currentDetail = null;
        }
        setBusy(true);
        controller.deleteJobsAsync(jobIds, deleteAll, res -> {
            setBusy(false);
            int deletedCount = res.get("deleted_count") instanceof Number n ? n.intValue() : 0;
            long freedBytes = res.get("freed_bytes") instanceof Number n ? n.longValue() : 0L;
            int skippedRunning = (res.get("skipped_running_ids") instanceof List<?> l) ? l.size() : 0;

            if (selectedJobId == null) {
                resetDetailView();
            }
            loadJobs(true);

            StringBuilder msg = new StringBuilder();
            msg.append("Đã xóa tận gốc ").append(deletedCount).append(" tác vụ.\n");
            msg.append("Dung lượng ổ đĩa đã giải phóng: ").append(ManifestWriter.formatBytes(freedBytes));
            if (skippedRunning > 0) {
                msg.append("\n(Đã bỏ qua ").append(skippedRunning).append(" tác vụ đang chạy.)");
            }
            JOptionPane.showMessageDialog(this, msg.toString(),
                    "Dọn dẹp hoàn tất", JOptionPane.INFORMATION_MESSAGE);
        }, this::onControlError);
    }

    private void resetDetailView() {
        controller.closeActiveSse();
        selectedJobId = null;
        currentDetail = null;
        allEntries = List.of();
        logLines.clear();
        sseLogArea.setText("");
        manifestTableModel.setEntries(List.of());
        manifestCountLabel.setText("0 / 0 URL");
        bfsTreeArea.setText("Chưa có dữ liệu manifest.");
        verifyReportArea.setText("Chưa chọn tác vụ nào.");
        jobTitleLabel.setText("Chưa chọn tác vụ");
        jobSubtitleLabel.setText("Hãy tạo tác vụ mới hoặc chọn tác vụ ở cột bên trái.");
        statusBadgeLabel.setText("");
        phaseLabel.setText("Giai đoạn: -");
        statDiscovered.setValueText("0");
        statProcessed.setValueText("0");
        statPendingInFlight.setValueText("0 / 0");
        statHtmlAssets.setValueText("0 / 0");
        statDuplicates.setValueText("0");
        statFailedSkipped.setValueText("0 / 0");
        statBytes.setValueText("0 B");
        statElapsed.setValueText("-");
        retryPanel.setVisible(false);
        updateSseBadge("idle");
        updateControlStates();
    }

    private void applyManifestFilter() {
        String filterSel = (String) statusFilterCombo.getSelectedItem();
        String wantedStatus = null;
        if (filterSel != null) {
            if (filterSel.contains("downloaded")) wantedStatus = "downloaded";
            else if (filterSel.contains("failed")) wantedStatus = "failed";
            else if (filterSel.contains("skipped")) wantedStatus = "skipped";
            else if (filterSel.contains("alias")) wantedStatus = "alias";
        }
        String q = searchUrlField.getText().trim().toLowerCase(Locale.ROOT);
        List<ManifestEntry> filtered = new ArrayList<>();
        for (ManifestEntry e : allEntries) {
            if (wantedStatus != null && !wantedStatus.equals(e.getStatus())) continue;
            if (!q.isEmpty()) {
                boolean match = (e.getNormalizedUrl() != null && e.getNormalizedUrl().toLowerCase(Locale.ROOT).contains(q))
                        || (e.getResourceType() != null && e.getResourceType().toLowerCase(Locale.ROOT).contains(q))
                        || (e.getError() != null && e.getError().toLowerCase(Locale.ROOT).contains(q))
                        || (e.getLocalPath() != null && e.getLocalPath().toLowerCase(Locale.ROOT).contains(q));
                if (!match) continue;
            }
            filtered.add(e);
        }
        manifestTableModel.setEntries(filtered);
        manifestCountLabel.setText(filtered.size() + " / " + allEntries.size() + " URL");
    }

    private void updateBfsTree(ManifestData manifest) {
        if (manifest == null) {
            bfsTreeArea.setText("Chưa có dữ liệu manifest.");
            return;
        }
        Map<Integer, List<ManifestEntry>> byDepth = new TreeMap<>();
        Map<Integer, Integer> skippedMaxPagesByDepth = new TreeMap<>();
        int maxD = Math.max(2, manifest.maxDepth);
        for (int d = 0; d <= maxD; d++) {
            byDepth.put(d, new ArrayList<>());
            skippedMaxPagesByDepth.put(d, 0);
        }
        for (ManifestEntry e : allEntries) {
            if ("html".equals(e.getResourceType()) && e.getDepth() != null) {
                if ("downloaded".equals(e.getStatus())) {
                    byDepth.computeIfAbsent(e.getDepth(), k -> new ArrayList<>()).add(e);
                } else if ("skipped".equals(e.getStatus())
                        && e.getError() != null
                        && e.getError().contains("giới hạn tối đa")) {
                    skippedMaxPagesByDepth.merge(e.getDepth(), 1, Integer::sum);
                }
            }
        }
        int edgeCount = manifest.linkGraph != null ? manifest.linkGraph.size() : 0;
        StringBuilder sb = new StringBuilder();
        sb.append("Cây trang HTML theo độ sâu BFS • Tổng số cạnh liên kết: ").append(edgeCount).append("\n\n");
        for (Map.Entry<Integer, List<ManifestEntry>> en : byDepth.entrySet()) {
            int depth = en.getKey();
            List<ManifestEntry> downloadedAtDepth = en.getValue();
            int skippedBudget = skippedMaxPagesByDepth.getOrDefault(depth, 0);
            sb.append("=== Độ sâu ").append(depth).append(" (").append(downloadedAtDepth.size()).append(" trang đã tải");
            if (skippedBudget > 0) {
                sb.append(" • ").append(skippedBudget).append(" trang đã phát hiện nhưng dừng do chạm Giới hạn trang HTML");
            }
            sb.append(") ===\n");
            for (ManifestEntry p : downloadedAtDepth) {
                sb.append("  • ").append(p.getNormalizedUrl())
                        .append("  ->  ").append(p.getLocalPath()).append('\n');
            }
            if (downloadedAtDepth.isEmpty() && skippedBudget > 0) {
                sb.append("  (Chưa tải trang nào ở độ sâu này vì ngân sách 'Giới hạn trang HTML' đã dùng hết ở các lớp độ sâu nhỏ hơn theo đúng thứ tự BFS theo chiều rộng. Tăng 'Giới hạn trang HTML' để thu thập tiếp xuống lớp này.)\n");
            }
            sb.append('\n');
        }
        bfsTreeArea.setText(sb.toString());
        bfsTreeArea.setCaretPosition(0);
    }

    private void updateVerifyReport(OfflineVerifyReport report) {
        if (report == null) {
            verifyReportArea.setText("Chưa chạy kiểm chứng offline cho tác vụ này.\nBấm nút 'Kiểm chứng offline' để kiểm tra Lớp 1 (tĩnh) và Lớp 2 (Playwright Java).");
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("KẾT QUẢ KIỂM CHỨNG OFFLINE (2 LỚP)\n");
        sb.append("==================================================================\n");
        sb.append("Thời điểm : ").append(report.generatedAt).append('\n');
        sb.append("Kết luận  : ").append(report.passedOfflineAssets ? "[ĐẠT] " : "[CHƯA ĐẠT] ")
                .append(report.summaryMessage).append("\n\n");
        if (report.staticResult != null) {
            StaticVerifyResult st = report.staticResult;
            sb.append("--- LỚP 1: KIỂM TRA TĨNH HTML/CSS ---\n");
            sb.append("HTML / CSS đã quét                  : ").append(st.htmlFilesScanned).append(" / ").append(st.cssFilesScanned).append('\n');
            sb.append("Tài nguyên cục bộ bị thiếu tệp      : ").append(st.missingLocalAssets.size()).append('\n');
            sb.append("Tài nguyên còn trỏ ra Internet      : ").append(st.externalAssetUrls.size()).append('\n');
            sb.append("Liên kết điều hướng cục bộ gãy      : ").append(st.brokenLocalNavLinks.size()).append('\n');
            sb.append("Liên kết điều hướng ngoài phạm vi   : ").append(st.externalNavigationLinks.size()).append("\n\n");
            for (StaticIssue issue : st.missingLocalAssets) {
                sb.append("  [THIẾU TỆP] ").append(issue.sourceFile).append(" (").append(issue.tagOrContext).append(") -> ").append(issue.reference).append('\n');
            }
            for (StaticIssue issue : st.externalAssetUrls) {
                sb.append("  [NGOÀI MẠNG] ").append(issue.sourceFile).append(" (").append(issue.tagOrContext).append(") -> ").append(issue.reference).append('\n');
            }
            sb.append('\n');
        }
        if (report.browser != null) {
            BrowserVerifyResult br = report.browser;
            sb.append("--- LỚP 2: KIỂM TRA TRÌNH DUYỆT (PLAYWRIGHT JAVA, CHẶN MẠNG NGOÀI) ---\n");
            if (!br.executed) {
                sb.append("Trạng thái: Chưa thực thi — ").append(br.skippedReason).append('\n');
            } else {
                sb.append("Trang đã kiểm tra            : ").append(br.pagesCheckedCount).append('/').append(br.totalHtmlPages)
                        .append(br.partialCheck ? " (kiểm tra một phần)" : " (đầy đủ)").append('\n');
                sb.append("Request ngoài mạng bị chặn   : ").append(br.totalBlockedExternal).append('\n');
                sb.append("Lỗi HTTP cục bộ (>= 400)     : ").append(br.totalLocalHttpErrors).append('\n');
                sb.append("Lỗi Console / JavaScript     : ").append(br.totalConsoleErrors).append('\n');
                sb.append("Lưu ý                        : ").append(br.disclaimer).append('\n');
                if (br.totalBlockedExternal > 0) {
                    sb.append("\nMẫu request ngoài mạng bị chặn:\n");
                    int shown = 0;
                    for (BrowserPageResult p : br.pages) {
                        for (String blocked : p.blockedExternalRequests) {
                            sb.append("  [CHẶN] ").append(p.localPath).append(" -> ").append(blocked).append('\n');
                            if (++shown >= 15) break;
                        }
                        if (shown >= 15) break;
                    }
                }
                if (br.totalLocalHttpErrors > 0) {
                    sb.append("\nMẫu lỗi HTTP cục bộ:\n");
                    int shown = 0;
                    for (BrowserPageResult p : br.pages) {
                        for (Map<String, Object> err : p.localHttpErrors) {
                            sb.append("  [HTTP ").append(err.get("status")).append("] ")
                                    .append(p.localPath).append(" -> ").append(err.get("url")).append('\n');
                            if (++shown >= 15) break;
                        }
                        if (shown >= 15) break;
                    }
                }
            }
        }
        verifyReportArea.setText(sb.toString());
        verifyReportArea.setCaretPosition(0);
    }

    private void styleStatusBadge(String status) {
        if ("completed".equals(status) || "verified".equals(status)) {
            statusBadgeLabel.setBackground(new Color(220, 252, 231));
            statusBadgeLabel.setForeground(new Color(22, 101, 52));
        } else if ("failed".equals(status)) {
            statusBadgeLabel.setBackground(new Color(254, 226, 226));
            statusBadgeLabel.setForeground(new Color(153, 27, 27));
        } else if ("stopped".equals(status) || "stopping".equals(status)) {
            statusBadgeLabel.setBackground(new Color(254, 243, 199));
            statusBadgeLabel.setForeground(new Color(146, 64, 14));
        } else {
            statusBadgeLabel.setBackground(new Color(219, 234, 254));
            statusBadgeLabel.setForeground(new Color(30, 64, 175));
        }
    }

    private void setBusy(boolean busy) {
        this.busyAction = busy;
        updateControlStates();
    }

    private void showError(String msg) {
        errorBanner.setText(msg);
        errorBanner.setVisible(true);
    }

    private void clearError() {
        errorBanner.setText("");
        errorBanner.setVisible(false);
    }

    private static List<String> parseCommaHosts(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String part : raw.split(",")) {
            String t = part.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static void addLabeledRow(JPanel panel, GridBagConstraints gc, int row, String label, JComponent field) {
        gc.gridx = 0;
        gc.gridy = row;
        gc.weightx = 0.0;
        panel.add(new JLabel(label), gc);
        gc.gridx = 1;
        gc.weightx = 1.0;
        panel.add(field, gc);
    }

    private static JPanel labeledControl(String label, JComponent comp) {
        JPanel p = new JPanel(new BorderLayout(2, 2));
        p.add(new JLabel(label), BorderLayout.NORTH);
        p.add(comp, BorderLayout.CENTER);
        return p;
    }
}
