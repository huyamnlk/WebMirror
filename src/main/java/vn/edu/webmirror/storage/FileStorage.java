package vn.edu.webmirror.storage;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Tiện ích ghi tệp nguyên tử (.part -> rename), kiểm soát tên mirror và đóng gói ZIP sạch.
 */
public final class FileStorage {
    public static final Set<String> ZIP_EXCLUDED_NAMES = Set.of(
            ".env",
            ".venv",
            ".git",
            "__pycache__",
            ".webmirror_checkpoint.sqlite",
            ".webmirror_checkpoint.sqlite-wal",
            ".webmirror_checkpoint.sqlite-shm"
    );

    private FileStorage() {}

    public static String sanitizeMirrorName(String name) {
        if (name == null) {
            throw new IllegalArgumentException("Tên thư mục bản sao không hợp lệ: null");
        }
        String cleaned = name.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        cleaned = cleaned.replaceAll("^[._-]+|[._-]+$", "");
        if (cleaned.isEmpty() || PathMapper.isReservedWinName(cleaned)) {
            throw new IllegalArgumentException("Tên thư mục bản sao không hợp lệ: " + name);
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    public static void writeBytesAtomic(Path targetPath, byte[] data) throws IOException {
        Path parent = targetPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path partPath = targetPath.resolveSibling(
                targetPath.getFileName() + "." + UUID.randomUUID().toString().substring(0, 8) + ".part"
        );
        try {
            Files.write(partPath, data);
            try {
                Files.move(partPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(partPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Files.deleteIfExists(partPath);
            throw e;
        }
    }

    public static void writeTextAtomic(Path targetPath, String text) throws IOException {
        writeTextAtomic(targetPath, text, StandardCharsets.UTF_8);
    }

    public static void writeTextAtomic(Path targetPath, String text, Charset charset) throws IOException {
        writeBytesAtomic(targetPath, text.getBytes(charset));
    }

    public static boolean isExcludedInternalFile(Path relPath, String fileName) {
        for (Path part : relPath) {
            if (ZIP_EXCLUDED_NAMES.contains(part.toString())) {
                return true;
            }
        }
        String low = fileName.toLowerCase();
        return low.endsWith(".part")
                || low.endsWith(".sqlite")
                || low.endsWith(".sqlite-wal")
                || low.endsWith(".sqlite-shm")
                || low.endsWith(".log");
    }

    /**
     * Đóng gói thư mục bản sao thành tệp ZIP, loại trừ tệp tạm, checkpoint SQLite và tệp nhạy cảm.
     */
    public static Path createMirrorZip(Path outputDir, Path zipPath) throws IOException {
        Path root = outputDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new NoSuchFileException("Thư mục bản sao không tồn tại: " + root);
        }
        Path absZip = zipPath.toAbsolutePath().normalize();
        if (absZip.getParent() != null) {
            Files.createDirectories(absZip.getParent());
        }

        Path partZip = absZip.resolveSibling(
                absZip.getFileName() + "." + UUID.randomUUID().toString().substring(0, 8) + ".part"
        );

        try {
            List<Path> files;
            try (Stream<Path> walk = Files.walk(root)) {
                files = walk.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> root.relativize(p).toString()))
                        .toList();
            }

            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(partZip))) {
                for (Path file : files) {
                    if (file.toAbsolutePath().normalize().equals(absZip)) {
                        continue;
                    }
                    Path rel = root.relativize(file);
                    String fileName = file.getFileName().toString();
                    if (isExcludedInternalFile(rel, fileName)) {
                        continue;
                    }
                    String arcName = rel.toString().replace('\\', '/');
                    zos.putNextEntry(new ZipEntry(arcName));
                    Files.copy(file, zos);
                    zos.closeEntry();
                }
            }

            try {
                Files.move(partZip, absZip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(partZip, absZip, StandardCopyOption.REPLACE_EXISTING);
            }
            return absZip;
        } catch (IOException e) {
            Files.deleteIfExists(partZip);
            throw e;
        }
    }

    /**
     * Xóa tận gốc thư mục (toàn bộ tệp con, checkpoint SQLite và thư mục rỗng) và trả về tổng dung lượng giải phóng (bytes).
     */
    public static long deleteDirectoryRecursively(Path dir) throws IOException {
        Path root = dir.toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            return 0L;
        }
        long freedBytes = 0L;
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(root)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path p : paths) {
            try {
                if (Files.isRegularFile(p)) {
                    freedBytes += Files.size(p);
                }
                Files.deleteIfExists(p);
            } catch (IOException firstEx) {
                // Thử lại ngắn trên Windows nếu file vừa mới đóng handle
                try {
                    Thread.sleep(60);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                Files.deleteIfExists(p);
            }
        }
        return freedBytes;
    }
}
