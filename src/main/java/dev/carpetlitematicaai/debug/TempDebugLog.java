package dev.carpetlitematicaai.debug;

import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import dev.carpetlitematicaai.PrinterSettings;
import net.minecraft.server.MinecraftServer;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

/**
 * 临时诊断日志模块（测试版排错专用）。
 *
 * <p><b>TODO(release): 正式版发布后删除此临时日志模块</b>
 * （全局搜索 {@code TempDebugLog} 与 {@code fakeplayerPrinterTempDebugLog} 即可完整移除）。</p>
 *
 * <p>输出至 {@code logs/carpet_litematica_ai-temp-debug.log}，超过 5 MB 时自动轮转覆盖旧备份
 * {@code .old}，避免长期测试占用过多存储空间。</p>
 */
public final class TempDebugLog {
    private static final String LOG_FILE_NAME = "carpet_litematica_ai-temp-debug.log";
    private static final long MAX_FILE_BYTES = 5L * 1024L * 1024L;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final Map<String, Long> THROTTLE = new HashMap<>();

    private static Path logPath;
    private static BufferedWriter writer;
    private static long writtenBytes;
    private static boolean ioWarned;

    private TempDebugLog() {}

    public static synchronized void init(MinecraftServer server) {
        closeWriterQuietly();
        THROTTLE.clear();
        ioWarned = false;
        if (server == null) {
            logPath = null;
            return;
        }
        Path logsDir = server.getServerDirectory().resolve("logs");
        logPath = logsDir.resolve(LOG_FILE_NAME);
        if (isEnabled()) {
            writeRaw("========== Carpet Litematica AI 临时诊断日志启动（正式版后移除） ==========");
        }
    }

    public static synchronized void shutdown() {
        if (logPath != null && isEnabled() && writer != null) {
            writeRaw("========== Carpet Litematica AI 临时诊断日志关闭 ==========");
        }
        closeWriterQuietly();
        THROTTLE.clear();
        logPath = null;
    }

    public static boolean isEnabled() {
        return PrinterSettings.tempDebugLog();
    }

    public static String displayPath() {
        return logPath == null ? "logs/" + LOG_FILE_NAME : logPath.toString();
    }

    public static void event(String player, String category, String message) {
        if (!isEnabled()) return;
        writeLine(player, category, message);
    }

    public static synchronized void throttled(String key, long tick, int intervalTicks,
                                              String player, String category, String message) {
        if (!isEnabled()) return;
        Long nextAllowed = THROTTLE.get(key);
        if (nextAllowed != null && tick < nextAllowed) return;
        if (THROTTLE.size() > 512) THROTTLE.clear();
        THROTTLE.put(key, tick + Math.max(1, intervalTicks));
        writeLine(player, category, message);
    }

    public static void error(String player, String category, String message, Throwable throwable) {
        if (!isEnabled()) return;
        StringBuilder sb = new StringBuilder();
        sb.append(message == null ? "" : message);
        if (throwable != null) {
            StringWriter sw = new StringWriter();
            throwable.printStackTrace(new PrintWriter(sw));
            sb.append('\n').append(sw.toString().trim());
        }
        writeLine(player, category, sb.toString());
    }

    private static synchronized void writeLine(String player, String category, String message) {
        String who = (player == null || player.isBlank()) ? "SERVER" : player;
        String cat = (category == null || category.isBlank()) ? "INFO" : category;
        String line = "[" + LocalDateTime.now().format(TIME_FORMAT) + "] [" + who + "] [" + cat + "] "
                + (message == null ? "" : message);
        writeRaw(line);
    }

    private static synchronized void writeRaw(String line) {
        if (logPath == null) return;
        try {
            ensureOpenAndRotate();
            if (writer == null) return;
            writer.write(line);
            writer.newLine();
            writer.flush();
            writtenBytes += line.length() + 2L;
        } catch (IOException e) {
            if (!ioWarned) {
                ioWarned = true;
                CarpetLitematicaAiMod.LOGGER.warn("写入临时诊断日志失败（{}）：{}", logPath, e.getMessage());
            }
            closeWriterQuietly();
        }
    }

    private static void ensureOpenAndRotate() throws IOException {
        if (writer != null && writtenBytes < MAX_FILE_BYTES) return;
        if (writer != null) {
            closeWriterQuietly();
        }
        Files.createDirectories(logPath.getParent());
        if (Files.isRegularFile(logPath) && Files.size(logPath) >= MAX_FILE_BYTES) {
            Path backup = logPath.resolveSibling(LOG_FILE_NAME + ".old");
            Files.move(logPath, backup, StandardCopyOption.REPLACE_EXISTING);
            writtenBytes = 0L;
        } else if (Files.isRegularFile(logPath)) {
            writtenBytes = Files.size(logPath);
        } else {
            writtenBytes = 0L;
        }
        writer = Files.newBufferedWriter(logPath, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void closeWriterQuietly() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
            }
            writer = null;
        }
    }
}
