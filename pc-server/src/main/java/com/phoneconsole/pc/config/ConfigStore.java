package com.phoneconsole.pc.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.phoneconsole.pc.core.KeySimulator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * config.json 的加载、校验与保存。
 * 网页控制台保存配置时也走同一套校验，保证热重载后的内存配置一定可用。
 */
public final class ConfigStore {

    public static final String PASSWORD_MASK = "********";
    private static final Pattern VALID_COMPONENT_PART = Pattern.compile("^[A-Za-z0-9_.$/]+$");
    private static final Logger log = LoggerFactory.getLogger(ConfigStore.class);
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();
    private static final Set<String> ACTION_TYPES = Set.of("hotkey", "media", "launch", "url", "script");
    private static final Set<String> MEDIA_COMMANDS = Set.of(
            "volume_up", "volume_down", "mute", "play_pause", "next", "prev", "mic_mute");
    /** P0 允许的缩放算法与 x264 预设，写错时回退默认值而不是让服务起不来 */
    private static final Set<String> SCALE_FLAGS = Set.of(
            "fast_bilinear", "bilinear", "bicubic", "neighbor", "area", "lanczos");
    private static final Set<String> X264_PRESETS = Set.of(
            "ultrafast", "superfast", "veryfast", "faster", "fast", "medium", "slow", "slower", "veryslow");

    private ConfigStore() {
    }

    public static AppConfig loadOrCreate(Path path) throws IOException {
        if (Files.notExists(path)) {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, readTemplate(), StandardCharsets.UTF_8);
            log.info("未找到配置文件，已生成默认配置：{}", path.toAbsolutePath());
        }
        return parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    /** 解析并校验配置文本（网页控制台保存前调用） */
    public static AppConfig parse(String json) throws IOException {
        AppConfig config;
        try {
            config = GSON.fromJson(json, AppConfig.class);
        } catch (JsonSyntaxException e) {
            throw new IOException("JSON 格式错误：" + e.getMessage(), e);
        }
        if (config == null) {
            throw new IOException("配置内容为空");
        }
        normalize(config);
        validate(config);
        return config;
    }

