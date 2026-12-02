package com.phoneconsole.pc.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.phoneconsole.pc.camera.CameraBridgeService;
import com.phoneconsole.pc.config.AppConfig;
import com.phoneconsole.pc.config.ConfigStore;
import com.phoneconsole.pc.core.ActionEngine;
import com.phoneconsole.pc.runtime.ConsoleRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlWebSocketServerTest {

    @Test
    void originValidationAllowsLocalAndRejectsExternalOrigins() {
        AppConfig cfg = new AppConfig();
        cfg.network.wsPort = 8500;
        cfg.network.httpPort = 8501;
        ControlWebSocketServer server = new ControlWebSocketServer(
                new InetSocketAddress("127.0.0.1", 0), cfg, new ActionEngine(cfg));
        server.setHttpPort(8501);

        assertTrue(server.isAllowedOrigin("http://127.0.0.1:8501", "127.0.0.1:8500",
                new InetSocketAddress("127.0.0.1", 8500)));
        assertTrue(server.isAllowedOrigin("http://localhost:8501", "localhost:8500",
                new InetSocketAddress("127.0.0.1", 8500)));
        assertTrue(server.isAllowedOrigin("http://[::1]:8501", "[::1]:8500",
                new InetSocketAddress("127.0.0.1", 8500)));

        assertFalse(server.isAllowedOrigin("https://evil.com", "127.0.0.1:8500",
                new InetSocketAddress("127.0.0.1", 8500)));
        assertFalse(server.isAllowedOrigin("http://evil.com:8501", "127.0.0.1:8500",
                new InetSocketAddress("127.0.0.1", 8500)));
        assertFalse(server.isAllowedOrigin("http://127.0.0.1:3000", "127.0.0.1:8500",
                new InetSocketAddress("127.0.0.1", 8500)));
        assertFalse(server.isAllowedOrigin("null", "127.0.0.1:8500",
                new InetSocketAddress("127.0.0.1", 8500)));
    }

    @Test
    void webClientDoesNotDisruptCameraAndUsbUnlockSendsResultAndDeckPersists(@TempDir Path tempDir) throws Exception {
        Path configPath = tempDir.resolve("config.json");
        AppConfig cfg = ConfigStore.loadOrCreate(configPath);
        cfg.camera.enabled = false;
        ConfigStore.save(configPath, cfg);

        ActionEngine engine = new ActionEngine(cfg);
        CountDownLatch started = new CountDownLatch(1);
        ControlWebSocketServer server = new ControlWebSocketServer(
                new InetSocketAddress("127.0.0.1", 0), cfg, engine) {
            @Override
            public void onStart() {
                super.onStart();
                started.countDown();
            }
        };
        server.setHttpPort(8501);

        List<JsonObject> phoneControls = new CopyOnWriteArrayList<>();
        CameraBridgeService camera = new CameraBridgeService(server::currentConfig, new CameraBridgeService.Sink() {
            @Override
            public void sendControlToPhones(JsonObject payload) {
                phoneControls.add(payload);
            }

            @Override
            public void broadcastCameraStatus(Map<String, Object> status) {
            }
        });
        AdbPortForwarder adb = new AdbPortForwarder(cfg.network, 8500, 0,
                cmd -> new AdbPortForwarder.Result(0, "", false));
        AdbAutoUnlockService unlock = new AdbAutoUnlockService(adb, () -> server.currentConfig().autoUnlock);
        ConsoleRuntime runtime = new ConsoleRuntime(
                configPath, cfg, engine, server, adb, unlock, null, camera);

        server.setCameraBridge(camera);
        server.setDeckKeyHandlers(runtime::addDeckButton, runtime::deleteDeckButton);
        server.setUsbUnlockBridge(unlock::statusMap, runtime::updateUsbUnlock, runtime::triggerUsbUnlockNow);
        server.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));

        try {
            int wsPort = server.getPort();

            // 1. 非法 Origin 握手应被拒绝
            String evilHandshake = rawWsUpgrade(wsPort, "https://evil.com");
            assertFalse(evilHandshake.contains("101 Switching Protocols"), evilHandshake);

            // 2. 网页端（带合法 Origin + client_hello=web）不应触发 CameraBridgeService.onPhoneConnected
            BlockingQueue<String> webMessages = new LinkedBlockingQueue<>();
            WebSocket webWs = HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(URI.create("ws://127.0.0.1:" + wsPort), listener(webMessages))
                    .get(3, TimeUnit.SECONDS);
            webWs.sendText("{\"type\":\"client_hello\",\"client\":\"web\"}", true).get(2, TimeUnit.SECONDS);
            Thread.sleep(150);
            assertEquals(Boolean.FALSE, camera.statusMap().get("phoneConnected"));
            assertTrue(phoneControls.isEmpty());

            // 3. 安卓端（无 Origin + client_hello=android）触发 phoneConnected，且后续支持 usb_unlock_result 与自定义按键落盘
            BlockingQueue<String> androidMessages = new LinkedBlockingQueue<>();
            WebSocket phoneWs = HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(URI.create("ws://127.0.0.1:" + wsPort), listener(androidMessages))
                    .get(3, TimeUnit.SECONDS);
            phoneWs.sendText("{\"type\":\"client_hello\",\"client\":\"android\"}", true).get(2, TimeUnit.SECONDS);

            waitUntil(() -> Boolean.TRUE.equals(camera.statusMap().get("phoneConnected")), 2000);
            assertEquals(Boolean.TRUE, camera.statusMap().get("phoneConnected"));
            assertEquals(1, server.clientCount());
            assertEquals(1, server.webClientCount());

            // 4. usb_unlock_config 非法输入应返回 usb_unlock_result(ok=false)
            phoneWs.sendText("{\"type\":\"usb_unlock_config\",\"wirelessEndpoint\":\"bad-endpoint\"}", true)
                    .get(2, TimeUnit.SECONDS);
            JsonObject unlockResult = pollType(androidMessages, "usb_unlock_result", 3000);
            assertEquals("config", unlockResult.get("action").getAsString());
            assertFalse(unlockResult.get("ok").getAsBoolean());

            // 5. usb_unlock_test 异步执行返回 usb_unlock_result(action=test)
            phoneWs.sendText("{\"type\":\"usb_unlock_test\",\"mode\":\"wired\"}", true)
                    .get(2, TimeUnit.SECONDS);
            JsonObject testResult = pollType(androidMessages, "usb_unlock_result", 3000);
            assertEquals("test", testResult.get("action").getAsString());
            assertFalse(testResult.get("ok").getAsBoolean());

            // 6. deck_key_add 通过 ConsoleRuntime 统一锁落盘并广播 layout_sync
            phoneWs.sendText("""
                    {"type":"deck_key_add","pageId":"default_page","label":"测试按键","actionType":"media","target":"play_pause","bgColorHex":"#123456"}
                    """, true).get(2, TimeUnit.SECONDS);
            JsonObject layout = pollType(androidMessages, "layout_sync", 3000);
            assertTrue(layout.toString().contains("测试按键"));
            assertTrue(Files.readString(configPath).contains("测试按键"));

            webWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(2, TimeUnit.SECONDS);
            phoneWs.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(2, TimeUnit.SECONDS);
        } finally {
            server.stop(1000);
            camera.shutdown();
            unlock.stop();
            adb.stop();
            engine.shutdown();
        }
    }

    private static WebSocket.Listener listener(BlockingQueue<String> queue) {
        StringBuilder partial = new StringBuilder();
        return new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                partial.append(data);
                if (last) {
                    queue.offer(partial.toString());
                    partial.setLength(0);
                }
                webSocket.request(1);
                return null;
            }
        };
    }

    private static JsonObject pollType(BlockingQueue<String> queue, String type, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String msg = queue.poll(200, TimeUnit.MILLISECONDS);
            if (msg == null) {
                continue;
            }
            JsonObject obj = JsonParser.parseString(msg).getAsJsonObject();
            if (obj.has("type") && type.equals(obj.get("type").getAsString())) {
                return obj;
            }
        }
        throw new AssertionError("超时未收到消息类型: " + type);
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(30);
        }
    }

    private static String rawWsUpgrade(int port, String origin) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            String req = "GET / HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Origin: " + origin + "\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            byte[] buf = new byte[1024];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        }
    }
}
