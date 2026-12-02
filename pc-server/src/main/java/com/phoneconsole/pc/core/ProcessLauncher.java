package com.phoneconsole.pc.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Desktop;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 应用启动、URL 打开与脚本调度。
 */
public class ProcessLauncher {

    private static final Logger log = LoggerFactory.getLogger(ProcessLauncher.class);

    public void launch(String target) throws IOException {
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException("launch 动作缺少 target 配置");
        }
        List<String> command = parseLaunchCommand(target);
        Process process = new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        closeStdinQuietly(process);
        log.info("已启动应用：{}", target);
    }

    static List<String> parseLaunchCommand(String target) {
        String trimmed = target.trim();
        // 兼容直接传入带空格但未加引号的可执行文件路径（如 C:\Program Files\App\app.exe）
        try {
            if (Files.isRegularFile(Path.of(trimmed))) {
                return List.of(trimmed);
            }
        } catch (Exception ignored) {
            // 非单一合法路径时按命令行拆分
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (Character.isWhitespace(c) && !inQuotes) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("launch 动作缺少有效的可执行目标");
        }
        return tokens;
    }

    /**
     * 打开链接：仅允许 http/https，优先 java.awt.Desktop；
     * 在部分 Windows 环境下 Desktop.browse 会抛 UnsupportedOperationException / IOException，此时回退到 rundll32 url.dll。
     */
    public void openUrl(String url) throws Exception {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("url 动作缺少 target 配置");
        }
        URI uri = validateHttpUrl(url);
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            try {
                Desktop.getDesktop().browse(uri);
                log.info("已打开链接：{}", uri);
                return;
            } catch (Exception e) {
                log.warn("Desktop.browse 打开失败，改用 rundll32：{}", e.getMessage());
            }
        } else {
            log.warn("当前系统不支持 Desktop.browse，改用 rundll32 打开链接");
        }
        Process process = new ProcessBuilder("rundll32.exe", "url.dll,FileProtocolHandler", uri.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        closeStdinQuietly(process);
        log.info("已通过 rundll32 打开链接：{}", uri);
    }

    static URI validateHttpUrl(String url) {
        URI uri = URI.create(url.trim());
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException("链接缺少协议（仅支持 http / https）：" + url);
        }
        String lower = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(lower) && !"https".equals(lower)) {
            throw new IllegalArgumentException("仅允许打开 http / https 链接：" + url);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("链接缺少主机名：" + url);
        }
        return uri;
    }

    public void runScript(String script) throws IOException {
        if (script == null || script.isBlank()) {
            throw new IllegalArgumentException("script 动作缺少 target 配置");
        }
        Process process = new ProcessBuilder("cmd", "/c", script)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        closeStdinQuietly(process);
        log.info("已静默执行脚本：{}", script);
    }

    private static void closeStdinQuietly(Process process) {
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // ignore
        }
    }
}
