package com.modsync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Embedded HTTP sync server powered by JDK's com.sun.net.httpserver.HttpServer.
 * Supports seamless single-port sharing with Minecraft's Netty port (e.g. 25565):
 * binds 0.0.0.0:<syncPort> when MC is closed/idle, and temporarily yields to 127.0.0.1:<ephemeral>
 * while MC's ServerNetworkIo holds <syncPort> and demuxes HTTP traffic via NettyHttpDemuxHandler.
 */
public final class HostHttpServer {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static volatile HostHttpServer INSTANCE;
    private static volatile int activeMcServerPort = -1;

    private final Path gameDir;
    private volatile SyncConfig config;
    private HttpServer server;
    private java.net.ServerSocket frontSocket;
    private volatile int httpLocalPort = -1;
    private Thread acceptThread;
    private java.util.concurrent.ExecutorService connPool;
    private volatile int boundPort = -1;
    private volatile int yieldedMcPort = -1;
    private volatile int loopbackBridgePort = -1;
    private volatile String lastError = "";
    private volatile int lastModCount = 0;
    private volatile int lastHotCount = 0;

    private HostHttpServer(Path gameDir, SyncConfig config) {
        this.gameDir = gameDir.toAbsolutePath().normalize();
        this.config = config;
    }

    public static synchronized HostHttpServer ensureRunning(Path gameDir, SyncConfig config) {
        if (INSTANCE != null && INSTANCE.isRunning()) {
            if (INSTANCE.yieldedMcPort == config.syncPort || INSTANCE.boundPort == config.syncPort) {
                INSTANCE.config = config;
                return INSTANCE;
            }
        }
        stopGlobal();
        HostHttpServer next = new HostHttpServer(gameDir, config);
        if (activeMcServerPort > 0 && activeMcServerPort == config.syncPort) {
            next.yieldToLoopback(activeMcServerPort);
        } else {
            next.startPublic();
        }
        INSTANCE = next;
        return next;
    }

    public static synchronized void stopGlobal() {
        if (INSTANCE != null) {
            INSTANCE.stop();
            INSTANCE = null;
        }
    }

    public static HostHttpServer current() {
        return INSTANCE;
    }

    public static synchronized void yieldPublicPortIfNeeded(int mcPort) {
        activeMcServerPort = mcPort;
        if (INSTANCE == null) return;
        INSTANCE.yieldToLoopback(mcPort);
    }

    public static synchronized void restorePublicPortIfYielded() {
        activeMcServerPort = -1;
        if (INSTANCE == null) return;
        INSTANCE.restoreFromLoopback();
    }

    public static int getLoopbackBridgePort() {
        HostHttpServer inst = INSTANCE;
        return inst != null ? inst.loopbackBridgePort : -1;
    }

    public static boolean isHostingPublicPort(int port) {
        HostHttpServer inst = INSTANCE;
        return inst != null && inst.isRunning() && inst.yieldedMcPort == -1 && inst.boundPort == port;
    }

    public synchronized void startPublic() {
        if (server != null) return;
        if (bindInternal(new InetSocketAddress("0.0.0.0", config.syncPort), config.syncPort, -1)) {
            System.out.println("[ModSync-Host] HTTP 同步服务已启动，监听端口: " + boundPort
                    + " (模组数: " + lastModCount + ", 热更包: " + lastHotCount + ")");
        }
    }

    public synchronized void yieldToLoopback(int mcPort) {
        if (config.syncPort != mcPort) return;
        if (yieldedMcPort == mcPort && loopbackBridgePort > 0 && frontSocket != null) return;
        stopSocketOnly();
        if (bindInternal(new InetSocketAddress("127.0.0.1", 0), mcPort, mcPort)) {
            this.loopbackBridgePort = frontSocket.getLocalPort();
            System.out.println("[ModSync-Host] 端口 " + mcPort + " 已与 Minecraft 联机合并复用（内部桥接端口 "
                    + loopbackBridgePort + "）。");
        }
    }

    public synchronized void restoreFromLoopback() {
        if (yieldedMcPort == -1) return;
        int targetPort = config.syncPort;
        stopSocketOnly();
        this.yieldedMcPort = -1;
        this.loopbackBridgePort = -1;
        if (bindInternal(new InetSocketAddress("0.0.0.0", targetPort), targetPort, -1)) {
            System.out.println("[ModSync-Host] MC 房间已关闭，HTTP 同步服务已恢复直连监听端口: " + boundPort);
        }
    }

