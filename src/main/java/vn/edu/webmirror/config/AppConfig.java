package vn.edu.webmirror.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Quản lý nạp cấu hình ứng dụng từ classpath (/application.properties),
 * tệp cấu hình ngoài (-Dwebmirror.config=...) và System Properties.
 * Chuẩn hóa thư mục dữ liệu runtime về var/data, var/mirrors, var/exports, var/logs.
 */
public final class AppConfig {
    private final String apiHost;
    private final int apiPort;
    private final String demoHost;
    private final int demoPort;
    private final Path dataDir;
    private final Path mirrorsDir;
    private final Path exportsDir;
    private final Path logsDir;

    public AppConfig(
            String apiHost,
            int apiPort,
            String demoHost,
            int demoPort,
            Path dataDir,
            Path mirrorsDir,
            Path exportsDir,
            Path logsDir
    ) {
        this.apiHost = apiHost;
        this.apiPort = apiPort;
        this.demoHost = demoHost;
        this.demoPort = demoPort;
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.mirrorsDir = mirrorsDir.toAbsolutePath().normalize();
        this.exportsDir = exportsDir.toAbsolutePath().normalize();
        this.logsDir = logsDir.toAbsolutePath().normalize();
    }

    public static AppConfig load() {
        return load(null);
    }

    public static AppConfig load(Path externalConfigFile) {
        Properties props = new Properties();
        try (InputStream is = AppConfig.class.getResourceAsStream("/application.properties")) {
            if (is != null) {
                props.load(is);
            }
        } catch (IOException ignored) {
        }

        String sysConfig = System.getProperty("webmirror.config");
        Path ext = externalConfigFile != null
                ? externalConfigFile
                : (sysConfig != null && !sysConfig.isBlank() ? Path.of(sysConfig) : null);
        if (ext != null && Files.isRegularFile(ext)) {
            try (InputStream fis = Files.newInputStream(ext)) {
                props.load(fis);
            } catch (IOException e) {
                throw new IllegalArgumentException("Không thể đọc tệp cấu hình: " + ext, e);
            }
        }

        // Cho phép ghi đè từng khóa bằng System.getProperty
        for (String key : props.stringPropertyNames()) {
            String override = System.getProperty(key);
            if (override != null && !override.isBlank()) {
                props.setProperty(key, override.trim());
            }
        }

        String apiHost = props.getProperty("webmirror.api.host", "127.0.0.1").trim();
        int apiPort = Integer.parseInt(props.getProperty("webmirror.api.port", "8000").trim());
        String demoHost = props.getProperty("webmirror.demo.host", "127.0.0.1").trim();
        int demoPort = Integer.parseInt(props.getProperty("webmirror.demo.port", "9000").trim());

        Path dataDir = Path.of(props.getProperty("webmirror.var.dataDir", "var/data").trim());
        Path mirrorsDir = Path.of(props.getProperty("webmirror.var.mirrorsDir", "var/mirrors").trim());
        Path exportsDir = Path.of(props.getProperty("webmirror.var.exportsDir", "var/exports").trim());
        Path logsDir = Path.of(props.getProperty("webmirror.var.logsDir", "var/logs").trim());

        return new AppConfig(apiHost, apiPort, demoHost, demoPort, dataDir, mirrorsDir, exportsDir, logsDir);
    }

    public String getApiHost() { return apiHost; }
    public int getApiPort() { return apiPort; }
    public String getApiBaseUrl() { return "http://" + apiHost + ":" + apiPort; }
    public String getDemoHost() { return demoHost; }
    public int getDemoPort() { return demoPort; }
    public Path getDataDir() { return dataDir; }
    public Path getMirrorsDir() { return mirrorsDir; }
    public Path getExportsDir() { return exportsDir; }
    public Path getLogsDir() { return logsDir; }
}
