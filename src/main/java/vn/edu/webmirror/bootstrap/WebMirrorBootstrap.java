package vn.edu.webmirror.bootstrap;

import vn.edu.webmirror.cli.WebMirrorCli;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.logging.LogManager;

/**
 * Điểm vào chính (Entry Point) và quản lý khởi tạo vòng đời ứng dụng WebMirror.
 * Tự động đồng bộ bảng mã Console Windows sang UTF-8 (Code Page 65001) và ép System.out/System.err
 * xuất UTF-8 trên JDK 21/22+ để hiển thị tiếng Việt có dấu chính xác trên PowerShell/CMD.
 */
public final class WebMirrorBootstrap {
    private WebMirrorBootstrap() {}

    public static void main(String[] args) {
        configureUtf8Console();
        initLogging();
        int exitCode = WebMirrorCli.run(args);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    public static void configureUtf8Console() {
        try {
            System.setProperty("file.encoding", "UTF-8");
            System.setProperty("stdout.encoding", "UTF-8");
            System.setProperty("stderr.encoding", "UTF-8");

            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                try {
                    new ProcessBuilder("cmd.exe", "/c", "chcp 65001 >nul")
                            .inheritIO()
                            .start()
                            .waitFor();
                } catch (Exception ignored) {
                }
            }

            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    public static void initLogging() {
        try (InputStream is = WebMirrorBootstrap.class.getResourceAsStream("/logging.properties")) {
            if (is != null) {
                LogManager.getLogManager().readConfiguration(is);
            }
        } catch (Exception ignored) {
        }
    }
}
