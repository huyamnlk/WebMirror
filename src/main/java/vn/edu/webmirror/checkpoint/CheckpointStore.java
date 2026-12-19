package vn.edu.webmirror.checkpoint;

import com.fasterxml.jackson.core.type.TypeReference;
import vn.edu.webmirror.model.JsonUtil;
import vn.edu.webmirror.model.ManifestEntry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/**
 * Lưu trữ checkpoint bền vững bằng SQLite (WAL mode, synchronized, transaction)
 * phục vụ dừng an toàn, tiếp tục (resume), thử lại mục lỗi (retry-failed)
 * và bảo toàn nội dung gốc HTML/CSS (raw_sources) để rewrite nhiều lần không hỏng bản sao.
 */
public class CheckpointStore implements AutoCloseable {
    public static final String CHECKPOINT_FILENAME = ".webmirror_checkpoint.sqlite";

    private final Path dbPath;
    private final Connection conn;
    private final Object lock = new Object();

    public record HtmlQueueRow(String normalizedUrl, int depth, String originalUrl, String state, List<String> referencedBy) {}
    public record AssetQueueRow(String normalizedUrl, String hint, String originalUrl, String state, List<String> referencedBy) {}
    public record UrlMapRow(String normalizedUrl, String localRelPath, String finalUrl, String resourceType, String encoding) {}
    public record EdgeRow(String srcUrl, String dstUrl) {}
    public record RawSourceRow(byte[] content, String encoding) {}

    public record Snapshot(
            List<HtmlQueueRow> htmlQueue,
            List<AssetQueueRow> assetQueue,
            List<UrlMapRow> urlMap,
            List<ManifestEntry> entries,
            List<EdgeRow> edges
    ) {}

