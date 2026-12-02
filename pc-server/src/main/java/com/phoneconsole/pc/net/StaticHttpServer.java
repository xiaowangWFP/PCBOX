package com.phoneconsole.pc.net;

import com.phoneconsole.pc.config.AppConfig;
import com.phoneconsole.pc.config.ConfigStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * 静态资源服务：按访问地址提供两个界面，使用 JDK 内置 HttpServer，不引入额外 Web 框架。
 * <p>
 * 根路径（含 /index.html、/admin.html 等别名）统一分流：PC 本机回环地址打开服务端管理页，
 * 局域网 IP 打开手机控制端；管理接口 /api/* 严格限制本机回环 + 同源访问。
 */
public class StaticHttpServer {

    private static final Logger log = LoggerFactory.getLogger(StaticHttpServer.class);
    static final int MAX_API_BODY_BYTES = 2 * 1024 * 1024;

    private final HttpServer server;
    private final Supplier<AppConfig> config;
    private final AdminApi adminApi;
    private final ExecutorService executor;

    public StaticHttpServer(int port, Supplier<AppConfig> config, AdminApi adminApi) throws IOException {
        this.config = config;
        this.adminApi = adminApi;
        this.executor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "http-static");
            t.setDaemon(true);
            return t;
        });
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.createContext("/", this::handle);
        this.server.setExecutor(executor);
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void start() {
        server.start();
        log.info("静态资源服务已启动，端口 {}", server.getAddress().getPort());
    }

    public void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            if (path.indexOf('\0') >= 0 || path.contains("\\") || path.contains("..")) {
                write(exchange, 400, "text/plain; charset=utf-8",
                        "非法请求路径".getBytes(StandardCharsets.UTF_8));
                return;
            }
            // 单一入口按真实来源地址 + Host 分流：仅本机回环访问服务端管理页，局域网 IP 打开控制端。
            if ("/".equals(path) || "/index.html".equals(path) || "/admin.html".equals(path)
                    || "/admin".equals(path) || "/admin/".equals(path)) {
                path = isLocalRequest(exchange) ? "/admin.html" : "/index.html";
            }
            if ("/api/layout".equals(path)) {
                if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    writeJson(exchange, 405, "{\"ok\":false,\"error\":\"仅支持 GET 请求\"}");
                    return;
                }
                writeJson(exchange, 200, ConfigStore.toRedactedJson(config.get()));
                return;
            }
            if (path.startsWith("/api/")) {
                if (!isAuthorizedAdminRequest(exchange)) {
                    writeJson(exchange, 403, "{\"ok\":false,\"error\":\"管理接口仅允许本机回环同源访问\"}");
                    return;
                }
                handleApi(exchange, path);
                return;
            }

            if (path.endsWith("/")) {
                write(exchange, 404, "text/plain; charset=utf-8",
                        ("未找到资源：" + path).getBytes(StandardCharsets.UTF_8));
                return;
            }
            String normalizedPath = path.startsWith("/") ? path : "/" + path;
            byte[] body = readResource("/static" + normalizedPath);
            if (body == null) {
                write(exchange, 404, "text/plain; charset=utf-8",
                        ("未找到资源：" + normalizedPath).getBytes(StandardCharsets.UTF_8));
                return;
            }
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            write(exchange, 200, contentType(normalizedPath), body);
        } finally {
            exchange.close();
        }
    }

    /**
     * 仅当真实对端 IP 为回环地址且 Host 头也指向回环时，才视为 PC 本机浏览器。
     * 避免局域网设备伪造 Host: 127.0.0.1 绕过管理页分流。
     */
    private boolean isLocalRequest(HttpExchange exchange) {
        if (!isLoopbackRemote(exchange)) {
            return false;
        }
        String host = exchange.getRequestHeaders().getFirst("Host");
        return host == null || host.isBlank() || isLoopbackHostHeader(host, -1);
    }

    /** 管理接口鉴权：必须来自真实回环地址 + 合法回环 Host + 同源 Origin/Sec-Fetch-Site */
    private boolean isAuthorizedAdminRequest(HttpExchange exchange) {
        if (!isLoopbackRemote(exchange)) {
            return false;
        }
        int boundPort = port();
        String hostHeader = exchange.getRequestHeaders().getFirst("Host");
        if (hostHeader == null || hostHeader.isBlank() || !isLoopbackHostHeader(hostHeader, boundPort)) {
            return false;
        }
        String fetchSite = exchange.getRequestHeaders().getFirst("Sec-Fetch-Site");
        if (fetchSite != null && "cross-site".equalsIgnoreCase(fetchSite.trim())) {
            return false;
        }
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !origin.isBlank()) {
            return isLoopbackOrigin(origin, boundPort);
        }
        return true;
    }

    private static boolean isLoopbackRemote(HttpExchange exchange) {
        InetSocketAddress remote = exchange.getRemoteAddress();
        InetAddress addr = remote == null ? null : remote.getAddress();
        return addr != null && addr.isLoopbackAddress();
    }

    static boolean isLoopbackHostHeader(String hostHeader, int expectedPort) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return false;
        }
        String value = hostHeader.trim().toLowerCase(Locale.ROOT);
        String host;
        int parsedPort = -1;
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            if (end <= 1) {
                return false;
            }
            host = value.substring(1, end);
            if (end + 1 < value.length()) {
                if (value.charAt(end + 1) != ':') {
                    return false;
                }
                parsedPort = parsePortOrInvalid(value.substring(end + 2));
                if (parsedPort < 0) {
                    return false;
                }
            }
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0) {
                host = value.substring(0, colon);
                parsedPort = parsePortOrInvalid(value.substring(colon + 1));
                if (parsedPort < 0) {
                    return false;
                }
            } else {
                host = value;
            }
        }
        if (!isLoopbackHostname(host)) {
            return false;
        }
        return expectedPort <= 0 || parsedPort < 0 || parsedPort == expectedPort;
    }

    static boolean isLoopbackOrigin(String origin, int expectedPort) {
        if (origin == null || origin.isBlank() || "null".equalsIgnoreCase(origin.trim())) {
            return false;
        }
        try {
            URI uri = URI.create(origin.trim());
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            String host = uri.getHost();
            if (host == null) {
                return false;
            }
            String stripped = host.startsWith("[") && host.endsWith("]")
                    ? host.substring(1, host.length() - 1)
                    : host;
            if (!isLoopbackHostname(stripped.toLowerCase(Locale.ROOT))) {
                return false;
            }
            int port = uri.getPort();
            if (port < 0) {
                port = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            }
            return expectedPort <= 0 || port == expectedPort;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isLoopbackHostname(String host) {
        return "localhost".equals(host) || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host)
                || host.startsWith("127.") || host.endsWith(".localhost");
    }

    private static int parsePortOrInvalid(String portText) {
        if (portText == null || !portText.matches("\\d+")) {
            return -1;
        }
        try {
            int p = Integer.parseInt(portText);
            return (p >= 1 && p <= 65535) ? p : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void handleApi(HttpExchange exchange, String path) throws IOException {
        if (adminApi == null) {
            writeJson(exchange, 404, "{\"ok\":false,\"error\":\"管理接口未启用\"}");
            return;
        }
        byte[] rawBody = readLimited(exchange.getRequestBody(), MAX_API_BODY_BYTES);
        if (rawBody == null) {
            writeJson(exchange, 413, "{\"ok\":false,\"error\":\"请求体超出上限（2MB）\"}");
            return;
        }
        String body = new String(rawBody, StandardCharsets.UTF_8);
        AdminApi.Response response = adminApi.handle(
                exchange.getRequestMethod(), path, exchange.getRequestURI().getRawQuery(), body);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        write(exchange, response.status(), "application/json; charset=utf-8",
                response.json().getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] readLimited(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        write(exchange, status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private byte[] readResource(String path) throws IOException {
        try (InputStream in = StaticHttpServer.class.getResourceAsStream(path)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    private void write(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private String contentType(String path) {
        String lower = path.toLowerCase();
        if (lower.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (lower.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (lower.endsWith(".json")) {
            return "application/json; charset=utf-8";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        return "application/octet-stream";
    }
}
