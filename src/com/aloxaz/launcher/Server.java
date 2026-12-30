package com.aloxaz.launcher;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/** 本地 HTTP 服务：JSON 接口 + 静态界面（与 Python 版 API 契约完全一致）。 */
public final class Server {
    private static volatile int currentPort = 8765;
    private static final Map<String, String> MIME = new LinkedHashMap<>();
    static {
        MIME.put(".html", "text/html; charset=utf-8");
        MIME.put(".css", "text/css; charset=utf-8");
        MIME.put(".js", "application/javascript; charset=utf-8");
        MIME.put(".json", "application/json; charset=utf-8");
        MIME.put(".png", "image/png");
        MIME.put(".ico", "image/x-icon");
        MIME.put(".svg", "image/svg+xml");
        MIME.put(".jpg", "image/jpeg");
        MIME.put(".woff2", "font/woff2");
    }

    private final Config cfg;
    private final Config.Accounts accounts;
    private final Launch.LaunchManager launcher;
    private final Object installLock = new Object();
    private Versions.Progress installProgress;
    private String installVersion = "";
    private Thread installThread;

    public Server(Config cfg) {
        this.cfg = cfg;
        this.accounts = new Config.Accounts(cfg);
        this.launcher = new Launch.LaunchManager(cfg, accounts);
    }

    public static void setCurrentPort(int port) { currentPort = port; }

