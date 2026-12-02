package com.phoneconsole.pc.runtime;

import com.google.gson.JsonObject;
import com.phoneconsole.pc.camera.CameraBridgeService;
import com.phoneconsole.pc.config.AppConfig;
import com.phoneconsole.pc.config.ConfigStore;
import com.phoneconsole.pc.core.ActionEngine;
import com.phoneconsole.pc.net.AdbAutoUnlockService;
import com.phoneconsole.pc.net.AdbPortForwarder;
import com.phoneconsole.pc.net.ControlWebSocketServer;
import com.phoneconsole.pc.telemetry.WindowWatcher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 服务端管理页的运行时入口：状态查询、配置热重载、日志与退出。
 * <p>
 * 配置对象整体替换（volatile），各组件通过 setConfig 拿到新快照，
 * 避免运行中修改集合导致并发问题。
 */
public final class ConsoleRuntime {

    private final Path configPath;
    private final ActionEngine engine;
    private final ControlWebSocketServer wsServer;
    private final AdbPortForwarder adb;
    private final AdbAutoUnlockService autoUnlock;
    private final WindowWatcher watcher;
    private final CameraBridgeService cameraBridge;
    private final ShortcutManager shortcutManager = new ShortcutManager();
    private final long startedAt = System.currentTimeMillis();
    /** 实际监听的端口，配置里改端口需重启才会变化 */
    private final int boundWsPort;
    private final int boundHttpPort;

    private volatile AppConfig config;
    private volatile boolean shuttingDown;

    public ConsoleRuntime(Path configPath,
            AppConfig config,
            ActionEngine engine,
            ControlWebSocketServer wsServer,
            AdbPortForwarder adb,
            AdbAutoUnlockService autoUnlock,
            WindowWatcher watcher,
            CameraBridgeService cameraBridge) {
        this.configPath = configPath;
        this.config = config;
        this.engine = engine;
        this.wsServer = wsServer;
        this.adb = adb;
        this.autoUnlock = autoUnlock;
        this.watcher = watcher;
        this.cameraBridge = cameraBridge;
        this.boundWsPort = config.network.wsPort;
        this.boundHttpPort = config.network.httpPort;
        Thread initShortcut = new Thread(shortcutManager::refresh, "shortcut-status-init");
        initShortcut.setDaemon(true);
        initShortcut.start();
    }

    public AppConfig config() {
        return config;
    }

    public Path configPath() {
        return configPath;
    }

    /** 实际监听的 WebSocket 端口（供扫码连接生成地址） */
    public int wsPort() {
        return boundWsPort;
    }

    public AdbPortForwarder adb() {
        return adb;
    }

    /** 服务状态：端口、在线设备数、配置路径、ADB 快照 */
    public Map<String, Object> status() {
        AppConfig snapshot = config;
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("ok", true);
        status.put("startedAt", startedAt);
        status.put("uptimeMs", System.currentTimeMillis() - startedAt);
        status.put("configPath", configPath.toAbsolutePath().toString());
        status.put("configModified", lastModified());
        status.put("wsPort", boundWsPort);
        status.put("httpPort", boundHttpPort);
        status.put("configWsPort", snapshot.network.wsPort);
        status.put("configHttpPort", snapshot.network.httpPort);
        status.put("adbExecutable", snapshot.network.adbExecutable);
        status.put("reversePollMs", snapshot.network.reversePollMs);
        status.put("clients", wsServer.clientCount());
        status.put("webClients", wsServer.webClientCount());
        status.put("adb", adb.statusMap());
        status.put("autoUnlock", autoUnlock != null ? autoUnlock.statusMap() : Map.of("enabled", false));
        status.put("camera", cameraBridge != null ? cameraBridge.statusMap() : Map.of("enabled", false));
        status.put("shortcut", shortcutManager.cachedStatus());
        status.put("logCount", LogBuffer.get().size());
        status.put("shuttingDown", shuttingDown);
        return status;
    }

    public Map<String, Object> shortcutStatus() {
        return shortcutManager.status();
    }

