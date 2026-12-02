package com.phoneconsole.pc.net;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.phoneconsole.pc.camera.CameraBridgeService;
import com.phoneconsole.pc.config.AppConfig;
import com.phoneconsole.pc.config.ConfigStore;
import com.phoneconsole.pc.core.ActionEngine;
import com.phoneconsole.pc.core.KeySimulator;
import com.phoneconsole.pc.core.MouseController;
import com.phoneconsole.pc.protocol.ActionMessage;
import com.phoneconsole.pc.protocol.LayoutMessage;
import com.phoneconsole.pc.protocol.ScreenDevicesMessage;
import com.phoneconsole.pc.protocol.ScreenStateMessage;
import com.phoneconsole.pc.protocol.ScreenStatsMessage;
import com.phoneconsole.pc.protocol.SessionMessage;
import com.phoneconsole.pc.runtime.LogBuffer;
import com.phoneconsole.pc.screen.H264ScreenStreamer;
import com.phoneconsole.pc.screen.ScreenTargets;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 手机端长连接入口：下发页面布局、接收触控动作、广播遥测与按钮状态。
 */
public class ControlWebSocketServer extends WebSocketServer {

    private static final Logger log = LoggerFactory.getLogger(ControlWebSocketServer.class);

    private final Gson gson = new Gson();
    private volatile AppConfig config;
    private final ActionEngine engine;
    /** 自定义按键增删后的配置落盘回调，由 Main 注入 */
    private volatile Consumer<AppConfig> configPersister;

    @FunctionalInterface
    public interface DeckAddHandler {
        Map<String, Object> add(String pageId, String label, String actionType, String target, String bgColorHex);
    }

    @FunctionalInterface
    public interface DeckDeleteHandler {
        Map<String, Object> delete(String pageId, String buttonId);
    }

