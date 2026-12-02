package com.phoneconsole.pc.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.phoneconsole.pc.config.AppConfig;
import com.phoneconsole.pc.config.ConfigStore;
import com.phoneconsole.pc.core.ActionEngine;
import com.phoneconsole.pc.runtime.ConsoleRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticHttpServerAdminApiTest {

    @Test
    void redactsPasswordsAndEnforcesOriginHostAndBodyLimits(@TempDir Path tempDir) throws Exception {
        Path configPath = tempDir.resolve("config.json");
        AppConfig cfg = ConfigStore.loadOrCreate(configPath);
        cfg.autoUnlock.password = "200484";
        ConfigStore.save(configPath, cfg);

        ActionEngine engine = new ActionEngine(cfg);
        ControlWebSocketServer wsServer = new ControlWebSocketServer(
                new InetSocketAddress("127.0.0.1", 0), cfg, engine);
        AdbPortForwarder adb = new AdbPortForwarder(cfg.network, 8500, 0,
                cmd -> new AdbPortForwarder.Result(0, "", false));
        AdbAutoUnlockService autoUnlock = new AdbAutoUnlockService(adb, () -> runtimeRefHolder(null));
        ConsoleRuntime runtime = new ConsoleRuntime(
                configPath, cfg, engine, wsServer, adb, autoUnlock, null, null);
        StaticHttpServer httpServer = new StaticHttpServer(0, runtime::config, new AdminApi(runtime));
        httpServer.start();

        try {
            int port = httpServer.port();
            HttpClient client = HttpClient.newHttpClient();

            // 1. /api/layout 与 /api/config 均不得泄露明文锁屏密码
            HttpResponse<String> layoutRes = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/layout")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, layoutRes.statusCode());
            assertFalse(layoutRes.body().contains("200484"));
            assertTrue(layoutRes.body().contains(ConfigStore.PASSWORD_MASK));

            HttpResponse<String> cfgRes = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/config")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cfgRes.statusCode());
            JsonObject cfgJson = JsonParser.parseString(cfgRes.body()).getAsJsonObject();
            String content = cfgJson.get("content").getAsString();
            assertFalse(content.contains("200484"));
            assertTrue(content.contains(ConfigStore.PASSWORD_MASK));

            // 2. 回传掩码 "********" 保存配置时必须保留原密码
            HttpResponse<String> saveRes = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/config"))
                            .POST(HttpRequest.BodyPublishers.ofString(content))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, saveRes.statusCode());
            assertTrue(JsonParser.parseString(saveRes.body()).getAsJsonObject().get("ok").getAsBoolean());
            assertEquals("200484", runtime.config().autoUnlock.password);
            assertTrue(Files.readString(configPath).contains("200484"));

            // 3. 保存非法配置时保留旧配置
            HttpResponse<String> badSave = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/config"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"pages\":[]}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, badSave.statusCode());
            assertFalse(JsonParser.parseString(badSave.body()).getAsJsonObject().get("ok").getAsBoolean());
            assertEquals("200484", runtime.config().autoUnlock.password);

            // 4. 非法 packageName 拒绝更新
            HttpResponse<String> badUnlock = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/adb/unlock-config"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"packageName\":\"com.evil;id\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, badUnlock.statusCode());
            assertFalse(JsonParser.parseString(badUnlock.body()).getAsJsonObject().get("ok").getAsBoolean());

            // 5. 405 与日志 limit 超大值保护
            HttpResponse<String> methodNotAllowed = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/status"))
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(405, methodNotAllowed.statusCode());

            HttpResponse<String> logsRes = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/logs?since=0&limit=9999999999")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, logsRes.statusCode());
            assertTrue(JsonParser.parseString(logsRes.body()).getAsJsonObject().get("ok").getAsBoolean());

            // 6. 路径穿越拦截
            HttpResponse<String> traversalRes = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/..%2Fconfig.json")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, traversalRes.statusCode());

            // 7. 跨站 Origin / Sec-Fetch-Site / 伪造 Host 拦截
            String evilOriginStatus = rawHttpGet(port, "/api/status",
                    "Host: 127.0.0.1:" + port + "\r\nOrigin: https://evil.com\r\n");
            assertTrue(evilOriginStatus.startsWith("HTTP/1.1 403"), evilOriginStatus);

            String crossSiteStatus = rawHttpGet(port, "/api/status",
                    "Host: 127.0.0.1:" + port + "\r\nSec-Fetch-Site: cross-site\r\n");
            assertTrue(crossSiteStatus.startsWith("HTTP/1.1 403"), crossSiteStatus);

            String evilHostStatus = rawHttpGet(port, "/api/status",
                    "Host: evil.com:" + port + "\r\n");
            assertTrue(evilHostStatus.startsWith("HTTP/1.1 403"), evilHostStatus);

            // 8. 超过 2MB 请求体返回 413
            byte[] oversized = new byte[StaticHttpServer.MAX_API_BODY_BYTES + 128];
            java.util.Arrays.fill(oversized, (byte) 'a');
            HttpResponse<String> tooLarge = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/config"))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(oversized))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(413, tooLarge.statusCode());
        } finally {
            httpServer.stop();
            autoUnlock.stop();
            adb.stop();
            engine.shutdown();
        }
    }

    private static AppConfig.AutoUnlock runtimeRefHolder(AppConfig.AutoUnlock unused) {
        return new AppConfig.AutoUnlock();
    }

    private static String rawHttpGet(int port, String path, String extraHeaders) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            String req = "GET " + path + " HTTP/1.1\r\n" + extraHeaders + "Connection: close\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