    public Map<String, Object> updateShortcut(JsonObject body) {
        String action = body.has("action") && !body.get("action").isJsonNull()
                ? body.get("action").getAsString().trim()
                : "bind";
        if ("unbind".equalsIgnoreCase(action)) {
            boolean removeDesktop = !body.has("removeDesktop") || body.get("removeDesktop").getAsBoolean();
            boolean disableAutoStart = !body.has("disableAutoStart") || body.get("disableAutoStart").getAsBoolean();
            return shortcutManager.unbind(removeDesktop, disableAutoStart);
        }
        String hotkey = body.has("hotkey") && !body.get("hotkey").isJsonNull()
                ? body.get("hotkey").getAsString()
                : "";
        boolean desktopShortcut = body.has("desktopShortcut") && body.get("desktopShortcut").getAsBoolean();
        boolean autoStart = body.has("autoStart") && body.get("autoStart").getAsBoolean();
        return shortcutManager.bind(hotkey, desktopShortcut, autoStart);
    }

    /** 触发静默重启：先拉起等待当前进程退出的后台启动器，再正常退出当前 JVM */
    public Map<String, Object> requestRestart() {
        if (shuttingDown) {
            return failure("服务端已在退出流程中");
        }
        if (!ShortcutManager.spawnSilentRestart()) {
            return failure("未能启动后台重启脚本，请检查 pc-server/launch-silent.vbs");
        }
        LogBuffer.get().warn("ADMIN", "网页端请求重启，服务将在 0.3 秒后静默重启");
        requestShutdown();
        return success("已触发静默重启，请稍候数秒");
    }