    private static final String CLIENT_PENDING = "pending";
    private static final String CLIENT_WEB = "web";
    private static final String CLIENT_PHONE = "phone";
    /** 每条连接的客户端类型：初始为 pending，收到 client_hello / camera_state 后确立为 web 或 phone */
    private final Map<WebSocket, String> clientKinds = new ConcurrentHashMap<>();
    /** 每条手机连接最近一次下发的通道类型（usb | wireless_adb | lan） */
    private final Map<WebSocket, String> clientTransports = new ConcurrentHashMap<>();
    /** 遥测快照提供方：连接建立时立即给新客户端一帧 */
    private volatile java.util.function.Supplier<String> telemetrySource;
    private volatile CameraBridgeService cameraBridge;
    private volatile java.util.function.BooleanSupplier wiredAdbCheck;
    private volatile java.util.function.Supplier<Map<String, Object>> usbUnlockStatusSource;
    private volatile Function<JsonObject, Map<String, Object>> usbUnlockConfigHandler;
    private volatile Function<String, Map<String, Object>> usbUnlockTestHandler;
    private volatile DeckAddHandler deckAddHandler;
    private volatile DeckDeleteHandler deckDeleteHandler;
    private volatile Consumer<String> pageSwitchListener;
    private volatile Consumer<Exception> fatalErrorHandler;
    private volatile int expectedHttpPort;
    private final ExecutorService asyncTasks = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ws-async");
        t.setDaemon(true);
        return t;
    });

    public void setTelemetrySource(java.util.function.Supplier<String> source) {
        this.telemetrySource = source;
    }

    public void setCameraBridge(CameraBridgeService cameraBridge) {
        this.cameraBridge = cameraBridge;
    }

    public void setWiredAdbSupplier(java.util.function.BooleanSupplier check) {
        this.wiredAdbCheck = check;
    }

    public void setUsbUnlockBridge(java.util.function.Supplier<Map<String, Object>> statusSource,
                                   Function<JsonObject, Map<String, Object>> configHandler,
                                   Function<String, Map<String, Object>> testHandler) {
        this.usbUnlockStatusSource = statusSource;
        this.usbUnlockConfigHandler = configHandler;
        this.usbUnlockTestHandler = testHandler;
    }

    public void setDeckKeyHandlers(DeckAddHandler addHandler, DeckDeleteHandler deleteHandler) {
        this.deckAddHandler = addHandler;
        this.deckDeleteHandler = deleteHandler;
    }

    public void setPageSwitchListener(Consumer<String> listener) {
        this.pageSwitchListener = listener;
    }

    public void setFatalErrorHandler(Consumer<Exception> handler) {
        this.fatalErrorHandler = handler;
    }

    public void setHttpPort(int httpPort) {
        this.expectedHttpPort = httpPort;
    }

    public AppConfig currentConfig() {
        return config;
    }

    /** 通道帧率上限来自 config.json（screen.usbFps / screen.lanFps），改动后对后续订阅生效 */
    private static final int USB_FPS_FALLBACK = 30;
    private static final int LAN_FPS_FALLBACK = 24;

    /** 每个客户端各自订阅的（显示器, 帧率），互不影响 */
    private record Subscription(int monitor, int fps) {
        String key() {
            return monitor + "@" + fps;
        }
    }

    private final Map<WebSocket, Subscription> connMonitors = new ConcurrentHashMap<>();
    /** 同一（屏 + 帧率）的多个客户端共享一个 ffmpeg 进程 */
    private final Map<String, H264ScreenStreamer> streamers = new ConcurrentHashMap<>();
    private final ScreenTargets targets = new ScreenTargets();
    /** 由 Main 注入，用于手机端切换要显示的显示器 */
    private volatile com.phoneconsole.pc.telemetry.TelemetryService telemetry;
    private final Object configLock = new Object();
    private final Object streamerLock = new Object();
    /** 新客户端的默认采集目标：-1 = 整块桌面 */
    private volatile int selectedMonitor;

    /** 当前手机端展示的页面，用于新连接接入时同步 */
    private volatile String currentPageId;

    public ControlWebSocketServer(InetSocketAddress address, AppConfig config, ActionEngine engine) {
        super(address);
        this.config = config;
        this.engine = engine;
        this.currentPageId = config.defaultPageId;
        this.selectedMonitor = config.screen == null ? -1 : config.screen.monitor;
        this.expectedHttpPort = config.network != null ? config.network.httpPort : 8501;
        setReuseAddr(true);
        setConnectionLostTimeout(30);
        engine.setStateSink(this::broadcast);
    }

    /** 注入配置落盘回调：自定义按键增删后由 Main 负责写回 config.json */
    public void setConfigPersister(Consumer<AppConfig> persister) {
        this.configPersister = persister;
    }

    /** 配置热重载：替换快照，并更新后续新客户端使用的默认采集目标 */
    public void setConfig(AppConfig config) {
        if (config == null) {
            return;
        }
        AppConfig.Screen previousScreen;
        synchronized (configLock) {
            previousScreen = this.config == null ? null : this.config.screen;
            this.config = config;
        }
        if (screenChanged(previousScreen, config.screen)) {
            // 分辨率/缩放/预设/码率变更：重启编码进程让新参数立即生效
            for (H264ScreenStreamer streamer : streamers.values()) {
                streamer.restartEncoder();
            }
            LogBuffer.get().info("SCREEN", "推流参数已变更，正在重启编码器应用新参数");
        }
        int fromConfig = config.screen == null ? -1 : config.screen.monitor;
        if (fromConfig != selectedMonitor) {
            selectedMonitor = fromConfig;
            // 只影响之后发起的订阅，已在观看的客户端保持自己选的那块屏
            broadcastScreenDevices();
        }
    }

    /** 只比较影响单个编码进程的参数；帧率在订阅时确定，重新开始推流后生效 */
    private static boolean screenChanged(AppConfig.Screen before, AppConfig.Screen after) {
        if (before == null || after == null) {
            return before != after;
        }
        return before.maxWidth != after.maxWidth
                || before.maxHeight != after.maxHeight
                || before.maxBitrateKbps != after.maxBitrateKbps
                || before.x264Threads != after.x264Threads
                || !Objects.equals(before.scaleFlags, after.scaleFlags)
                || !Objects.equals(before.x264Preset, after.x264Preset)
                || !Objects.equals(before.ffmpegExecutable, after.ffmpegExecutable);
    }

    private AppConfig.Screen screenConfig() {
        AppConfig snapshot = config;
        return snapshot == null ? null : snapshot.screen;
    }

    private int usbFps() {
        AppConfig.Screen screen = screenConfig();
        int value = screen == null ? 0 : screen.usbFps;
        return value <= 0 ? USB_FPS_FALLBACK : Math.min(120, value);
    }

    private int lanFps() {
        AppConfig.Screen screen = screenConfig();
        int value = screen == null ? 0 : screen.lanFps;
        return value <= 0 ? LAN_FPS_FALLBACK : Math.min(120, value);
    }

    private void broadcastScreenDevices() {
        for (WebSocket conn : getConnections()) {
            sendScreenDevices(conn);
        }
    }

    /**
     * 在线手机端数量：连接后主动声明 client=web 的是浏览器控制端，
     * 不计入「在线设备」，避免把 PC 上的网页端当成一台手机。
     */
    public int clientCount() {
        int count = 0;
        for (String kind : clientKinds.values()) {
            if (!CLIENT_WEB.equals(kind)) {
                count++;
            }
        }
        return count;
    }

    /** 网页控制端（浏览器）连接数 */
    public int webClientCount() {
        int count = 0;
        for (String kind : clientKinds.values()) {
            if (CLIENT_WEB.equals(kind)) {
                count++;
            }
        }
        return count;
    }

    /** 配置热重载后重新校验当前页面并广播最新布局 */
    public void reloadLayout() {
        AppConfig snapshot = config;
        if (snapshot.page(currentPageId) == null) {
            currentPageId = snapshot.defaultPageId;
        }
        LayoutMessage layout = buildLayout(currentPageId);
        if (layout == null) {
            return;
        }
        currentPageId = layout.pageId;
        broadcast(gson.toJson(layout));
    }

    @Override
    public void onStart() {
        log.info("WebSocket 服务已启动，监听端口 {}", getPort());
        LogBuffer.get().info("WS", "WebSocket 服务监听 0.0.0.0:" + getPort());
    }

    @Override
    public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(
            WebSocket conn, Draft draft, ClientHandshake request) throws InvalidDataException {
        ServerHandshakeBuilder builder = super.onWebsocketHandshakeReceivedAsServer(conn, draft, request);
        String origin = request.getFieldValue("Origin");
        if (origin != null && !origin.isBlank()
                && !isAllowedOrigin(origin, request.getFieldValue("Host"),
                conn != null ? conn.getLocalSocketAddress() : null)) {
            log.warn("拒绝非法 Origin 的 WebSocket 连接：{}", origin);
            throw new InvalidDataException(CloseFrame.POLICY_VALIDATION, "Forbidden Origin");
        }
        return builder;
    }

    boolean isAllowedOrigin(String origin, String wsHostHeader, InetSocketAddress localAddress) {
        if (origin == null || origin.isBlank() || "null".equalsIgnoreCase(origin.trim())) {
            return false;
        }
        try {
            URI uri = URI.create(origin.trim());
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            String rawHost = uri.getHost();
            if (rawHost == null || rawHost.isBlank()) {
                return false;
            }
            String originHost = stripBrackets(rawHost).toLowerCase(Locale.ROOT);
            int originPort = uri.getPort();
            if (originPort <= 0) {
                originPort = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            }
            int httpPort = expectedHttpPort > 0 ? expectedHttpPort
                    : (config != null && config.network != null ? config.network.httpPort : 8501);
            int wsPort = getPort() > 0 ? getPort()
                    : (config != null && config.network != null ? config.network.wsPort : 8500);
            if (originPort != httpPort && originPort != wsPort) {
                return false;
            }
            if (isLoopbackHost(originHost)) {
                return true;
            }
            if (localAddress != null && localAddress.getAddress() != null
                    && originHost.equalsIgnoreCase(localAddress.getAddress().getHostAddress())) {
                return true;
            }
            String wsHost = extractHostName(wsHostHeader);
            if (!wsHost.isEmpty() && originHost.equalsIgnoreCase(wsHost) && isLocalInterfaceIp(originHost)) {
                return true;
            }
            return isLocalInterfaceIp(originHost);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String extractHostName(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return "";
        }
        String value = hostHeader.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            return end > 1 ? value.substring(1, end) : "";
        }
        int colon = value.lastIndexOf(':');
        return colon > 0 ? value.substring(0, colon) : value;
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equals(host) || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host)
                || host.startsWith("127.") || host.endsWith(".localhost");
    }

    private static boolean isLocalInterfaceIp(String host) {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nic.getInetAddresses())) {
                    if (host.equalsIgnoreCase(addr.getHostAddress())) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
            // ignore
        }
        return false;
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        clientKinds.put(conn, CLIENT_PENDING);
        String transportMode = resolveTransport(conn);
        clientTransports.put(conn, transportMode);
        String label = transportLabel(transportMode);
        log.info("客户端接入：{}（{} 通道）", conn.getRemoteSocketAddress(), label);
        LogBuffer.get().info("WS", "客户端接入（" + label + "）：" + conn.getRemoteSocketAddress());

        sendSession(conn, transportMode);

        java.util.function.Supplier<String> telemetry = telemetrySource;
        if (telemetry != null) {
            try {
                String frame = telemetry.get();
                if (frame != null && !frame.isBlank() && conn.isOpen()) {
                    conn.send(frame);
                }
            } catch (Exception e) {
                log.debug("首帧遥测下发失败：{}", e.getMessage());
            }
        }

        AppConfig snapshot = config;
        String pageId = currentPageId != null ? currentPageId : (snapshot == null ? null : snapshot.defaultPageId);
        LayoutMessage layout = buildLayout(pageId);
        if (layout != null && conn.isOpen()) {
            try {
                conn.send(gson.toJson(layout));
            } catch (Exception e) {
                log.debug("初始布局下发失败：{}", e.getMessage());
            }
        }
        sendScreenDevices(conn);
        sendUsbUnlockState(conn);
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        JsonObject json;
        try {
            json = JsonParser.parseString(message).getAsJsonObject();
        } catch (Exception e) {
            log.warn("无法解析消息：{}", message);
            return;
        }
        String type = strOf(json, "type", "");
        try {
            switch (type) {
                case "action" -> {
                    ActionMessage action = gson.fromJson(json, ActionMessage.class);
                    if (action != null) {
                        engine.handle(conn, action);
                    }
                }
                case "screen_control" -> handleScreenControl(conn, json);
                case "client_hello" -> {
                    String kind = strOf(json, "client", "");
                    if (CLIENT_WEB.equalsIgnoreCase(kind)) {
                        clientKinds.put(conn, CLIENT_WEB);
                        clientTransports.remove(conn);
                        log.info("网页控制端接入：{}", conn.getRemoteSocketAddress());
                        syncPhoneEndpointToCamera();
                    } else if ("android".equalsIgnoreCase(kind) || CLIENT_PHONE.equalsIgnoreCase(kind)) {
                        clientKinds.put(conn, CLIENT_PHONE);
                        String mode = resolveTransport(conn);
                        clientTransports.put(conn, mode);
                        sendSession(conn, mode);
                        sendUsbUnlockState(conn);
                        syncPhoneEndpointToCamera();
                    }
                }
                case "camera_state" -> handleCameraState(conn, json);
                case "camera_request" -> handleCameraRequest(json);
                case "layout_request" -> {
                    String pageId = strOf(json, "pageId", null);
                    if (pageId != null && !pageId.isBlank()) {
                        broadcastLayout(pageId);
                    }
                }
                case "hotkey" -> KeySimulator.pressCombo(strOf(json, "combo", ""));
                case "remote_text" -> KeySimulator.typeText(strOf(json, "text", ""), boolOf(json, "pressEnter", false));
                case "touchpad_move" -> MouseController.moveBy(intOf(json, "dx", 0), intOf(json, "dy", 0));
                case "touchpad_click" -> MouseController.click(strOf(json, "button", "left"));
                case "touchpad_scroll" -> MouseController.scroll(intOf(json, "deltaY", 0));
                case "select_display" -> {
                    if (telemetry != null) {
                        telemetry.selectDisplay(strOf(json, "id", ""));
                    }
                }
                case "mic_mute" -> engine.toggleMicMute();
                case "deck_key_add" -> handleDeckKeyAdd(json);
                case "deck_key_delete" -> handleDeckKeyDelete(json);
                case "usb_unlock_config" -> {
                    if (!CLIENT_WEB.equals(clientKinds.get(conn))) {
                        clientKinds.put(conn, CLIENT_PHONE);
                    }
                    Function<JsonObject, Map<String, Object>> handler = usbUnlockConfigHandler;
                    if (handler != null) {
                        submitAsync(() -> {
                            Map<String, Object> res = handler.apply(json);
                            sendUsbUnlockResult(conn, "config", res);
                        });
                    }
                }
                case "usb_unlock_test" -> {
                    if (!CLIENT_WEB.equals(clientKinds.get(conn))) {
                        clientKinds.put(conn, CLIENT_PHONE);
                    }
                    Function<String, Map<String, Object>> handler = usbUnlockTestHandler;
                    String mode = strOf(json, "mode", "all");
                    if (handler != null) {
                        submitAsync(() -> {
                            Map<String, Object> res = handler.apply(mode);
                            sendUsbUnlockResult(conn, "test", res);
                        });
                    }
                }
                default -> log.debug("忽略消息类型：{}", type);
            }
        } catch (Exception e) {
            log.warn("处理 WebSocket 消息异常（type={}）：{}", type, e.getMessage());
        }
    }

    private void submitAsync(Runnable task) {
        if (!asyncTasks.isShutdown()) {
            asyncTasks.submit(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    log.warn("异步 WebSocket 任务异常：{}", t.getMessage());
                }
            });
        }
    }

    private void sendUsbUnlockResult(WebSocket conn, String action, Map<String, Object> res) {
        if (conn == null || !conn.isOpen() || res == null) {
            return;
        }
        boolean ok = Boolean.TRUE.equals(res.get("ok"));
        Object msgObj = ok ? res.get("message") : res.get("error");
        String message = msgObj != null ? String.valueOf(msgObj) : (ok ? "操作成功" : "操作失败");
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "usb_unlock_result");
        payload.addProperty("action", action);
        payload.addProperty("ok", ok);
        payload.addProperty("message", message);
        try {
            conn.send(gson.toJson(payload));
        } catch (Exception ignored) {
            // ignore
        }
    }

    /** Main 启动时注入遥测服务，供 select_display 使用 */
    public void setTelemetry(com.phoneconsole.pc.telemetry.TelemetryService telemetry) {
        this.telemetry = telemetry;
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        String kind = clientKinds.remove(conn);
        clientTransports.remove(conn);
        log.info("客户端断开：code={} reason={} remote={}", code, reason, remote);
        LogBuffer.get().info("WS", "客户端断开：code=" + code + (reason == null || reason.isBlank() ? "" : " " + reason));
        engine.stopAllRepeats(conn);
        stopStreamer(conn);
        if (CLIENT_PHONE.equals(kind)) {
            syncPhoneEndpointToCamera();
        }
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        log.error("WebSocket 异常：{}", ex.getMessage());
        if (conn == null) {
            Consumer<Exception> handler = fatalErrorHandler;
            if (handler != null) {
                handler.accept(ex);
            }
            return;
        }
        engine.stopAllRepeats(conn);
        stopStreamer(conn);
        if (CLIENT_PHONE.equals(clientKinds.get(conn))) {
            syncPhoneEndpointToCamera();
        }
    }

    /** 向所有在线设备推送文本帧 */
    public void broadcast(String payload) {
        Collection<WebSocket> connections = getConnections();
        for (WebSocket conn : connections) {
            try {
                if (conn.isOpen()) {
                    conn.send(payload);
                }
            } catch (Exception e) {
                log.debug("推送失败：{}", e.getMessage());
            }
        }
    }

    /** 向所有在线手机端发送控制文本帧（仅发给已识别的手机端） */
    public void sendToPhones(JsonObject payload) {
        if (payload == null) {
            return;
        }
        String text = gson.toJson(payload);
        for (WebSocket conn : getConnections()) {
            if (!CLIENT_PHONE.equals(clientKinds.get(conn))) {
                continue;
            }
            try {
                if (conn.isOpen()) {
                    conn.send(text);
                }
            } catch (Exception e) {
                log.debug("下发手机端指令失败：{}", e.getMessage());
            }
        }
    }

    public void broadcastCameraStatus(Map<String, Object> status) {
        if (status == null) {
            return;
        }
        JsonObject msg = gson.toJsonTree(status).getAsJsonObject();
        msg.addProperty("type", "camera_status");
        String payload = gson.toJson(msg);
        for (WebSocket conn : getConnections()) {
            if (!CLIENT_WEB.equals(clientKinds.get(conn))) {
                continue;
            }
            try {
                if (conn.isOpen()) {
                    conn.send(payload);
                }
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    public void broadcastUsbUnlockState(Map<String, Object> state) {
        if (state == null) {
            return;
        }
        JsonObject msg = gson.toJsonTree(state).getAsJsonObject();
        msg.addProperty("type", "usb_unlock_state");
        String payload = gson.toJson(msg);
        for (WebSocket conn : getConnections()) {
            if (CLIENT_WEB.equals(clientKinds.get(conn))) {
                continue;
            }
            try {
                if (conn.isOpen()) {
                    conn.send(payload);
                }
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    private void sendUsbUnlockState(WebSocket conn) {
        java.util.function.Supplier<Map<String, Object>> source = usbUnlockStatusSource;
        if (source == null || conn == null || !conn.isOpen()) {
            return;
        }
        Map<String, Object> state = source.get();
        if (state == null) {
            return;
        }
        JsonObject msg = gson.toJsonTree(state).getAsJsonObject();
        msg.addProperty("type", "usb_unlock_state");
        try {
            conn.send(gson.toJson(msg));
        } catch (Exception ignored) {
            // ignore
        }
    }

    private void handleCameraState(WebSocket conn, JsonObject json) {
        clientKinds.put(conn, CLIENT_PHONE);
        CameraBridgeService bridge = cameraBridge;
        if (bridge == null) {
            return;
        }
        syncPhoneEndpointToCamera();
        bridge.onPhoneCameraState(
                boolOf(json, "available", true),
                boolOf(json, "permissionGranted", true),
                boolOf(json, "streaming", false),
                intOf(json, "rtspPort", 8554),
                intOf(json, "width", 0),
                intOf(json, "height", 0),
                strOf(json, "facing", "front"),
                intOf(json, "rotation", 0),
                boolOf(json, "mirrorHorizontal", false),
                boolOf(json, "mirrorVertical", false),
                boolOf(json, "flash", false),
                strOf(json, "error", ""));
    }

    private void handleCameraRequest(JsonObject json) {
        CameraBridgeService bridge = cameraBridge;
        if (bridge == null) {
            return;
        }
        bridge.handleWebCommand(strOf(json, "action", ""), json);
    }

    private void syncPhoneEndpointToCamera() {
        CameraBridgeService bridge = cameraBridge;
        if (bridge == null) {
            return;
        }
        WebSocket selected = null;
        String selectedTransport = "lan";
        for (WebSocket conn : getConnections()) {
            if (!conn.isOpen() || !CLIENT_PHONE.equals(clientKinds.get(conn))) {
                continue;
            }
            String mode = resolveTransport(conn);
            if ("usb".equals(mode)) {
                selected = conn;
                selectedTransport = mode;
                break;
            }
            if (selected == null || ("wireless_adb".equals(mode) && "lan".equals(selectedTransport))) {
                selected = conn;
                selectedTransport = mode;
            }
        }
        if (selected == null) {
            bridge.onPhoneDisconnected(false);
            return;
        }
        boolean usesAdbTunnel = !"lan".equals(selectedTransport);
        String host = "127.0.0.1";
        if (!usesAdbTunnel) {
            try {
                host = selected.getRemoteSocketAddress().getAddress().getHostAddress();
            } catch (Exception ignored) {
                host = "127.0.0.1";
            }
        }
        bridge.onPhoneConnected(usesAdbTunnel, host);
    }

    /** 切换页面并广播页面配置 */
    public void broadcastLayout(String pageId) {
        LayoutMessage layout = buildLayout(pageId);
        if (layout == null) {
            log.warn("页面不存在：{}", pageId);
            return;
        }
        currentPageId = layout.pageId;
        Consumer<String> listener = pageSwitchListener;
        if (listener != null) {
            listener.accept(layout.pageId);
        }
        log.info("切换页面 -> {}（{}）", layout.pageTitle, layout.pageId);
        LogBuffer.get().info("PAGE", "下发面板 -> " + layout.pageTitle + "（" + layout.pageId + "）");
        broadcast(gson.toJson(layout));
    }

    /** 当有线/无线 ADB 在线状态变化时，同步修正已建立回环隧道的通道标识 */
    public void refreshPhoneSessions() {
        for (WebSocket conn : getConnections()) {
            if (!conn.isOpen() || CLIENT_WEB.equals(clientKinds.get(conn))) {
                continue;
            }
            String current = resolveTransport(conn);
            String previous = clientTransports.put(conn, current);
            if (!current.equals(previous)) {
                sendSession(conn, current);
                String label = transportLabel(current);
                log.info("通道类型更新：{} -> {}", conn.getRemoteSocketAddress(), label);
                LogBuffer.get().info("WS", "通道更新（" + label + "）：" + conn.getRemoteSocketAddress());
            }
        }
        syncPhoneEndpointToCamera();
    }

    private void sendSession(WebSocket conn, String transportMode) {
        if (conn == null || !conn.isOpen()) {
            return;
        }
        SessionMessage session = new SessionMessage();
        session.transport = transportMode;
        session.screenStream = true;
        session.screenMaxFps = "usb".equals(transportMode) ? usbFps() : lanFps();
        try {
            conn.send(gson.toJson(session));
        } catch (Exception e) {
            log.debug("会话能力下发失败：{}", e.getMessage());
        }
    }

    String resolveTransport(WebSocket conn) {
        if (!isLoopbackConnection(conn)) {
            return "lan";
        }
        java.util.function.BooleanSupplier check = wiredAdbCheck;
        return (check != null && check.getAsBoolean()) ? "usb" : "wireless_adb";
    }

    static String transportLabel(String transport) {
        if ("usb".equals(transport)) {
            return "USB";
        }
        if ("wireless_adb".equals(transport)) {
            return "无线 ADB";
        }
        return "LAN";
    }

    /** adb reverse 下手机以回环地址接入（可能是有线 USB 或无线 ADB 隧道） */
    private boolean isLoopbackConnection(WebSocket conn) {
        try {
            return conn != null && conn.getRemoteSocketAddress().getAddress().isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private void handleScreenControl(WebSocket conn, JsonObject json) {
        String action = strOf(json, "action", "");
        if ("list".equals(action)) {
            sendScreenDevices(conn);
            return;
        }
        if ("stop".equals(action)) {
            stopStreamer(conn);
            sendScreenState(conn, false, 0, 0, 0, null);
            LogBuffer.get().info("SCREEN", "停止推流：" + conn.getRemoteSocketAddress());
            return;
        }
        if (!"start".equals(action)) {
            return;
        }
        int monitor = intOf(json, "monitor", selectedMonitor);
        if (monitor >= 0 && targets.get(monitor) == null) {
            // 显示器数量变了（拔掉外接屏、虚拟屏未激活等）：序号已不存在，直接退回整块桌面
            LogBuffer.get().warn("SCREEN", "显示器 " + monitor + " 不存在，改用整块桌面");
            monitor = -1;
        }
        // 采集目标按连接独立，不再改动全局状态，避免一台设备切屏把其他设备的画面一起切走
        startH264(conn, monitor);
    }

    /** 下发可选显示器列表；id 就是 AWT/Win32 的屏序号，采集时按该屏物理坐标裁剪 */
    private void sendScreenDevices(WebSocket conn) {
        ScreenDevicesMessage message = new ScreenDevicesMessage();
        Subscription subscription = connMonitors.get(conn);
        message.current = subscription == null ? selectedMonitor : subscription.monitor();
        for (ScreenTargets.Target target : targets.list()) {
            ScreenDevicesMessage.Device device = new ScreenDevicesMessage.Device();
            device.id = target.id();
            device.name = target.name();
            // 用物理像素上报，和实际采集分辨率一致（AWT 给的是 DPI 缩放后的逻辑值）
            device.width = target.physical().width;
            device.height = target.physical().height;
            device.x = target.physical().x;
            device.y = target.physical().y;
            device.primary = target.primary();
            message.devices.add(device);
        }
        try {
            if (conn.isOpen()) {
                conn.send(gson.toJson(message));
            }
        } catch (Exception e) {
            log.debug("显示器列表推送失败：{}", e.getMessage());
        }
    }

    /** 同一块屏 + 同一帧率的客户端共享一个编码器；不同屏/不同帧率互不影响 */
    private H264ScreenStreamer streamerForLocked(int monitor, int fps) {
        String key = monitor + "@" + fps;
        return streamers.computeIfAbsent(key, ignored -> new H264ScreenStreamer(
                this::screenConfig, () -> monitor, targets, fps));
    }

    private void startH264(WebSocket conn, int monitor) {
        int fps = "usb".equals(resolveTransport(conn)) ? usbFps() : lanFps();
        final Subscription subscription = new Subscription(monitor, fps);
        final H264ScreenStreamer streamer;
        synchronized (streamerLock) {
            stopStreamerLocked(conn);
            streamer = streamerForLocked(monitor, fps);
            H264ScreenStreamer.Sink sink = new H264ScreenStreamer.Sink() {
                @Override
                public boolean onAccessUnit(byte[] data, boolean keyframe) {
                    if (!conn.isOpen() || conn.hasBufferedData()) {
                        return false;
                    }
                    try {
                        conn.send(ByteBuffer.wrap(data));
                        return true;
                    } catch (Exception e) {
                        return false;
                    }
                }

                @Override
                public void onStats(H264ScreenStreamer.Stats stats) {
                    sendScreenStats(conn, streamer.fps(), streamer.width(),
                            streamer.height(), stats.actualFps(), stats.kbps());
                }

                @Override
                public void onClosed(String reason) {
                    synchronized (streamerLock) {
                        connMonitors.remove(conn, subscription);
                        if (streamer.subscriberCount() == 0) {
                            streamers.remove(subscription.key(), streamer);
                        }
                    }
                    sendScreenState(conn, false, 0, 0, 0, reason);
                }
            };

            connMonitors.put(conn, subscription);
            if (!streamer.subscribe(conn, sink)) {
                connMonitors.remove(conn, subscription);
                if (streamer.subscriberCount() == 0) {
                    streamers.remove(subscription.key(), streamer);
                }
                sendScreenState(conn, false, 0, 0, 0, "encoder_unavailable");
                LogBuffer.get().error("SCREEN", "H.264 编码器不可用，检查 config.json 的 screen.ffmpegExecutable");
                return;
            }
        }
        sendScreenState(conn, true, streamer.fps(), streamer.width(), streamer.height(), null);
        LogBuffer.get().info("SCREEN", "开始推流：" + streamer.width() + "x" + streamer.height()
                + "@" + fps + "，采集=" + (monitor < 0 ? "整块桌面" : "显示器 " + monitor)
                + "（" + conn.getRemoteSocketAddress() + "）");
    }

    private void sendScreenStats(WebSocket conn, int fps, int width, int height,
            double actualFps, int kbps) {
        if (!conn.isOpen()) {
            return;
        }
        ScreenStatsMessage message = new ScreenStatsMessage();
        message.fps = fps;
        message.actualFps = actualFps;
        message.width = width;
        message.height = height;
        message.kbps = kbps;
        try {
            conn.send(gson.toJson(message));
        } catch (Exception e) {
            log.debug("帧率统计推送失败：{}", e.getMessage());
        }
    }

    private void stopStreamer(WebSocket conn) {
        synchronized (streamerLock) {
            stopStreamerLocked(conn);
        }
    }

    private void stopStreamerLocked(WebSocket conn) {
        Subscription subscription = connMonitors.remove(conn);
        if (subscription == null) {
            return;
        }
        H264ScreenStreamer streamer = streamers.get(subscription.key());
        if (streamer == null) {
            return;
        }
        streamer.unsubscribe(conn);
        if (streamer.subscriberCount() == 0) {
            // 最后一个人走了才回收编码器，其他人还在看就继续复用
            streamers.remove(subscription.key(), streamer);
        }
    }

    private void sendScreenState(WebSocket conn, boolean streaming, int fps, int width,
            int height, String reason) {
        ScreenStateMessage state = new ScreenStateMessage();
        state.streaming = streaming;
        state.fps = fps;
        state.width = width;
        state.height = height;
        state.reason = reason;
        try {
            if (conn.isOpen()) {
                conn.send(gson.toJson(state));
            }
        } catch (Exception e) {
            log.debug("屏幕状态回报失败：{}", e.getMessage());
        }
    }

    private int intOf(JsonObject json, String key, int fallback) {
        try {
            return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsInt() : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private String strOf(JsonObject json, String key, String fallback) {
        try {
            return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsString() : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private boolean boolOf(JsonObject json, String key, boolean fallback) {
        try {
            return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsBoolean() : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    @Override
    public void stop() throws InterruptedException {
        asyncTasks.shutdownNow();
        shutdownScreen();
        super.stop();
    }

    @Override
    public void stop(int timeout) throws InterruptedException {
        asyncTasks.shutdownNow();
        shutdownScreen();
        super.stop(timeout);
    }

    private void shutdownScreen() {
        synchronized (streamerLock) {
            for (H264ScreenStreamer streamer : streamers.values()) {
                streamer.stop();
            }
            streamers.clear();
            connMonitors.clear();
        }
    }

    /** 新增自定义按键：优先委托 ConsoleRuntime 统一锁内写入并广播，独立测试时回退本地实现 */
    private void handleDeckKeyAdd(JsonObject json) {
        String label = strOf(json, "label", "").trim();
        String actionType = strOf(json, "actionType", "").trim().toLowerCase(Locale.ROOT);
        String target = strOf(json, "target", "").trim();
        String bgColorHex = strOf(json, "bgColorHex", "#1E293B").trim();
        String requestedPageId = strOf(json, "pageId", "");

        if (label.isEmpty() || actionType.isEmpty() || target.isEmpty()) {
            log.warn("忽略新增按键：参数不完整（label={} type={} target={}）", label, actionType, target);
            return;
        }
        DeckAddHandler handler = deckAddHandler;
        if (handler != null) {
            Map<String, Object> res = handler.add(requestedPageId, label, actionType, target, bgColorHex);
            if (!Boolean.TRUE.equals(res.get("ok"))) {
                log.warn("新增按键失败：{}", res.get("error"));
                return;
            }
            log.info("新增自定义按键：{}（{} -> {}）", label, actionType, target);
            LogBuffer.get().info("DECK", "新增自定义按键：" + label);
            return;
        }

        AppConfig.ActionConfig action = new AppConfig.ActionConfig();
        action.type = actionType;
        switch (actionType) {
            case "hotkey" -> {
                var keys = Arrays.stream(target.toLowerCase().split("\\+"))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList();
                if (keys.isEmpty()) {
                    log.warn("忽略新增按键：hotkey 缺少有效按键 {}", target);
                    return;
                }
                action.keys = keys;
            }
            case "media" -> {
                String cmd = target.toLowerCase();
                if (!ConfigStore.isSupportedMediaCommand(cmd)) {
                    log.warn("忽略新增按键：不支持的媒体指令 {}", target);
                    return;
                }
                action.command = cmd;
            }
            case "launch", "url", "script" -> action.target = target;
            default -> {
                log.warn("忽略新增按键：不支持的动作类型 {}", actionType);
                return;
            }
        }

        String updatedPageId;
        synchronized (configLock) {
            AppConfig snapshot = config;
            String pageId = strOf(json, "pageId", snapshot == null ? null : snapshot.defaultPageId);
            AppConfig.PageConfig page = findPage(snapshot, pageId);
            if (page == null) {
                log.warn("新增按键失败：页面不存在 {}", pageId);
                return;
            }
            AppConfig.ButtonConfig button = new AppConfig.ButtonConfig();
            button.id = "custom_" + UUID.randomUUID().toString().substring(0, 8);
            button.label = label;
            button.bgColor = bgColorHex.isEmpty() ? "#1E293B" : bgColorHex;
            button.state = "normal";
            button.action = action;

            List<AppConfig.ButtonConfig> nextButtons = new ArrayList<>(page.buttons);
            nextButtons.add(button);
            page.buttons = nextButtons;
            persistConfig(snapshot);
            updatedPageId = page.id;
        }
        log.info("新增自定义按键：{}（{} -> {}）", label, actionType, target);
        LogBuffer.get().info("DECK", "新增自定义按键：" + label);
        broadcastLayout(updatedPageId);
    }

    /** 删除自定义按键：优先委托 ConsoleRuntime 统一锁内写入并广播，独立测试时回退本地实现 */
    private void handleDeckKeyDelete(JsonObject json) {
        String buttonId = strOf(json, "buttonId", "").trim();
        if (buttonId.isEmpty()) {
            return;
        }
        String requestedPageId = strOf(json, "pageId", "");
        DeckDeleteHandler handler = deckDeleteHandler;
        if (handler != null) {
            Map<String, Object> res = handler.delete(requestedPageId, buttonId);
            if (Boolean.TRUE.equals(res.get("ok"))) {
                log.info("删除自定义按键：{}", buttonId);
                LogBuffer.get().info("DECK", "删除自定义按键：" + buttonId);
            }
            return;
        }
        String updatedPageId = null;
        boolean removed;
        synchronized (configLock) {
            AppConfig snapshot = config;
            String pageId = strOf(json, "pageId", snapshot == null ? null : snapshot.defaultPageId);
            AppConfig.PageConfig page = findPage(snapshot, pageId);
            if (page == null) {
                return;
            }
            List<AppConfig.ButtonConfig> nextButtons = new ArrayList<>(page.buttons);
            removed = nextButtons.removeIf(b -> buttonId.equals(b.id));
            if (removed) {
                page.buttons = nextButtons;
                persistConfig(snapshot);
                updatedPageId = page.id;
            }
        }
        if (removed) {
            log.info("删除自定义按键：{}", buttonId);
            LogBuffer.get().info("DECK", "删除自定义按键：" + buttonId);
            broadcastLayout(updatedPageId);
        }
    }

    private AppConfig.PageConfig findPage(AppConfig snapshot, String pageId) {
        if (snapshot == null || snapshot.pages == null || snapshot.pages.isEmpty()) {
            return null;
        }
        if (pageId == null || pageId.isBlank()) {
            return snapshot.defaultPage();
        }
        return snapshot.page(pageId);
    }

    private void persistConfig(AppConfig snapshot) {
        Consumer<AppConfig> persister = configPersister;
        if (persister != null && snapshot != null) {
            persister.accept(snapshot);
        }
    }

    private LayoutMessage buildLayout(String pageId) {
        synchronized (configLock) {
            AppConfig snapshot = config;
            if (snapshot == null) {
                return null;
            }
            AppConfig.PageConfig page = snapshot.page(pageId);
            if (page == null) {
                page = snapshot.defaultPage();
            }
            if (page == null) {
                return null;
            }
            LayoutMessage message = new LayoutMessage();
            message.pageId = page.id;
            message.pageTitle = page.title;
            message.grid.rows = page.grid.rows;
            message.grid.cols = page.grid.cols;
            for (AppConfig.ButtonConfig button : page.buttons) {
                LayoutMessage.Button item = new LayoutMessage.Button();
                item.id = button.id;
                item.label = button.label;
                item.icon = button.icon;
                item.bgColor = button.bgColor;
                item.state = engine.buttonState(page.id, button);
                message.buttons.add(item);
            }
            for (AppConfig.PageConfig each : snapshot.pages) {
                LayoutMessage.Page ref = new LayoutMessage.Page();
                ref.id = each.id;
                ref.title = each.title;
                message.pages.add(ref);
            }
            return message;
        }
    }
}