    public static String lanUrl() {
        String ip = "127.0.0.1";
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            outer:
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        ip = a.getHostAddress();
                        break outer;
                    }
                }
            }
        } catch (Exception ignored) { }
        return "http://" + ip + ":" + currentPort;
    }

    public HttpServer create(String host, int port) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(host, port), 0);
        s.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "http-worker");
            t.setDaemon(true);
            return t;
        }));
        s.createContext("/", this::handle);
        return s;
    }

    private Map<String, Object> installState() {
        if (installProgress == null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("active", false);
            return m;
        }
        Map<String, Object> snap = installProgress.snapshot();
        snap.put("active", installThread != null && installThread.isAlive());
        snap.put("version", installVersion);
        return snap;
    }

    private Map<String, Object> state() {
        Map<String, Object> javaInfo = JavaUtil.findJava(cfg, null);
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> app = new LinkedHashMap<>();
        app.put("name", "Aloxaz Launcher");
        app.put("version", Config.VERSION);
        app.put("os", Config.systemName());
        app.put("platform", System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch"));
        m.put("app", app);
        m.put("config", cfg.view());
        m.put("data_dir", cfg.dataDir.toString());
        m.put("game_dir", cfg.gameDir().toString());
        m.put("account", accounts.publicView());
        m.put("running", launcher.status());
        Map<String, Object> java = new LinkedHashMap<>();
        java.put("path", javaInfo.get("path"));
        java.put("major", javaInfo.get("major"));
        java.put("desc", javaInfo.get("desc"));
        m.put("java", java);
        m.put("installed", Versions.installedVersions(cfg));
        m.put("install", installState());
        m.put("lan_url", lanUrl());
        return m;
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getRawQuery();
            if ("GET".equals(ex.getRequestMethod())) {
                if (path.startsWith("/api/")) apiGet(ex, path, query);
                else serveStatic(ex, path);
            } else if ("POST".equals(ex.getRequestMethod())) {
                apiPost(ex, path);
            } else {
                sendJson(ex, 405, response("未知接口", false));
            }
        } catch (Exception e) {
            e.printStackTrace();
            try { sendJson(ex, 500, response(e.getMessage() == null ? String.valueOf(e) : e.getMessage(), false)); }
            catch (Exception ignored) { }
        } finally {
            ex.close();
        }
    }

    private static Map<String, Object> response(String error, boolean ok) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", ok);
        m.put("error", error);
        return m;
    }

    private static void sendJson(HttpExchange ex, int code, Object data) throws IOException {
        byte[] body = Json.stringify(data).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    private static void sendBytes(HttpExchange ex, int code, byte[] body, String ctype, String cache) throws IOException {
        ex.getResponseHeaders().set("Content-Type", ctype);
        ex.getResponseHeaders().set("Cache-Control", cache);
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    private static Map<String, String> queryMap(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String part : raw.split("&")) {
            int i = part.indexOf('=');
            try {
                String k = URLDecoder.decode(i < 0 ? part : part.substring(0, i), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(i < 0 ? "" : part.substring(i + 1), StandardCharsets.UTF_8);
                m.putIfAbsent(k, v);
            } catch (Exception ignored) { }
        }
        return m;
    }

    private static Map<String, Object> readBody(HttpExchange ex) {
        try {
            byte[] raw = ex.getRequestBody().readAllBytes();
            if (raw.length == 0) return new LinkedHashMap<>();
            return Json.parseObj(new String(raw, StandardCharsets.UTF_8));
        } catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private void serveStatic(HttpExchange ex, String path) throws IOException {
        String rel = path.equals("/") ? "index.html" : path.replaceFirst("^/+", "");
        byte[] data = null;
        String ctype = "application/octet-stream";
        int dot = rel.lastIndexOf('.');
        if (dot >= 0) ctype = MIME.getOrDefault(rel.substring(dot).toLowerCase(), "application/octet-stream");

        // 优先从 classpath 内嵌 web/ 读取（打成 jar 后即可独立运行）
        try (InputStream in = Server.class.getClassLoader().getResourceAsStream("web/" + rel)) {
            if (in != null) data = in.readAllBytes();
        }
        // 其次从当前目录的 web/ 读取（源码运行时）
        if (data == null) {
            Path local = Paths.get("web", rel).toAbsolutePath().normalize();
            Path base = Paths.get("web").toAbsolutePath().normalize();
            if (local.startsWith(base) && Files.isRegularFile(local)) data = Files.readAllBytes(local);
        }
        if (data == null) {
            sendBytes(ex, 404, "Not Found".getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8", "no-store");
            return;
        }
        sendBytes(ex, 200, data, ctype, "no-cache");
    }

    private void apiGet(HttpExchange ex, String path, String rawQuery) throws IOException {
        Map<String, String> q = queryMap(rawQuery);
        if ("/api/state".equals(path)) { sendJson(ex, 200, state()); return; }
        if ("/api/versions".equals(path)) {
            String kind = q.getOrDefault("kind", "all");
            if ("1".equals(q.get("force"))) Versions.loadManifest(true);
            List<Map<String, Object>> data = Versions.listVersions(kind);
            List<String> installed = Versions.installedVersions(cfg);
            for (Map<String, Object> v : data) v.put("installed", installed.contains(Json.str(v.get("id"))));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("latest", Versions.latestIds());
            out.put("versions", data);
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/install/status".equals(path)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("install", installState());
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/logs".equals(path)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("status", launcher.status());
            out.putAll(launcher.logs(Json.num(q.get("after"), 0)));
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/status".equals(path)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("running", launcher.status());
            out.put("install", installState());
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/java".equals(path)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("java", JavaUtil.findJava(cfg, null));
            out.put("runtimes", JavaUtil.installedRuntimes(cfg));
            sendJson(ex, 200, out);
            return;
        }
        sendJson(ex, 404, response("未知接口", false));
    }

    private void apiPost(HttpExchange ex, String path) throws IOException {
        Map<String, Object> body = readBody(ex);
        if ("/api/settings".equals(path)) {
            Object patch = body.containsKey("config") ? body.get("config") : body;
            cfg.update(Json.obj(patch));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("config", cfg.view());
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/account/offline".equals(path)) {
            Map<String, Object> acc = Auth.offlineAccount(Json.str(body.get("name")));
            accounts.upsert(acc);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("account", accounts.publicView());
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/account/select".equals(path)) {
            accounts.setCurrent(Json.str(body.get("id"), null));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("account", accounts.publicView());
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/account/remove".equals(path)) {
            accounts.remove(Json.str(body.get("id")));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("account", accounts.publicView());
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/account/ms/start".equals(path)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.putAll(Auth.msStart(cfg.getStr("ms_client_id")));
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/account/ms/poll".equals(path)) {
            Map<String, Object> r = Auth.msPoll(cfg.getStr("ms_client_id"), Json.str(body.get("device_code")));
            Map<String, Object> out = new LinkedHashMap<>();
            String status = Json.str(r.get("status"));
            if ("ok".equals(status)) {
                accounts.upsert(Json.obj(r.get("account")));
                out.put("ok", true);
                out.put("status", "ok");
                out.put("account", accounts.publicView());
            } else if ("pending".equals(status)) {
                out.put("ok", true);
                out.put("status", "pending");
                out.put("slow_down", Json.bool(r.get("slow_down")));
            } else {
                out.put("ok", false);
                out.put("status", "error");
                out.put("error", Json.str(r.get("message"), "登录失败"));
            }
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/install".equals(path)) {
            String vid = Json.str(body.get("version"));
            boolean withAssets = Json.bool(body.get("with_assets"), true);
            startInstall(vid, withAssets);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("version", vid);
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/launch".equals(path)) {
            String vid = Json.str(body.get("version"), cfg.getStr("last_version"));
            if (vid.isEmpty()) { sendJson(ex, 400, response("请选择要启动的版本", false)); return; }
            Versions.Progress p = new Versions.Progress();
            installProgress = p;
            installVersion = vid;
            Map<String, Object> result = launcher.launchAsync(vid, p);
            cfg.update(Collections.singletonMap("last_version", vid));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.putAll(result);
            sendJson(ex, 200, out);
            return;
        }
        if ("/api/stop".equals(path)) {
            sendJson(ex, 200, launcher.stop());
            return;
        }
        sendJson(ex, 404, response("未知接口", false));
    }

    private void startInstall(String vid, boolean withAssets) {
        synchronized (installLock) {
            if (installThread != null && installThread.isAlive()) throw new RuntimeException("已有任务在进行中，请稍等");
            installProgress = new Versions.Progress();
            installVersion = vid;
            Versions.Progress prog = installProgress;
            int threads = cfg.getInt("threads", 16);
            installThread = new Thread(() -> {
                try { Versions.install(cfg, vid, prog, withAssets, threads); }
                catch (Exception e) { prog.fail(e.getMessage() == null ? String.valueOf(e) : e.getMessage()); }
            }, "install-worker");
            installThread.setDaemon(true);
            installThread.start();
        }
    }
}
