package vn.edu.webmirror.config;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Cấu hình cho HTTP server phục vụ bản sao cục bộ.
 */
public record ServeConfig(Path directory, String host, int port) {
    public ServeConfig {
        Objects.requireNonNull(directory, "directory không được null");
        if (host == null || host.isBlank()) {
            host = "127.0.0.1";
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port phải trong khoảng 0..65535");
        }
    }

    public static ServeConfig of(Path directory) {
        return new ServeConfig(directory, "127.0.0.1", 8000);
    }
}
