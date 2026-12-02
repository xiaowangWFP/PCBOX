package com.phoneconsole.client.net;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.phoneconsole.client.camera.CameraConfig;
import com.phoneconsole.client.model.ButtonStateMessage;
import com.phoneconsole.client.model.LayoutMessage;
import com.phoneconsole.client.model.ScreenDevicesMessage;
import com.phoneconsole.client.model.ScreenStateMessage;
import com.phoneconsole.client.model.SessionMessage;
import com.phoneconsole.client.model.TelemetryMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * 双模连接管理：
 * 1. 先探测 ws://127.0.0.1:8500（USB + adb reverse），超时 800ms；
 * 2. 失败后回退到已保存的局域网地址；
 * 3. 全部失败按固定间隔重试，断开后自动重连。
 */
public class ConnectionManager {

    public interface Listener {
        void onLayout(LayoutMessage layout);

        void onTelemetry(TelemetryMessage telemetry);

        void onButtonState(ButtonStateMessage state);

        void onConnectionChanged(boolean connected, String mode, String endpoint);

        /** 会话能力：通道类型与屏幕推流是否可用 */
        void onSession(SessionMessage session);

        /** 屏幕推流状态回报（含服务端下发的分辨率与帧率） */
        void onScreenState(ScreenStateMessage state);

        /** 屏幕推流实时统计（每秒一次，含当前编码分辨率） */
        void onScreenStats(double actualFps, int kbps, int width, int height, int fps);

        /** 可选显示器列表 */
        void onScreenDevices(ScreenDevicesMessage devices);

        /** H.264 访问单元（OkHttp 工作线程回调，交由解码线程处理） */
        void onScreenFrame(byte[] data);

        /** PC 端下发虚拟摄像头控制指令 */
        void onCameraControl(JsonObject command);

        /** PC 端同步有线自动唤醒解锁设置与结果 */
        void onUsbUnlockState(UsbUnlockState state);

        /** PC 端操作（保存解锁设置 / 测试亮屏解锁）的即时反馈 */
        default void onUsbUnlockResult(UsbUnlockResult result) {
        }
    }

    public static final class UsbUnlockState {
        public boolean enabled = true;
        public String triggerMode = "on_connect";
        public boolean swipeToUnlock = true;
        public boolean launchApp = true;
        public boolean hasPassword;
        public int passwordLength;
        public boolean wirelessEnabled;
        public String wirelessEndpoint = "";
        public boolean wirelessMdnsAutoDiscover = true;
        public boolean wirelessConnected;
        public String lastResult = "";
        public long lastRunAt;
        public boolean needInputPermission;
    }

    public static final class UsbUnlockResult {
        public String action = "";
        public boolean ok;
        public String message = "";
    }

    /** 解析后的服务端地址与端口 */
    public static final class EndpointParts {
        public final String scheme;
        public final String host;
        public final int port;

        public EndpointParts(String scheme, String host, int port) {
            this.scheme = scheme;
            this.host = host;
            this.port = port;
        }

        public String toWsUrl() {
            return scheme + "://" + host + ":" + port;
        }
    }

    private static final String TAG = "ConnectionManager";
    private static final String PREFS = "phone_console";
    private static final String KEY_LAN = "lan_endpoint";
    public static final int DEFAULT_PORT = 8500;
    private static final long CONNECT_TIMEOUT_MS = 800L;
    private static final long LAN_CONNECT_TIMEOUT_MS = 2500L;
    private static final long RECONNECT_DELAY_MS = 3000L;