    private boolean bindInternal(InetSocketAddress addr, int publicLogicalPort, int yieldedPort) {
        try {
            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            http.setExecutor(Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "ModSync-HTTP");
                t.setDaemon(true);
                return t;
            }));
            http.createContext("/api/health", this::handleHealth);
            http.createContext("/api/manifest", this::handleManifest);
            http.createContext("/api/file", this::handleFile);
            http.createContext("/mcaibridge", this::handleAiBridgeRelay);
            http.start();

            java.net.ServerSocket front = new java.net.ServerSocket();
            front.setReuseAddress(true);
            front.bind(addr, 64);

            this.server = http;
            this.httpLocalPort = http.getAddress().getPort();
            this.frontSocket = front;
            this.connPool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "ModSync-MuxConn");
                t.setDaemon(true);
                return t;
            });
            this.acceptThread = new Thread(() -> runAcceptLoop(front), "ModSync-Accept");
            this.acceptThread.setDaemon(true);
            this.acceptThread.start();

            this.boundPort = publicLogicalPort;
            this.yieldedMcPort = yieldedPort;
            if (yieldedPort == -1) {
                this.loopbackBridgePort = -1;
            }
            this.lastError = "";
            refreshCountsQuietly();
            return true;
        } catch (Throwable t) {
            stopSocketOnly();
            this.lastError = t.getMessage();
            System.err.println("[ModSync-Host] 绑定 " + addr + " 失败: " + t.getMessage());
            return false;
        }
    }

    private void runAcceptLoop(java.net.ServerSocket front) {
        while (!front.isClosed()) {
            try {
                java.net.Socket client = front.accept();
                java.util.concurrent.ExecutorService pool = this.connPool;
                if (pool != null && !pool.isShutdown()) {
                    pool.submit(() -> handleFrontConnection(client));
                } else {
                    client.close();
                }
            } catch (IOException ignored) {
                if (front.isClosed()) break;
            }
        }
    }

    private void handleFrontConnection(java.net.Socket client) {
        try (client) {
            client.setTcpNoDelay(true);
            client.setSoTimeout(30_000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();

            byte[] head = new byte[4];
            int read = 0;
            while (read < 4) {
                int r = in.read(head, read, 4 - read);
                if (r < 0) return;
                read += r;
            }

            if (ModSyncBinaryProtocol.isMagic(head)) {
                client.setSoTimeout(Math.max(20_000, config.readTimeoutMs));
                ModSyncBinaryProtocol.handleServerConnection(in, out, gameDir, config);
                return;
            }

            // Otherwise transparently proxy HTTP bytes to local JDK HttpServer!
            int localHttp = this.httpLocalPort;
            if (localHttp <= 0) return;
            try (java.net.Socket backend = new java.net.Socket("127.0.0.1", localHttp)) {
                backend.setTcpNoDelay(true);
                OutputStream bOut = backend.getOutputStream();
                InputStream bIn = backend.getInputStream();
                bOut.write(head, 0, 4);
                bOut.flush();

                Thread up = new Thread(() -> pipeQuietly(in, bOut), "ModSync-ProxyUp");
                up.setDaemon(true);
                up.start();
                pipeQuietly(bIn, out);
                up.join(1500L);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void pipeQuietly(InputStream src, OutputStream dst) {
        try {
            byte[] buf = new byte[16384];
            int r;
            while ((r = src.read(buf)) != -1) {
                dst.write(buf, 0, r);
                dst.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private void stopSocketOnly() {
        if (frontSocket != null) {
            try {
                frontSocket.close();
            } catch (Throwable ignored) {
            }
            frontSocket = null;
        }
        if (connPool != null) {
            connPool.shutdownNow();
            connPool = null;
        }
        if (server != null) {
            try {
                server.stop(0);
            } catch (Throwable ignored) {
            }
            server = null;
        }
        httpLocalPort = -1;
    }

    public synchronized void stop() {
        stopSocketOnly();
        boundPort = -1;
        yieldedMcPort = -1;
        loopbackBridgePort = -1;
    }

    public boolean isRunning() {
        return frontSocket != null && !frontSocket.isClosed();
    }

    public boolean isSharedWithMc() {
        return yieldedMcPort > 0 && loopbackBridgePort > 0 && isRunning();
    }

    public int getBoundPort() {
        return boundPort;
    }

    public String getLastError() {
        return lastError;
    }

    public int getLastModCount() {
        return lastModCount;
    }

    public int getLastHotCount() {
        return lastHotCount;
    }

    public void refreshCountsQuietly() {
        try {
            ManifestBuilder.BuiltManifest bm = ManifestBuilder.build(gameDir, config);
            lastModCount = bm.manifest().mods.size();
            lastHotCount = bm.manifest().hotModules.size();
        } catch (Throwable ignored) {
        }
    }

    private boolean checkAuth(HttpExchange ex) throws IOException {
        String expected = config.syncToken == null ? "" : config.syncToken.trim();
        if (expected.isEmpty()) return true;
        String provided = ex.getRequestHeaders().getFirst("X-Sync-Token");
        if (expected.equals(provided)) return true;
        sendJson(ex, 403, Map.of("error", "Invalid or missing X-Sync-Token"));
        return false;
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        if (!checkAuth(ex)) return;
        refreshCountsQuietly();
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("status", "ok");
        info.put("port", boundPort);
        info.put("sharedWithMc", isSharedWithMc());
        info.put("modCount", lastModCount);
        info.put("hotCount", lastHotCount);
        sendJson(ex, 200, info);
    }

    private void handleManifest(HttpExchange ex) throws IOException {
        if (!checkAuth(ex)) return;
        ManifestBuilder.BuiltManifest built = ManifestBuilder.build(gameDir, config);
        lastModCount = built.manifest().mods.size();
        lastHotCount = built.manifest().hotModules.size();
        sendJson(ex, 200, built.manifest());
    }

    private void handleFile(HttpExchange ex) throws IOException {
        if (!checkAuth(ex)) return;
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
        String kind = query.getOrDefault("kind", "mod");
        String name = query.getOrDefault("name", "");
        if (name.isBlank()) {
            sendJson(ex, 400, Map.of("error", "Missing name"));
            return;
        }

        ManifestBuilder.BuiltManifest built = ManifestBuilder.build(gameDir, config);
        Path target = "hot".equalsIgnoreCase(kind)
                ? built.hotPathsById().get(name)
                : built.modPathsByName().get(name);
        if (target == null || !Files.isRegularFile(target)) {
            sendJson(ex, 404, Map.of("error", "Not found in manifest"));
            return;
        }

        long len = Files.size(target);
        String sha = HashUtil.sha256Cached(target);
        ex.getResponseHeaders().set("Content-Type", "application/java-archive");
        ex.getResponseHeaders().set("X-Sha256", sha);
        ex.sendResponseHeaders(200, len);
        try (InputStream in = Files.newInputStream(target);
             OutputStream out = ex.getResponseBody()) {
            in.transferTo(out);
        }
    }

    private void handleAiBridgeRelay(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Bridge-Token");

        String method = ex.getRequestMethod();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }

        String fullPath = ex.getRequestURI().getPath();
        String subPath = fullPath.startsWith("/mcaibridge")
                ? fullPath.substring("/mcaibridge".length())
                : fullPath;
        if (subPath.isEmpty()) subPath = "/";

        String rawQuery = ex.getRequestURI().getRawQuery();
        String authHeader = ex.getRequestHeaders().getFirst("Authorization");
        String tokenHeader = ex.getRequestHeaders().getFirst("X-Bridge-Token");
        byte[] bodyBytes;
        try (InputStream is = ex.getRequestBody()) {
            bodyBytes = is.readNBytes(8 * 1024 * 1024);
        }

        try {
            Class<?> bridgeCls = Class.forName("com.mcaibridge.McAiBridgeServer", false, HostHttpServer.class.getClassLoader());
            java.lang.reflect.Method relayMethod = bridgeCls.getMethod(
                    "handleBridgedHttp",
                    String.class, String.class, String.class, byte[].class, String.class, String.class
            );
            Object resultObj = relayMethod.invoke(null, method, subPath, rawQuery, bodyBytes, authHeader, tokenHeader);
            if (resultObj instanceof Object[] arr && arr.length >= 2) {
                int status = ((Number) arr[0]).intValue();
                String json = arr[1] != null ? arr[1].toString() : "";
                byte[] respBytes = json.getBytes(StandardCharsets.UTF_8);
                if (status == 204) {
                    ex.sendResponseHeaders(204, -1);
                    ex.close();
                } else {
                    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                    ex.sendResponseHeaders(status, respBytes.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(respBytes);
                    }
                }
                return;
            }
            sendJson(ex, 502, Map.of("ok", false, "error", "Invalid bridge relay response"));
        } catch (ClassNotFoundException e) {
            sendJson(ex, 503, Map.of("ok", false, "error", "MC AI Bridge mod is not loaded on this host yet."));
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            String msg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            sendJson(ex, 500, Map.of("ok", false, "error", "Bridge relay failed: " + msg));
        }
    }

    public static byte[] toJsonBytes(Object payload) {
        return GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
    }

    private static void sendJson(HttpExchange ex, int status, Object payload) throws IOException {
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    public static List<String> listLocalIpv4s() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    String ip = addr.getHostAddress();
                    if (!ip.contains(":") && !ip.startsWith("127.")) {
                        ips.add(ip + " (" + nic.getDisplayName() + ")");
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return ips;
    }
}