    public Map<String, Object> cameraStatus() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("camera", cameraBridge != null ? cameraBridge.statusMap() : Map.of("enabled", false));
        return payload;
    }

    public Map<String, Object> cameraControl(String action, JsonObject params) {
        if (cameraBridge == null) {
            return failure("虚拟摄像头服务未初始化");
        }
        return cameraBridge.handleWebCommand(action, params);
    }

    public String configContent() {
        return ConfigStore.toRedactedJson(config);
    }

    /** 校验 -> 落盘 -> 热重载；失败时保持运行中的旧配置不变 */
    public synchronized Map<String, Object> saveConfig(String rawJson) {
        AppConfig parsed;
        try {
            parsed = ConfigStore.parse(rawJson);
        } catch (IOException e) {
            LogBuffer.get().warn("ADMIN", "配置校验未通过：" + e.getMessage());
            return failure(e.getMessage());
        }
        AppConfig previous = config;
        if (parsed.autoUnlock != null && ConfigStore.PASSWORD_MASK.equals(parsed.autoUnlock.password)) {
            parsed.autoUnlock.password = (previous != null && previous.autoUnlock != null
                    && previous.autoUnlock.password != null)
                    ? previous.autoUnlock.password
                    : "";
        }
        return saveParsedConfig(parsed, "配置已保存并热重载", true);
    }

    /** 来自管理网页或手机端的 USB 自动亮屏解锁设置变更 */
    public synchronized Map<String, Object> updateUsbUnlock(JsonObject params) {
        AppConfig parsed = ConfigStore.copy(config);
        if (parsed.autoUnlock == null) {
            parsed.autoUnlock = new AppConfig.AutoUnlock();
        }
        if (params != null) {
            try {
                if (hasValue(params, "enabled")) {
                    parsed.autoUnlock.enabled = params.get("enabled").getAsBoolean();
                }
                if (hasValue(params, "triggerMode")) {
                    String mode = params.get("triggerMode").getAsString().trim();
                    parsed.autoUnlock.triggerMode = "on_startup".equalsIgnoreCase(mode) ? "on_startup" : "on_connect";
                }
                if (hasValue(params, "swipeToUnlock")) {
                    parsed.autoUnlock.swipeToUnlock = params.get("swipeToUnlock").getAsBoolean();
                }
                if (hasValue(params, "launchApp")) {
                    parsed.autoUnlock.launchApp = params.get("launchApp").getAsBoolean();
                }
                if (hasValue(params, "packageName")) {
                    String pkg = params.get("packageName").getAsString().trim();
                    if (!pkg.isEmpty()) {
                        if (!ConfigStore.isValidComponentPart(pkg)) {
                            return failure("packageName 包含非法字符");
                        }
                        parsed.autoUnlock.packageName = pkg;
                    }
                }
                if (hasValue(params, "activityName")) {
                    String act = params.get("activityName").getAsString().trim();
                    if (!act.isEmpty()) {
                        if (!ConfigStore.isValidComponentPart(act)) {
                            return failure("activityName 包含非法字符");
                        }
                        parsed.autoUnlock.activityName = act;
                    }
                }
                boolean clearPwd = hasValue(params, "clearPassword") && params.get("clearPassword").getAsBoolean();
                if (clearPwd) {
                    parsed.autoUnlock.password = "";
                } else if (hasValue(params, "password")) {
                    String pwd = params.get("password").getAsString();
                    if (!pwd.isEmpty() && !ConfigStore.PASSWORD_MASK.equals(pwd)) {
                        parsed.autoUnlock.password = pwd;
                    }
                }
                if (hasValue(params, "wirelessEnabled")) {
                    parsed.autoUnlock.wirelessEnabled = params.get("wirelessEnabled").getAsBoolean();
                }
                if (hasValue(params, "wirelessEndpoint")) {
                    String endpoint = params.get("wirelessEndpoint").getAsString().trim();
                    if (!endpoint.isEmpty() && !ConfigStore.isValidHostPort(endpoint)) {
                        return failure("无线调试地址格式需为 IP:端口（如 10.26.3.135:33007）");
                    }
                    parsed.autoUnlock.wirelessEndpoint = endpoint;
                }
                if (hasValue(params, "wirelessMdnsAutoDiscover")) {
                    parsed.autoUnlock.wirelessMdnsAutoDiscover = params.get("wirelessMdnsAutoDiscover").getAsBoolean();
                }
            } catch (RuntimeException e) {
                return failure("自动解锁参数格式无效：" + e.getMessage());
            }
        }
        try {
            parsed = ConfigStore.parse(ConfigStore.toJson(parsed));
        } catch (IOException e) {
            return failure(e.getMessage());
        }
        if (adb != null) {
            adb.resetWirelessBackoff();
        }
        return saveParsedConfig(parsed, "自动唤醒与无线调试设置已保存", true);
    }

    /** 来自手机端或网页端的自定义按键新增（统一在 ConsoleRuntime 锁内修改与原子落盘） */
    public synchronized Map<String, Object> addDeckButton(String pageId, String label, String actionType,
                                                          String target, String bgColorHex) {
        String safeLabel = label == null ? "" : label.trim();
        String safeType = actionType == null ? "" : actionType.trim().toLowerCase(Locale.ROOT);
        String safeTarget = target == null ? "" : target.trim();
        String safeBg = bgColorHex == null || bgColorHex.isBlank() ? "#1E293B" : bgColorHex.trim();
        if (safeLabel.isEmpty() || safeType.isEmpty() || safeTarget.isEmpty()) {
            return failure("新增按键参数不完整");
        }
        AppConfig.ActionConfig action = new AppConfig.ActionConfig();
        action.type = safeType;
        switch (safeType) {
            case "hotkey" -> {
                List<String> keys = Arrays.stream(safeTarget.toLowerCase(Locale.ROOT).split("\\+"))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList();
                if (keys.isEmpty()) {
                    return failure("hotkey 缺少有效按键");
                }
                action.keys = keys;
            }
            case "media" -> {
                String cmd = safeTarget.toLowerCase(Locale.ROOT);
                if (!ConfigStore.isSupportedMediaCommand(cmd)) {
                    return failure("不支持的媒体指令：" + safeTarget);
                }
                action.command = cmd;
            }
            case "launch", "url", "script" -> action.target = safeTarget;
            default -> {
                return failure("不支持的动作类型：" + safeType);
            }
        }

        AppConfig next = ConfigStore.copy(config);
        AppConfig.PageConfig page = (pageId == null || pageId.isBlank()) ? next.defaultPage() : next.page(pageId);
        if (page == null) {
            return failure("页面不存在：" + pageId);
        }
        AppConfig.ButtonConfig button = new AppConfig.ButtonConfig();
        button.id = "custom_" + UUID.randomUUID().toString().substring(0, 8);
        button.label = safeLabel;
        button.bgColor = safeBg;
        button.state = "normal";
        button.action = action;
        if (page.buttons == null) {
            page.buttons = new ArrayList<>();
        }
        page.buttons.add(button);
        try {
            next = ConfigStore.parse(ConfigStore.toJson(next));
        } catch (IOException e) {
            return failure(e.getMessage());
        }
        Map<String, Object> res = saveParsedConfig(next, "已新增自定义按键：" + safeLabel, false);
        if (Boolean.TRUE.equals(res.get("ok")) && wsServer != null) {
            wsServer.broadcastLayout(page.id);
        }
        return res;
    }

    /** 来自手机端或网页端的自定义按键删除（统一在 ConsoleRuntime 锁内修改与原子落盘） */
    public synchronized Map<String, Object> deleteDeckButton(String pageId, String buttonId) {
        String safeButtonId = buttonId == null ? "" : buttonId.trim();
        if (safeButtonId.isEmpty()) {
            return failure("缺少 buttonId");
        }
        AppConfig next = ConfigStore.copy(config);
        AppConfig.PageConfig page = (pageId == null || pageId.isBlank()) ? next.defaultPage() : next.page(pageId);
        if (page == null || page.buttons == null) {
            return failure("页面不存在");
        }
        boolean removed = page.buttons.removeIf(b -> b != null && safeButtonId.equals(b.id));
        if (!removed) {
            return failure("未找到按钮：" + safeButtonId);
        }
        try {
            next = ConfigStore.parse(ConfigStore.toJson(next));
        } catch (IOException e) {
            return failure(e.getMessage());
        }
        Map<String, Object> res = saveParsedConfig(next, "已删除自定义按键：" + safeButtonId, false);
        if (Boolean.TRUE.equals(res.get("ok")) && wsServer != null) {
            wsServer.broadcastLayout(page.id);
        }
        return res;
    }

    private static boolean hasValue(JsonObject obj, String key) {
        return obj != null && obj.has(key) && !obj.get(key).isJsonNull();
    }

    public Map<String, Object> triggerUsbUnlockNow() {
        return triggerUsbUnlockNow("all");
    }

    public Map<String, Object> triggerUsbUnlockNow(String mode) {
        if (autoUnlock == null) {
            return failure("自动解锁服务未初始化");
        }
        return autoUnlock.triggerNow(mode);
    }

    public Map<String, Object> pairWireless(JsonObject params) {
        String endpoint = strParam(params, "endpoint", "");
        String code = strParam(params, "pairCode", strParam(params, "code", ""));
        Map<String, Object> raw = adb.pairWireless(endpoint, code);
        if (autoUnlock != null) {
            autoUnlock.notifyStateChanged();
        }
        return appendAutoUnlock(raw);
    }

    public Map<String, Object> connectWireless(JsonObject params) {
        String endpoint = strParam(params, "endpoint", "");
        if (endpoint.isEmpty() && config.autoUnlock != null && config.autoUnlock.wirelessEndpoint != null) {
            endpoint = config.autoUnlock.wirelessEndpoint.trim();
        }
        boolean allowMdns = params != null && params.has("allowMdns") && !params.get("allowMdns").isJsonNull()
                ? params.get("allowMdns").getAsBoolean()
                : (config.autoUnlock == null || config.autoUnlock.wirelessMdnsAutoDiscover);
        Map<String, Object> raw = adb.connectWireless(endpoint, allowMdns);
        if (autoUnlock != null) {
            autoUnlock.notifyStateChanged();
        }
        return appendAutoUnlock(raw);
    }

    public Map<String, Object> disconnectWireless(JsonObject params) {
        String endpoint = strParam(params, "endpoint", "");
        if (endpoint.isEmpty() && config.autoUnlock != null && config.autoUnlock.wirelessEndpoint != null) {
            endpoint = config.autoUnlock.wirelessEndpoint.trim();
        }
        Map<String, Object> raw = adb.disconnectWireless(endpoint);
        if (autoUnlock != null) {
            autoUnlock.notifyStateChanged();
        }
        return appendAutoUnlock(raw);
    }

    private Map<String, Object> appendAutoUnlock(Map<String, Object> raw) {
        Map<String, Object> result = new LinkedHashMap<>(raw);
        if (autoUnlock != null) {
            result.put("autoUnlock", autoUnlock.statusMap());
        }
        return result;
    }

    private static String strParam(JsonObject params, String key, String fallback) {
        if (params != null && params.has(key) && !params.get(key).isJsonNull()) {
            return params.get(key).getAsString().trim();
        }
        return fallback;
    }

    private Map<String, Object> saveParsedConfig(AppConfig parsed, String message, boolean reloadLayout) {
        AppConfig previous = config;
        try {
            ConfigStore.save(configPath, parsed);
        } catch (IOException e) {
            LogBuffer.get().error("ADMIN", "写入 config.json 失败：" + e.getMessage());
            return failure("写入 config.json 失败：" + e.getMessage());
        }

        config = parsed;
        if (engine != null) {
            engine.setConfig(parsed);
        }
        if (wsServer != null) {
            wsServer.setConfig(parsed);
        }
        if (watcher != null) {
            watcher.setConfig(parsed);
        }
        if (adb != null) {
            adb.setNetwork(parsed.network);
            adb.setForwardPort(parsed.camera != null && parsed.camera.enabled ? parsed.camera.rtspPort : 0);
        }
        if (cameraBridge != null) {
            cameraBridge.onConfigReloaded(parsed);
        }
        if (autoUnlock != null) {
            autoUnlock.notifyStateChanged();
        }
        if (reloadLayout && wsServer != null) {
            wsServer.reloadLayout();
        }

        List<String> warnings = new ArrayList<>();
        if (previous != null && networkChanged(previous.network, parsed.network)) {
            warnings.add("network 中的端口 / adb 路径 / 轮询间隔需重启服务后生效");
        }
        LogBuffer.get().info("ADMIN", message + "：" + configPath.toAbsolutePath());

        Map<String, Object> result = success(message);
        result.put("warnings", warnings);
        result.put("configModified", lastModified());
        result.put("autoUnlock", autoUnlock != null ? autoUnlock.statusMap() : Map.of());
        return result;
    }

    public Map<String, Object> logs(long since, int limit) {
        List<LogBuffer.Entry> entries = LogBuffer.get().since(since, limit);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("entries", entries);
        result.put("lastSeq", LogBuffer.get().lastSeq());
        return result;
    }

    public Map<String, Object> clearLogs() {
        LogBuffer.get().clear();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("lastSeq", LogBuffer.get().lastSeq());
        return result;
    }

    /** 先返回 HTTP 响应，再由独立线程触发 JVM 退出（走既有的关闭钩子） */
    public void requestShutdown() {
        if (shuttingDown) {
            return;
        }
        shuttingDown = true;
        LogBuffer.get().warn("ADMIN", "网页端请求退出，服务将在 0.3 秒后停止");
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            System.exit(0);
        }, "web-shutdown");
        thread.setDaemon(true);
        thread.start();
    }

    private boolean networkChanged(AppConfig.Network before, AppConfig.Network after) {
        return before.wsPort != after.wsPort
                || before.httpPort != after.httpPort
                || !String.valueOf(before.adbExecutable).equals(String.valueOf(after.adbExecutable))
                || before.reversePollMs != after.reversePollMs;
    }

    private long lastModified() {
        try {
            return Files.getLastModifiedTime(configPath).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private Map<String, Object> success(String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("message", message);
        return result;
    }

    private Map<String, Object> failure(String error) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", error);
        return result;
    }
}