    public CheckpointStore(Path outputDir) {
        try {
            Path resolved = outputDir.toAbsolutePath().normalize();
            Files.createDirectories(resolved);
            this.dbPath = resolved.resolve(CHECKPOINT_FILENAME);
            this.conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA busy_timeout=30000;");
                st.execute("PRAGMA journal_mode=WAL;");
                st.execute("PRAGMA synchronous=NORMAL;");
            }
            initSchema();
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Không thể khởi tạo CheckpointStore SQLite: " + e.getMessage(), e);
        }
    }

    public Path getDbPath() {
        return dbPath;
    }

    private void initSchema() throws SQLException {
        synchronized (lock) {
            try (Statement st = conn.createStatement()) {
                st.execute("""
                    CREATE TABLE IF NOT EXISTS meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    );
                """);
                st.execute("""
                    CREATE TABLE IF NOT EXISTS html_queue (
                        normalized_url TEXT PRIMARY KEY,
                        depth INTEGER NOT NULL,
                        original_url TEXT NOT NULL,
                        state TEXT NOT NULL,
                        referenced_by TEXT NOT NULL DEFAULT '[]'
                    );
                """);
                st.execute("""
                    CREATE TABLE IF NOT EXISTS asset_queue (
                        normalized_url TEXT PRIMARY KEY,
                        hint TEXT NOT NULL,
                        original_url TEXT NOT NULL,
                        state TEXT NOT NULL,
                        referenced_by TEXT NOT NULL DEFAULT '[]'
                    );
                """);
                st.execute("""
                    CREATE TABLE IF NOT EXISTS url_map (
                        normalized_url TEXT PRIMARY KEY,
                        local_rel_path TEXT NOT NULL,
                        final_url TEXT NOT NULL,
                        resource_type TEXT NOT NULL,
                        encoding TEXT NOT NULL DEFAULT 'utf-8'
                    );
                """);
                st.execute("""
                    CREATE TABLE IF NOT EXISTS entries (
                        normalized_url TEXT PRIMARY KEY,
                        payload TEXT NOT NULL
                    );
                """);
                st.execute("""
                    CREATE TABLE IF NOT EXISTS edges (
                        src_url TEXT NOT NULL,
                        dst_url TEXT NOT NULL,
                        PRIMARY KEY (src_url, dst_url)
                    );
                """);
                st.execute("""
                    CREATE TABLE IF NOT EXISTS raw_sources (
                        local_rel_path TEXT PRIMARY KEY,
                        content BLOB NOT NULL,
                        encoding TEXT NOT NULL DEFAULT 'utf-8'
                    );
                """);
            }
        }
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

    public void clear() {
        synchronized (lock) {
            try {
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("DELETE FROM meta;");
                    st.execute("DELETE FROM html_queue;");
                    st.execute("DELETE FROM asset_queue;");
                    st.execute("DELETE FROM url_map;");
                    st.execute("DELETE FROM entries;");
                    st.execute("DELETE FROM edges;");
                    st.execute("DELETE FROM raw_sources;");
                }
                conn.commit();
            } catch (SQLException e) {
                rollbackQuietly();
                throw new RuntimeException("Lỗi xóa checkpoint SQLite", e);
            } finally {
                restoreAutoCommit();
            }
        }
    }

    public void setMeta(String key, String value) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)")) {
                ps.setString(1, key);
                ps.setString(2, value);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException("Lỗi ghi meta checkpoint", e);
            }
        }
    }

    public String getMeta(String key) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM meta WHERE key = ?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            } catch (SQLException e) {
                throw new RuntimeException("Lỗi đọc meta checkpoint", e);
            }
        }
    }

    public void upsertHtmlQueue(
            String normalizedUrl,
            int depth,
            String originalUrl,
            String state,
            List<String> referencedBy
    ) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO html_queue (normalized_url, depth, original_url, state, referenced_by)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(normalized_url) DO UPDATE SET
                        depth = MIN(html_queue.depth, excluded.depth),
                        state = excluded.state,
                        referenced_by = excluded.referenced_by
                    """)) {
                ps.setString(1, normalizedUrl);
                ps.setInt(2, depth);
                ps.setString(3, originalUrl);
                ps.setString(4, state);
                ps.setString(5, JsonUtil.MAPPER.writeValueAsString(referencedBy != null ? referencedBy : List.of()));
                ps.executeUpdate();
            } catch (Exception e) {
                throw new RuntimeException("Lỗi ghi html_queue checkpoint", e);
            }
        }
    }

    public void upsertAssetQueue(
            String normalizedUrl,
            String hint,
            String originalUrl,
            String state,
            List<String> referencedBy
    ) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO asset_queue (normalized_url, hint, original_url, state, referenced_by)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(normalized_url) DO UPDATE SET
                        state = excluded.state,
                        referenced_by = excluded.referenced_by
                    """)) {
                ps.setString(1, normalizedUrl);
                ps.setString(2, hint);
                ps.setString(3, originalUrl);
                ps.setString(4, state);
                ps.setString(5, JsonUtil.MAPPER.writeValueAsString(referencedBy != null ? referencedBy : List.of()));
                ps.executeUpdate();
            } catch (Exception e) {
                throw new RuntimeException("Lỗi ghi asset_queue checkpoint", e);
            }
        }
    }

    public void saveUrlMap(
            String normalizedUrl,
            String localRelPath,
            String finalUrl,
            String resourceType,
            String encoding
    ) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT OR REPLACE INTO url_map
                    (normalized_url, local_rel_path, final_url, resource_type, encoding)
                    VALUES (?, ?, ?, ?, ?)
                    """)) {
                ps.setString(1, normalizedUrl);
                ps.setString(2, localRelPath);
                ps.setString(3, finalUrl);
                ps.setString(4, resourceType);
                ps.setString(5, encoding != null ? encoding : "utf-8");
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException("Lỗi ghi url_map checkpoint", e);
            }
        }
    }

    public void saveEntry(ManifestEntry entry) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO entries (normalized_url, payload) VALUES (?, ?)")) {
                ps.setString(1, entry.getNormalizedUrl());
                ps.setString(2, JsonUtil.MAPPER.writeValueAsString(entry));
                ps.executeUpdate();
            } catch (Exception e) {
                throw new RuntimeException("Lỗi ghi entry checkpoint", e);
            }
        }
    }

    public void saveEdge(String srcUrl, String dstUrl) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO edges (src_url, dst_url) VALUES (?, ?)")) {
                ps.setString(1, srcUrl);
                ps.setString(2, dstUrl);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException("Lỗi ghi edge checkpoint", e);
            }
        }
    }

    public void saveRawSource(String localRelPath, byte[] content, String encoding) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO raw_sources (local_rel_path, content, encoding) VALUES (?, ?, ?)")) {
                ps.setString(1, localRelPath);
                ps.setBytes(2, content);
                ps.setString(3, encoding != null ? encoding : "utf-8");
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new RuntimeException("Lỗi ghi raw_sources checkpoint", e);
            }
        }
    }

    public RawSourceRow getRawSource(String localRelPath) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT content, encoding FROM raw_sources WHERE local_rel_path = ?")) {
                ps.setString(1, localRelPath);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return new RawSourceRow(rs.getBytes(1), rs.getString(2));
                    }
                    return null;
                }
            } catch (SQLException e) {
                throw new RuntimeException("Lỗi đọc raw_sources checkpoint", e);
            }
        }
    }

    public Snapshot loadSnapshot() {
        synchronized (lock) {
            try {
                TypeReference<List<String>> listType = new TypeReference<>() {};
                List<HtmlQueueRow> htmlRows = new ArrayList<>();
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT normalized_url, depth, original_url, state, referenced_by FROM html_queue")) {
                    while (rs.next()) {
                        List<String> refs = JsonUtil.MAPPER.readValue(rs.getString(5), listType);
                        htmlRows.add(new HtmlQueueRow(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4), refs));
                    }
                }

                List<AssetQueueRow> assetRows = new ArrayList<>();
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT normalized_url, hint, original_url, state, referenced_by FROM asset_queue")) {
                    while (rs.next()) {
                        List<String> refs = JsonUtil.MAPPER.readValue(rs.getString(5), listType);
                        assetRows.add(new AssetQueueRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), refs));
                    }
                }

                List<UrlMapRow> mapRows = new ArrayList<>();
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT normalized_url, local_rel_path, final_url, resource_type, encoding FROM url_map")) {
                    while (rs.next()) {
                        mapRows.add(new UrlMapRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
                    }
                }

                List<ManifestEntry> entries = new ArrayList<>();
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT payload FROM entries")) {
                    while (rs.next()) {
                        entries.add(JsonUtil.MAPPER.readValue(rs.getString(1), ManifestEntry.class));
                    }
                }

                List<EdgeRow> edges = new ArrayList<>();
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT src_url, dst_url FROM edges")) {
                    while (rs.next()) {
                        edges.add(new EdgeRow(rs.getString(1), rs.getString(2)));
                    }
                }

                return new Snapshot(htmlRows, assetRows, mapRows, entries, edges);
            } catch (Exception e) {
                throw new RuntimeException("Lỗi đọc snapshot checkpoint SQLite: " + e.getMessage(), e);
            }
        }
    }

    private void rollbackQuietly() {
        try { conn.rollback(); } catch (SQLException ignored) {}
    }

    private void restoreAutoCommit() {
        try { conn.setAutoCommit(true); } catch (SQLException ignored) {}
    }
}