    private final Context context;
    private final Listener listener;
    private final Gson gson = new Gson();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<String> candidates = new ArrayList<>();

    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build();
    private final OkHttpClient lanClient = client.newBuilder()
            .connectTimeout(LAN_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build();

    private volatile WebSocket socket;
    private volatile boolean stopped = true;
    private int candidateIndex;
    private volatile int generation;

    public ConnectionManager(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public void start() {
        stopped = false;
        candidateIndex = 0;
        buildCandidates();
        connectNext();
    }

    public void stop() {
        stopped = true;
        generation++;
        WebSocket ws = socket;
        socket = null;
        if (ws != null) {
            ws.close(1000, "client stop");
        }
        main.removeCallbacksAndMessages(null);
    }

    /** 永久释放连接池与调度线程池（在 Activity onDestroy 时调用） */
    public void shutdown() {
        stop();
        try {
            client.dispatcher().executorService().shutdown();
        } catch (Exception ignored) {
            // ignore
        }
        try {
            client.connectionPool().evictAll();
        } catch (Exception ignored) {
            // ignore
        }
    }

    /** 保存局域网地址，例如 ws://192.168.1.100:8500（后续可改为扫码写入） */
    public void setLanEndpoint(String wsUrl) {
        prefs().edit().putString(KEY_LAN, wsUrl).apply();
    }

    /** 读取已保存的局域网地址，未设置时返回空串 */
    public String getLanEndpoint() {
        String lan = prefs().getString(KEY_LAN, null);
        return lan == null ? "" : lan;
    }

    /** 重新探测全部候选地址（地址变更后调用） */
    public void reconnect() {
        stop();
        start();
    }

    public void sendAction(String pageId, String buttonId, String event) {
        WebSocket ws = socket;
        if (ws == null) {
            Log.d(TAG, "未连接，忽略动作 " + buttonId);
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "action");
        payload.addProperty("pageId", pageId);
        payload.addProperty("buttonId", buttonId);
        payload.addProperty("event", event);
        payload.addProperty("timestamp", System.currentTimeMillis());
        ws.send(payload.toString());
    }

    /** 屏幕推流控制：start=true 开启，否则停止；画质由服务端 config.json 决定（默认 720p30） */
    public void sendScreenControl(boolean start) {
        sendScreenControl(start, -1);
    }

    /** 屏幕推流控制（monitor=-1 表示整块桌面，>=0 为显示器序号） */
    public void sendScreenControl(boolean start, int monitor) {
        WebSocket ws = socket;
        if (ws == null) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "screen_control");
        payload.addProperty("action", start ? "start" : "stop");
        if (start) {
            // 过渡期兼容旧服务端：新服务端忽略该字段，固定使用 H.264
            payload.addProperty("codec", "h264");
            payload.addProperty("monitor", monitor);
        }
        ws.send(payload.toString());
    }

    public void sendAddCustomKey(String pageId, String label, String actionType, String target, String bgColorHex) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "deck_key_add");
        payload.addProperty("pageId", pageId);
        payload.addProperty("label", label);
        payload.addProperty("actionType", actionType);
        payload.addProperty("target", target);
        payload.addProperty("bgColorHex", bgColorHex);
        sendJson(payload);
    }

    public void sendDeleteCustomKey(String pageId, String buttonId) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "deck_key_delete");
        payload.addProperty("pageId", pageId);
        payload.addProperty("buttonId", buttonId);
        sendJson(payload);
    }

    public void sendToggleMicMute() {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "mic_mute");
        sendJson(payload);
    }

    public void sendQuickHotkey(String combo) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "hotkey");
        payload.addProperty("combo", combo);
        sendJson(payload);
    }

    public void sendRemoteText(String text, boolean pressEnter) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "remote_text");
        payload.addProperty("text", text);
        payload.addProperty("pressEnter", pressEnter);
        sendJson(payload);
    }

    public void sendTouchpadMove(int dx, int dy) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "touchpad_move");
        payload.addProperty("dx", dx);
        payload.addProperty("dy", dy);
        sendJson(payload);
    }

    public void sendTouchpadClick(String mouseButton) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "touchpad_click");
        payload.addProperty("button", mouseButton);
        sendJson(payload);
    }

    public void sendTouchpadScroll(int deltaY) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "touchpad_scroll");
        payload.addProperty("deltaY", deltaY);
        sendJson(payload);
    }

    /** 选择要显示刷新率的显示器；空字符串表示回到主屏 */
    public void sendSelectDisplay(String displayId) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "select_display");
        payload.addProperty("id", displayId == null ? "" : displayId);
        sendJson(payload);
    }

    /** 向 PC 端上报手机虚拟摄像头状态与 RTSP 参数 */
    public void sendCameraState(CameraConfig state) {
        if (state == null) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "camera_state");
        payload.addProperty("available", state.available);
        payload.addProperty("permissionGranted", state.permissionGranted);
        payload.addProperty("streaming", state.streaming);
        payload.addProperty("rtspPort", state.rtspPort);
        payload.addProperty("width", state.width);
        payload.addProperty("height", state.height);
        payload.addProperty("fps", state.fps);
        payload.addProperty("facing", state.facing);
        payload.addProperty("rotation", state.rotation);
        payload.addProperty("mirrorHorizontal", state.mirrorHorizontal);
        payload.addProperty("mirrorVertical", state.mirrorVertical);
        payload.addProperty("flash", state.flash);
        payload.addProperty("error", state.error == null ? "" : state.error);
        sendJson(payload);
    }

    /** 手机端 UI 主动操作后同步给 PC 端，避免状态反向覆盖 */
    public void sendCameraRequest(String action, CameraConfig state) {
        if (action == null || action.isEmpty()) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "camera_request");
        payload.addProperty("action", action);
        payload.addProperty("fromPhone", true);
        if (state != null) {
            payload.addProperty("width", state.width);
            payload.addProperty("height", state.height);
            payload.addProperty("fps", state.fps);
            payload.addProperty("facing", state.facing);
            payload.addProperty("rotation", state.rotation);
            payload.addProperty("mirrorHorizontal", state.mirrorHorizontal);
            payload.addProperty("mirrorVertical", state.mirrorVertical);
            payload.addProperty("flash", state.flash);
            payload.addProperty("enabled", state.autoDemand);
        }
        sendJson(payload);
    }

    /** 同步有线与无线调试自动亮屏解锁配置到 PC 服务端 */
    public void sendUsbUnlockConfig(
            boolean enabled,
            @NonNull String triggerMode,
            boolean swipeToUnlock,
            boolean launchApp,
            @Nullable String newPassword,
            boolean clearPassword,
            boolean wirelessEnabled,
            @NonNull String wirelessEndpoint,
            boolean wirelessMdnsAutoDiscover
    ) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "usb_unlock_config");
        payload.addProperty("enabled", enabled);
        payload.addProperty("triggerMode", triggerMode);
        payload.addProperty("swipeToUnlock", swipeToUnlock);
        payload.addProperty("launchApp", launchApp);
        payload.addProperty("wirelessEnabled", wirelessEnabled);
        payload.addProperty("wirelessEndpoint", wirelessEndpoint);
        payload.addProperty("wirelessMdnsAutoDiscover", wirelessMdnsAutoDiscover);
        payload.addProperty("clearPassword", clearPassword);
        if (!clearPassword && newPassword != null && !newPassword.isEmpty()) {
            payload.addProperty("password", newPassword);
        }
        sendJson(payload);
    }

    /** 请求 PC 端立即对已连接 ADB 设备测试一次亮屏、解锁与启动 */
    public void sendUsbUnlockTest() {
        sendUsbUnlockTest("all");
    }

    /** 请求 PC 端立即测试亮屏、解锁与启动（mode = all | wired | wireless） */
    public void sendUsbUnlockTest(@NonNull String mode) {
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "usb_unlock_test");
        payload.addProperty("mode", mode);
        sendJson(payload);
    }

    private void sendJson(JsonObject payload) {
        WebSocket ws = socket;
        if (ws != null) {
            ws.send(gson.toJson(payload));
        }
    }

    /** 请求服务端下发指定面板的布局（用于控制页切换面板） */
    public void requestLayout(String pageId) {
        WebSocket ws = socket;
        if (ws == null || pageId == null || pageId.isEmpty()) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "layout_request");
        payload.addProperty("pageId", pageId);
        ws.send(payload.toString());
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void buildCandidates() {
        candidates.clear();
        candidates.addAll(buildCandidateUrls(prefs().getString(KEY_LAN, null), DEFAULT_PORT));
    }

    /** 构建候选连接地址列表：始终优先本地 ADB 端口转发，再回退到保存的局域网地址 */
    public static List<String> buildCandidateUrls(@Nullable String lanEndpoint, int defaultPort) {
        List<String> urls = new ArrayList<>();
        String loopback = "ws://127.0.0.1:" + defaultPort;
        urls.add(loopback);
        if (lanEndpoint != null) {
            String trimmed = lanEndpoint.trim();
            if (!trimmed.isEmpty() && !loopback.equals(trimmed)) {
                urls.add(trimmed);
            }
        }
        return urls;
    }

    /** 解析手动输入或扫码得到的地址与端口；若 host 内已带 :port 则自动拆分 */
    @Nullable
    public static EndpointParts parseEndpoint(@Nullable String rawHostOrUrl, @Nullable String rawPort, int defaultPort) {
        if (rawHostOrUrl == null) {
            return null;
        }
        String text = rawHostOrUrl.trim();
        if (text.isEmpty()) {
            return null;
        }
        String scheme = "ws";
        if (text.regionMatches(true, 0, "wss://", 0, 6)) {
            scheme = "wss";
            text = text.substring(6);
        } else if (text.regionMatches(true, 0, "ws://", 0, 5)) {
            text = text.substring(5);
        } else if (text.contains("://")) {
            return null;
        }
        int cut = text.length();
        int slash = text.indexOf('/');
        if (slash >= 0) cut = Math.min(cut, slash);
        int q = text.indexOf('?');
        if (q >= 0) cut = Math.min(cut, q);
        int hash = text.indexOf('#');
        if (hash >= 0) cut = Math.min(cut, hash);
        String body = text.substring(0, cut).trim();
        if (body.isEmpty() || body.matches(".*\\s+.*")) {
            return null;
        }

        String host = body;
        String embeddedPort = null;
        if (body.startsWith("[")) {
            int close = body.indexOf(']');
            if (close <= 1) {
                return null;
            }
            host = body.substring(0, close + 1);
            String rest = body.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) {
                    return null;
                }
                embeddedPort = rest.substring(1);
            }
        } else {
            int firstColon = body.indexOf(':');
            int lastColon = body.lastIndexOf(':');
            if (firstColon >= 0) {
                if (firstColon != lastColon) {
                    // 未加方括号的裸 IPv6 无法安全拆分端口
                    return null;
                }
                host = body.substring(0, firstColon);
                embeddedPort = body.substring(firstColon + 1);
            }
        }
        if (host.isEmpty() || host.matches(".*\\s+.*")) {
            return null;
        }

        String portCandidate = embeddedPort != null && !embeddedPort.isEmpty()
                ? embeddedPort
                : (rawPort == null ? "" : rawPort.trim());
        int port;
        if (portCandidate.isEmpty()) {
            port = defaultPort;
        } else {
            if (!portCandidate.matches("\\d+")) {
                return null;
            }
            try {
                port = Integer.parseInt(portCandidate);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (port < 1 || port > 65535) {
            return null;
        }
        return new EndpointParts(scheme, host, port);
    }

    @NonNull
    public static String normalizeEndpoint(@Nullable String raw, int defaultPort) {
        EndpointParts parts = parseEndpoint(raw, null, defaultPort);
        return parts == null ? "" : parts.toWsUrl();
    }

    private void connectNext() {
        if (stopped) {
            return;
        }
        if (candidateIndex >= candidates.size()) {
            main.post(() -> {
                if (!stopped) {
                    listener.onConnectionChanged(false, "-", "未连接");
                }
            });
            main.postDelayed(this::restart, RECONNECT_DELAY_MS);
            return;
        }
        attempt(candidates.get(candidateIndex++));
    }

    private void restart() {
        if (!stopped) {
            start();
        }
    }

    private void attempt(String url) {
        final int gen = ++generation;
        Request request;
        try {
            request = new Request.Builder().url(url).build();
        } catch (Exception e) {
            Log.w(TAG, "非法连接地址 " + url + "：" + e.getMessage());
            main.post(ConnectionManager.this::connectNext);
            return;
        }
        OkHttpClient wsClient = "ADB".equals(modeOf(url)) ? client : lanClient;
        wsClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(@NonNull WebSocket webSocket, @NonNull Response response) {
                if (gen != generation || stopped) {
                    webSocket.close(1000, "stale");
                    return;
                }
                socket = webSocket;
                JsonObject hello = new JsonObject();
                hello.addProperty("type", "client_hello");
                hello.addProperty("client", "android");
                webSocket.send(hello.toString());
                Log.i(TAG, "已连接 " + url);
                main.post(() -> {
                    if (gen == generation && !stopped) {
                        listener.onConnectionChanged(true, modeOf(url), url);
                    }
                });
            }

            @Override
            public void onMessage(@NonNull WebSocket webSocket, @NonNull String text) {
                if (gen != generation || stopped) {
                    return;
                }
                dispatch(text, gen);
            }

            @Override
            public void onMessage(@NonNull WebSocket webSocket, @NonNull ByteString bytes) {
                if (gen != generation || stopped) {
                    return;
                }
                listener.onScreenFrame(bytes.toByteArray());
            }

            @Override
            public void onClosing(@NonNull WebSocket webSocket, int code, @NonNull String reason) {
                webSocket.close(1000, null);
            }

            @Override
            public void onFailure(@NonNull WebSocket webSocket, @NonNull Throwable t,
                                  @Nullable Response response) {
                if (gen != generation || stopped) {
                    return;
                }
                Log.d(TAG, "连接失败 " + url + "：" + t.getMessage());
                if (socket == webSocket) {
                    socket = null;
                }
                main.post(() -> {
                    if (gen == generation && !stopped) {
                        connectNext();
                    }
                });
            }

            @Override
            public void onClosed(@NonNull WebSocket webSocket, int code, @NonNull String reason) {
                if (gen != generation || stopped) {
                    return;
                }
                if (socket == webSocket) {
                    socket = null;
                }
                main.post(() -> {
                    if (gen == generation && !stopped) {
                        listener.onConnectionChanged(false, "-", "连接断开");
                        restart();
                    }
                });
            }
        });
    }

    public static String modeOf(@Nullable String url) {
        if (url == null) {
            return "Wi-Fi";
        }
        return url.contains("127.0.0.1") || url.contains("localhost") || url.contains("[::1]")
                ? "ADB" : "Wi-Fi";
    }

    private void dispatch(String text, int gen) {
        dispatchTextMessage(text, gson, new DispatchTarget() {
            @Override
            public void post(Runnable r) {
                main.post(() -> {
                    if (gen == generation && !stopped) {
                        r.run();
                    }
                });
            }
        }, listener);
    }

    interface DispatchTarget {
        void post(Runnable r);
    }

    /** 纯 Java 消息解析分发（可由单元测试直接驱动） */
    static void dispatchTextMessage(String text, Gson gson, DispatchTarget target, Listener listener) {
        try {
            JsonElement parsed = JsonParser.parseString(text);
            if (!parsed.isJsonObject()) {
                return;
            }
            JsonObject obj = parsed.getAsJsonObject();
            String type = strOf(obj, "type", "");
            switch (type) {
                case "layout_sync": {
                    LayoutMessage layout = gson.fromJson(obj, LayoutMessage.class);
                    target.post(() -> listener.onLayout(layout));
                    break;
                }
                case "telemetry": {
                    TelemetryMessage telemetry = gson.fromJson(obj, TelemetryMessage.class);
                    target.post(() -> listener.onTelemetry(telemetry));
                    break;
                }
                case "button_state": {
                    ButtonStateMessage state = gson.fromJson(obj, ButtonStateMessage.class);
                    target.post(() -> listener.onButtonState(state));
                    break;
                }
                case "session": {
                    SessionMessage session = gson.fromJson(obj, SessionMessage.class);
                    target.post(() -> listener.onSession(session));
                    break;
                }
                case "screen_state": {
                    ScreenStateMessage state = gson.fromJson(obj, ScreenStateMessage.class);
                    if (state == null) {
                        state = new ScreenStateMessage();
                    }
                    final ScreenStateMessage payload = state;
                    target.post(() -> listener.onScreenState(payload));
                    break;
                }
                case "screen_stats": {
                    double actualFps = doubleOf(obj, "actualFps", 0);
                    int kbps = intOf(obj, "kbps", 0);
                    int width = intOf(obj, "width", 0);
                    int height = intOf(obj, "height", 0);
                    int fps = intOf(obj, "fps", 0);
                    target.post(() -> listener.onScreenStats(actualFps, kbps, width, height, fps));
                    break;
                }
                case "screen_devices": {
                    ScreenDevicesMessage devices = gson.fromJson(obj, ScreenDevicesMessage.class);
                    target.post(() -> listener.onScreenDevices(devices));
                    break;
                }
                case "camera_control": {
                    target.post(() -> listener.onCameraControl(obj));
                    break;
                }
                case "usb_unlock_state": {
                    UsbUnlockState state = new UsbUnlockState();
                    state.enabled = boolOf(obj, "enabled", true);
                    state.triggerMode = strOf(obj, "triggerMode", "on_connect");
                    state.swipeToUnlock = boolOf(obj, "swipeToUnlock", true);
                    state.launchApp = boolOf(obj, "launchApp", true);
                    state.hasPassword = boolOf(obj, "hasPassword", false);
                    state.passwordLength = intOf(obj, "passwordLength", 0);
                    state.wirelessEnabled = boolOf(obj, "wirelessEnabled", false);
                    state.wirelessEndpoint = strOf(obj, "wirelessEndpoint", "");
                    state.wirelessMdnsAutoDiscover = boolOf(obj, "wirelessMdnsAutoDiscover", true);
                    state.wirelessConnected = boolOf(obj, "wirelessConnected", false);
                    state.lastResult = strOf(obj, "lastResult", "");
                    state.lastRunAt = longOf(obj, "lastRunAt", 0L);
                    state.needInputPermission = boolOf(obj, "needInputPermission", false);
                    target.post(() -> listener.onUsbUnlockState(state));
                    break;
                }
                case "usb_unlock_result": {
                    UsbUnlockResult result = new UsbUnlockResult();
                    result.action = strOf(obj, "action", "");
                    result.ok = boolOf(obj, "ok", false);
                    result.message = strOf(obj, "message", "");
                    target.post(() -> listener.onUsbUnlockResult(result));
                    break;
                }
                default:
                    Log.d(TAG, "忽略消息类型：" + type);
                    break;
            }
        } catch (Exception e) {
            Log.w(TAG, "报文解析失败：" + e.getMessage());
        }
    }

    private static String strOf(JsonObject obj, String key, String fallback) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() ? el.getAsString() : fallback;
    }

    private static int intOf(JsonObject obj, String key, int fallback) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) {
            return fallback;
        }
        try {
            return el.getAsInt();
        } catch (Exception e) {
            return fallback;
        }
    }

    private static long longOf(JsonObject obj, String key, long fallback) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) {
            return fallback;
        }
        try {
            return el.getAsLong();
        } catch (Exception e) {
            return fallback;
        }
    }

    private static double doubleOf(JsonObject obj, String key, double fallback) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) {
            return fallback;
        }
        try {
            return el.getAsDouble();
        } catch (Exception e) {
            return fallback;
        }
    }

    private static boolean boolOf(JsonObject obj, String key, boolean fallback) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() ? el.getAsBoolean() : fallback;
    }
}