    /** 原子写回配置文件（先写临时文件再替换，避免异常退出导致配置截断） */
    public static void save(Path path, AppConfig config) throws IOException {
        Path abs = path.toAbsolutePath().normalize();
        Path parent = abs.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String json = GSON.toJson(config);
        if (parent == null) {
            Files.writeString(abs, json, StandardCharsets.UTF_8);
            return;
        }
        Path temp = Files.createTempFile(parent, abs.getFileName().toString() + ".", ".tmp");
        try {
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            try {
                Files.move(temp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // ignore cleanup failure
            }
        }
    }

    public static String toJson(AppConfig config) {
        return GSON.toJson(config);
    }

    public static AppConfig copy(AppConfig config) {
        if (config == null) {
            return new AppConfig();
        }
        AppConfig cloned = GSON.fromJson(GSON.toJson(config), AppConfig.class);
        return cloned != null ? cloned : new AppConfig();
    }

    public static AppConfig redactedCopy(AppConfig config) {
        AppConfig cloned = copy(config);
        if (cloned.autoUnlock == null) {
            cloned.autoUnlock = new AppConfig.AutoUnlock();
        }
        if (cloned.autoUnlock.password != null && !cloned.autoUnlock.password.isEmpty()) {
            cloned.autoUnlock.password = PASSWORD_MASK;
        } else {
            cloned.autoUnlock.password = "";
        }
        return cloned;
    }

    public static String toRedactedJson(AppConfig config) {
        return GSON.toJson(redactedCopy(config));
    }

    public static boolean isValidComponentPart(String value) {
        return value != null && !value.isBlank() && VALID_COMPONENT_PART.matcher(value.trim()).matches();
    }

    public static boolean isSupportedMediaCommand(String command) {
        return command != null && MEDIA_COMMANDS.contains(command.trim().toLowerCase(Locale.ROOT));
    }

    private static void normalize(AppConfig config) {
        if (config.network == null) {
            config.network = new AppConfig.Network();
        }
        if (config.screen == null) {
            config.screen = new AppConfig.Screen();
        }
        if (config.camera == null) {
            config.camera = new AppConfig.Camera();
        }
        if (config.autoUnlock == null) {
            config.autoUnlock = new AppConfig.AutoUnlock();
        }
        if (config.pages == null) {
            config.pages = new ArrayList<>();
        }
        if (config.appBindings == null) {
            config.appBindings = new ArrayList<>();
        }
        for (AppConfig.PageConfig page : config.pages) {
            if (page == null) {
                continue;
            }
            if (page.grid == null) {
                page.grid = new AppConfig.Grid();
            }
            if (page.buttons == null) {
                page.buttons = new ArrayList<>();
            }
        }
    }

    private static void validate(AppConfig config) throws IOException {
        List<String> errors = new ArrayList<>();
        Set<String> pageIds = new HashSet<>();

        if (config.pages.isEmpty()) {
            errors.add("pages 不能为空，至少需要一个页面");
        }
        for (AppConfig.PageConfig page : config.pages) {
            if (page == null) {
                errors.add("pages 中包含空页面条目");
                continue;
            }
            if (page.id == null || page.id.isBlank()) {
                errors.add("存在 id 为空的页面");
                continue;
            }
            if (!pageIds.add(page.id)) {
                errors.add("页面 id 重复：" + page.id);
            }
            if (page.title == null || page.title.isBlank()) {
                page.title = page.id;
            }
            if (page.grid.rows < 1 || page.grid.rows > 20) {
                errors.add("页面 " + page.id + " 的 grid.rows 需在 1~20");
            }
            if (page.grid.cols < 1 || page.grid.cols > 12) {
                errors.add("页面 " + page.id + " 的 grid.cols 需在 1~12");
            }
            Set<String> buttonIds = new HashSet<>();
            for (AppConfig.ButtonConfig button : page.buttons) {
                if (button == null) {
                    errors.add("页面 " + page.id + " 包含空按钮条目");
                    continue;
                }
                if (button.id == null || button.id.isBlank()) {
                    errors.add("页面 " + page.id + " 存在 id 为空的按钮");
                    continue;
                }
                if (!buttonIds.add(button.id)) {
                    errors.add("页面 " + page.id + " 的按钮 id 重复：" + button.id);
                }
                if (button.label == null || button.label.isBlank()) {
                    button.label = button.id;
                }
                if (button.bgColor == null || button.bgColor.isBlank()) {
                    button.bgColor = "#1E293B";
                }
                if (button.state == null || button.state.isBlank()) {
                    button.state = "normal";
                }
                validateAction(page.id, button, errors);
            }
        }

        if (config.defaultPageId == null || !pageIds.contains(config.defaultPageId)) {
            for (AppConfig.PageConfig page : config.pages) {
                if (page != null && page.id != null && !page.id.isBlank()) {
                    config.defaultPageId = page.id;
                    break;
                }
            }
        }

        AppConfig.Network network = config.network;
        if (network.wsPort < 1 || network.wsPort > 65535) {
            errors.add("network.wsPort 需在 1~65535");
        }
        if (network.httpPort < 1 || network.httpPort > 65535) {
            errors.add("network.httpPort 需在 1~65535");
        }
        if (network.wsPort == network.httpPort) {
            errors.add("network.wsPort 与 network.httpPort 不能相同");
        }
        if (network.adbExecutable == null || network.adbExecutable.isBlank()) {
            network.adbExecutable = "adb";
        }
        if (network.reversePollMs < 1000) {
            network.reversePollMs = 1000;
        }
        if (config.screen.ffmpegExecutable == null || config.screen.ffmpegExecutable.isBlank()) {
            config.screen.ffmpegExecutable = "ffmpeg";
        }
        if (config.screen.monitor < -1 || config.screen.monitor > 15) {
            errors.add("screen.monitor 需在 -1~15（-1 表示整块桌面，0 起为显示器序号）");
        }
        normalizeScreen(config.screen, errors);
        normalizeCamera(config.camera, errors);
        normalizeAutoUnlock(config.autoUnlock, errors);

        List<AppConfig.AppBinding> validBindings = new ArrayList<>();
        for (AppConfig.AppBinding binding : config.appBindings) {
            if (binding == null || binding.process == null || binding.process.isBlank()
                    || binding.pageId == null || !pageIds.contains(binding.pageId)) {
                log.warn("忽略无效的应用绑定：{} -> {}",
                        binding == null ? null : binding.process,
                        binding == null ? null : binding.pageId);
                continue;
            }
            validBindings.add(binding);
        }
        config.appBindings = validBindings;

        if (!errors.isEmpty()) {
            throw new IOException("配置校验失败：" + String.join("；", errors));
        }
    }

    /** 推流参数归一化：分辨率取偶数（yuv420p 要求），算法/预设写错时静默回退 */
    private static void normalizeScreen(AppConfig.Screen screen, List<String> errors) {
        if (screen.maxWidth < 160 || screen.maxWidth > 7680) {
            errors.add("screen.maxWidth 需在 160~7680");
        }
        if (screen.maxHeight < 120 || screen.maxHeight > 4320) {
            errors.add("screen.maxHeight 需在 120~4320");
        }
        screen.maxWidth = Math.max(2, screen.maxWidth & ~1);
        screen.maxHeight = Math.max(2, screen.maxHeight & ~1);
        if (screen.usbFps < 1 || screen.usbFps > 120) {
            errors.add("screen.usbFps 需在 1~120");
        }
        if (screen.lanFps < 1 || screen.lanFps > 120) {
            errors.add("screen.lanFps 需在 1~120");
        }
        if (screen.maxBitrateKbps < 200 || screen.maxBitrateKbps > 50000) {
            errors.add("screen.maxBitrateKbps 需在 200~50000");
        }
        if (screen.x264Threads < 0 || screen.x264Threads > 64) {
            errors.add("screen.x264Threads 需在 0~64（0 = 自动）");
        }
        if (screen.scaleFlags == null || !SCALE_FLAGS.contains(screen.scaleFlags)) {
            log.warn("screen.scaleFlags 不受支持（{}），回退 fast_bilinear", screen.scaleFlags);
            screen.scaleFlags = "fast_bilinear";
        }
        if (screen.x264Preset == null || !X264_PRESETS.contains(screen.x264Preset)) {
            log.warn("screen.x264Preset 不受支持（{}），回退 ultrafast", screen.x264Preset);
            screen.x264Preset = "ultrafast";
        }
    }

    /** 虚拟摄像头参数校验与归一化（softcam 要求宽高为 4 的倍数） */
    private static void normalizeCamera(AppConfig.Camera camera, List<String> errors) {
        if (camera.rtspPort < 1024 || camera.rtspPort > 65535) {
            errors.add("camera.rtspPort 需在 1024~65535");
        }
        if (camera.width < 320 || camera.width > 3840) {
            errors.add("camera.width 需在 320~3840");
        }
        if (camera.height < 240 || camera.height > 2160) {
            errors.add("camera.height 需在 240~2160");
        }
        camera.width = Math.max(320, camera.width & ~3);
        camera.height = Math.max(240, camera.height & ~3);
        if (camera.fps < 5 || camera.fps > 60) {
            errors.add("camera.fps 需在 5~60");
        }
        if (camera.bitrateKbps < 300 || camera.bitrateKbps > 25000) {
            errors.add("camera.bitrateKbps 需在 300~25000");
        }
        String facing = camera.facing == null ? "front" : camera.facing.trim().toLowerCase(Locale.ROOT);
        camera.facing = "back".equals(facing) ? "back" : "front";
        int rot = ((camera.rotation % 360) + 360) % 360;
        camera.rotation = (rot / 90) * 90;
    }

    private static void normalizeAutoUnlock(AppConfig.AutoUnlock unlock, List<String> errors) {
        unlock.triggerMode = "on_startup".equalsIgnoreCase(unlock.triggerMode)
                ? "on_startup" : "on_connect";
        if (unlock.password == null) {
            unlock.password = "";
        }
        unlock.wirelessEndpoint = unlock.wirelessEndpoint == null
                ? "" : unlock.wirelessEndpoint.trim();
        if (!unlock.wirelessEndpoint.isEmpty() && !isValidHostPort(unlock.wirelessEndpoint)) {
            errors.add("autoUnlock.wirelessEndpoint 格式需为 IP:端口（如 10.26.3.135:33007）");
        }
        if (unlock.packageName == null || unlock.packageName.isBlank()) {
            unlock.packageName = "com.phoneconsole.client";
        } else {
            unlock.packageName = unlock.packageName.trim();
            if (!isValidComponentPart(unlock.packageName)) {
                errors.add("autoUnlock.packageName 包含非法字符");
            }
        }
        if (unlock.activityName == null || unlock.activityName.isBlank()) {
            unlock.activityName = "com.phoneconsole.client.MainActivity";
        } else {
            unlock.activityName = unlock.activityName.trim();
            if (!isValidComponentPart(unlock.activityName)) {
                errors.add("autoUnlock.activityName 包含非法字符");
            }
        }
    }

    public static boolean isValidHostPort(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        String trimmed = endpoint.trim();
        int idx = trimmed.lastIndexOf(':');
        if (idx <= 0 || idx >= trimmed.length() - 1) {
            return false;
        }
        String host = trimmed.substring(0, idx).trim();
        String portText = trimmed.substring(idx + 1).trim();
        if (host.isEmpty() || host.matches(".*\\s+.*") || !portText.matches("\\d+")) {
            return false;
        }
        try {
            int port = Integer.parseInt(portText);
            return port >= 1 && port <= 65535;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void validateAction(String pageId, AppConfig.ButtonConfig button, List<String> errors) {
        String where = "按钮 " + pageId + "/" + button.id;
        AppConfig.ActionConfig action = button.action;
        if (action == null || action.type == null || action.type.isBlank()) {
            errors.add(where + " 缺少 action.type");
            return;
        }
        String type = action.type.toLowerCase(Locale.ROOT);
        if (!ACTION_TYPES.contains(type)) {
            errors.add(where + " 的 action.type 无效：" + action.type);
            return;
        }
        switch (type) {
            case "hotkey" -> {
                if (action.keys == null || action.keys.isEmpty()) {
                    errors.add(where + " 的 hotkey 缺少 keys");
                } else {
                    for (String k : action.keys) {
                        if (k == null || k.isBlank() || !KeySimulator.isSupportedKey(k)) {
                            errors.add(where + " 包含不支持的按键：" + k);
                        }
                    }
                }
            }
            case "media" -> {
                if (action.command == null || action.command.isBlank()) {
                    errors.add(where + " 的 media 缺少 command");
                } else if (!MEDIA_COMMANDS.contains(action.command.toLowerCase(Locale.ROOT))) {
                    errors.add(where + " 的媒体命令不受支持：" + action.command);
                }
            }
            case "url" -> {
                if (action.target == null || action.target.isBlank()) {
                    errors.add(where + " 的 url 缺少 target");
                } else {
                    try {
                        URI uri = URI.create(action.target.trim());
                        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                        if ((!"http".equals(scheme) && !"https".equals(scheme))
                                || uri.getHost() == null || uri.getHost().isBlank()) {
                            errors.add(where + " 的 url 仅支持完整 http/https 地址：" + action.target);
                        }
                    } catch (IllegalArgumentException e) {
                        errors.add(where + " 的 url 格式无效：" + action.target);
                    }
                }
            }
            default -> {
                if (action.target == null || action.target.isBlank()) {
                    errors.add(where + " 的 " + type + " 缺少 target");
                }
            }
        }
    }

    private static String readTemplate() throws IOException {
        try (InputStream in = ConfigStore.class.getResourceAsStream("/config.default.json")) {
            if (in == null) {
                throw new IOException("classpath 中缺少 config.default.json 模板");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
