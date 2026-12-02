package com.phoneconsole.pc.runtime;

import com.phoneconsole.pc.config.AppConfig;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 公共路径解析工具：兼容从 repo 根目录、pc-server 目录或任意工作目录启动 JAR。
 */
public final class AppPaths {

    private AppPaths() {
    }

    /** 按工作目录及应用安装基准目录依次查找存在的常规文件 */
    public static Path resolveExistingFile(String... relativeCandidates) {
        if (relativeCandidates == null || relativeCandidates.length == 0) {
            return null;
        }
        for (Path base : candidateRoots()) {
            for (String candidate : relativeCandidates) {
                if (candidate == null || candidate.isBlank()) {
                    continue;
                }
                Path path = Path.of(candidate);
                Path resolved = path.isAbsolute() ? path : base.resolve(path);
                Path normalized = resolved.toAbsolutePath().normalize();
                if (Files.isRegularFile(normalized)) {
                    return normalized;
                }
            }
        }
        return null;
    }

    /** 解析 ffmpeg 可执行文件路径：优先用户显式配置，其次内置 deps/ffmpeg，最后回退 PATH */
    public static String resolveFfmpegExecutable(AppConfig.Screen screen) {
        if (screen != null && screen.ffmpegExecutable != null) {
            String trimmed = screen.ffmpegExecutable.trim();
            if (trimmed.isEmpty()) {
                return "";
            }
            if (!"ffmpeg".equalsIgnoreCase(trimmed)) {
                return trimmed;
            }
        }
        Path bundled = resolveExistingFile(
                "deps\\ffmpeg\\bin\\ffmpeg.exe",
                "..\\deps\\ffmpeg\\bin\\ffmpeg.exe",
                "pc-server\\deps\\ffmpeg\\bin\\ffmpeg.exe");
        return bundled != null ? bundled.toString() : "ffmpeg";
    }

    private static List<Path> candidateRoots() {
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(Path.of("").toAbsolutePath().normalize());
        try {
            var codeSource = AppPaths.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                Path location = Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize();
                Path dir = Files.isRegularFile(location) ? location.getParent() : location;
                for (int i = 0; i < 4 && dir != null; i++) {
                    roots.add(dir);
                    dir = dir.getParent();
                }
            }
        } catch (URISyntaxException | SecurityException ignored) {
            // 退回当前工作目录
        }
        return new ArrayList<>(roots);
    }
}
