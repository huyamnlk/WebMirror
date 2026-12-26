package vn.edu.webmirror.service;

import com.fasterxml.jackson.core.type.TypeReference;
import vn.edu.webmirror.model.JobModels.JobConfigDto;
import vn.edu.webmirror.model.JobModels.JobRecord;
import vn.edu.webmirror.model.JsonUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * Lưu trữ danh sách tác vụ bền vững trong SQLite (WAL mode, synchronized).
 * Khi khởi động lại server, tự động phục hồi các tác vụ từng ở trạng thái running/stopping sang stopped
 * và cập nhật đường dẫn output_dir khi thư mục bản sao được chuyển sang var/mirrors.
 */
public class JobRegistry implements AutoCloseable {
    private final Path dbPath;
    private final Connection conn;
    private final Object lock = new Object();

    public JobRegistry(Path dbPath) {
        try {
            this.dbPath = dbPath.toAbsolutePath().normalize();
            if (this.dbPath.getParent() != null) {
                Files.createDirectories(this.dbPath.getParent());
            }
            this.conn = DriverManager.getConnection("jdbc:sqlite:" + this.dbPath);
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA busy_timeout=30000;");
                st.execute("PRAGMA journal_mode=WAL;");
                st.execute("PRAGMA synchronous=NORMAL;");
            }
            initSchema();
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Không thể khởi tạo JobRegistry SQLite: " + e.getMessage(), e);
        }
    }

    private void initSchema() throws SQLException {
        synchronized (lock) {
            try (Statement st = conn.createStatement()) {
                st.execute("""
                    CREATE TABLE IF NOT EXISTS jobs (
                        job_id TEXT PRIMARY KEY,
                        start_url TEXT NOT NULL,
                        mirror_name TEXT NOT NULL,
                        output_dir TEXT NOT NULL,
                        config_json TEXT NOT NULL,
                        status TEXT NOT NULL,
                        phase TEXT NOT NULL,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL,
                        summary_json TEXT,
                        error TEXT
                    );
                """);
            }
        }
    }

    /**
     * Phục hồi các tác vụ từng ở trạng thái running/stopping sau khi server khởi động lại.
     */
    public int recoverInterruptedJobs() {
        synchronized (lock) {
            String now = Instant.now().toString();
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE jobs
                    SET status = 'stopped',
                        phase = 'stopped',
                        updated_at = ?,
                        error = COALESCE(error, 'Server đã khởi động lại khi tác vụ đang chạy; có thể bấm Tiếp tục (Resume).')
                    WHERE status IN ('running', 'stopping')
                    """)) {
                ps.setString(1, now);
                return ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException("Lỗi phục hồi tác vụ sau khi khởi động lại", e);
            }
        }
    }

    /**
     * Cập nhật lại output_dir cho các bản ghi cũ nếu thư mục bản sao đã được di chuyển vào mirrorsDir (var/mirrors).
     */
    public int relocateMirrorPaths(Path mirrorsDir) {
        int updatedCount = 0;
        Path normMirrors = mirrorsDir.toAbsolutePath().normalize();
        synchronized (lock) {
            List<JobRecord> all = listAll();
            for (JobRecord r : all) {
                Path currentPath = Path.of(r.outputDir).toAbsolutePath().normalize();
                Path candidateInMirrors = normMirrors.resolve(r.mirrorName).toAbsolutePath().normalize();
                if (!Files.isDirectory(currentPath) && Files.isDirectory(candidateInMirrors)) {
                    updateFields(r.jobId, Map.of("output_dir", candidateInMirrors.toString()));
                    updatedCount++;
                }
            }
        }
        return updatedCount;
    }

    public void create(JobRecord record) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO jobs (
                        job_id, start_url, mirror_name, output_dir, config_json,
                        status, phase, created_at, updated_at, summary_json, error
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                ps.setString(1, record.jobId);
                ps.setString(2, record.startUrl);
                ps.setString(3, record.mirrorName);
                ps.setString(4, record.outputDir);
                ps.setString(5, JsonUtil.MAPPER.writeValueAsString(record.config));
                ps.setString(6, record.status);
                ps.setString(7, record.phase);
                ps.setString(8, record.createdAt);
                ps.setString(9, record.updatedAt);
                ps.setString(10, JsonUtil.MAPPER.writeValueAsString(record.summary != null ? record.summary : Map.of()));
                ps.setString(11, record.error);
                ps.executeUpdate();
            } catch (Exception e) {
                throw new RuntimeException("Lỗi tạo bản ghi tác vụ trong SQLite", e);
            }
        }
    }

    public void updateFields(String jobId, Map<String, Object> fields) {
        if (fields == null || fields.isEmpty()) return;
        synchronized (lock) {
            String now = Instant.now().toString();
            List<String> sets = new ArrayList<>();
            List<Object> vals = new ArrayList<>();
            sets.add("updated_at = ?");
            vals.add(now);

            try {
                for (Map.Entry<String, Object> entry : fields.entrySet()) {
                    String k = entry.getKey();
                    Object v = entry.getValue();
                    switch (k) {
                        case "config" -> {
                            sets.add("config_json = ?");
                            vals.add(JsonUtil.MAPPER.writeValueAsString(v));
                        }
                        case "summary" -> {
                            sets.add("summary_json = ?");
                            vals.add(JsonUtil.MAPPER.writeValueAsString(v != null ? v : Map.of()));
                        }
                        case "status", "phase", "error", "output_dir" -> {
                            sets.add(k + " = ?");
                            vals.add(v);
                        }
                        default -> throw new IllegalArgumentException("Trường cập nhật không hợp lệ: " + k);
                    }
                }
                vals.add(jobId);

                String sql = "UPDATE jobs SET " + String.join(", ", sets) + " WHERE job_id = ?";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (int i = 0; i < vals.size(); i++) {
                        Object v = vals.get(i);
                        if (v == null) {
                            ps.setNull(i + 1, Types.VARCHAR);
                        } else {
                            ps.setString(i + 1, v.toString());
                        }
                    }
                    ps.executeUpdate();
                }
            } catch (Exception e) {
                throw new RuntimeException("Lỗi cập nhật tác vụ " + jobId, e);
            }
        }
    }

    public JobRecord get(String jobId) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM jobs WHERE job_id = ?")) {
                ps.setString(1, jobId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? mapRow(rs) : null;
                }
            } catch (Exception e) {
                throw new RuntimeException("Lỗi đọc tác vụ " + jobId, e);
            }
        }
    }

    public boolean delete(String jobId) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM jobs WHERE job_id = ?")) {
                ps.setString(1, jobId);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new RuntimeException("Lỗi xóa tác vụ " + jobId + " khỏi SQLite", e);
            }
        }
    }

    public List<JobRecord> listAll() {
        synchronized (lock) {
            List<JobRecord> list = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM jobs ORDER BY created_at DESC")) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
                return list;
            } catch (Exception e) {
                throw new RuntimeException("Lỗi đọc danh sách tác vụ", e);
            }
        }
    }

    private JobRecord mapRow(ResultSet rs) throws Exception {
        JobRecord r = new JobRecord();
        r.jobId = rs.getString("job_id");
        r.startUrl = rs.getString("start_url");
        r.mirrorName = rs.getString("mirror_name");
        r.outputDir = rs.getString("output_dir");
        r.config = JsonUtil.MAPPER.readValue(rs.getString("config_json"), JobConfigDto.class);
        r.status = rs.getString("status");
        r.phase = rs.getString("phase");
        r.createdAt = rs.getString("created_at");
        r.updatedAt = rs.getString("updated_at");
        String sumJson = rs.getString("summary_json");
        if (sumJson != null && !sumJson.isBlank()) {
            r.summary = JsonUtil.MAPPER.readValue(sumJson, new TypeReference<LinkedHashMap<String, Object>>() {});
        } else {
            r.summary = new LinkedHashMap<>();
        }
        r.error = rs.getString("error");
        return r;
    }

    @Override
    public void close() {
        synchronized (lock) {
            try {
                if (!conn.isClosed()) {
                    conn.close();
                }
            } catch (SQLException ignored) {
            }
        }
    }
}
