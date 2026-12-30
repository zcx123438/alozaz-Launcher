package com.aloxaz.launcher;

import com.sun.net.httpserver.HttpServer;
import java.awt.Desktop;
import java.net.ServerSocket;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Aloxaz Launcher 入口（Java 版，零第三方依赖）。 */
public final class Main {
    private Main() { }

    public static void main(String[] args) {
        int port = 8765;
        String host = null;
        boolean lan = false;
        boolean noBrowser = false;
        String dataDir = null;
        String dryrun = null;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--version".equals(a)) { System.out.println(Config.VERSION); return; }
            else if ("--port".equals(a) && i + 1 < args.length) port = parseInt(args[++i], 8765);
            else if ("--host".equals(a) && i + 1 < args.length) host = args[++i];
            else if ("--lan".equals(a)) lan = true;
            else if ("--no-browser".equals(a)) noBrowser = true;
            else if ("--data-dir".equals(a) && i + 1 < args.length) dataDir = args[++i];
            else if ("--dryrun".equals(a) && i + 1 < args.length) dryrun = args[++i];
            else if ("--help".equals(a) || "-h".equals(a)) {
                System.out.println("用法：java -jar aloxaz-launcher.jar [--lan] [--port 8765] [--host 127.0.0.1] [--no-browser] [--data-dir <目录>] [--dryrun <版本>] [--version]");
                return;
            }
        }

        Config cfg = new Config(dataDir);
        cfg.ensureDirs();

        if (dryrun != null) {
            runDryrun(cfg, dryrun);
            return;
        }

        String bindHost = host == null ? (lan ? "0.0.0.0" : "127.0.0.1") : host;
        int chosen = pickPort(bindHost, port);
        Server.setCurrentPort(chosen);
        Server app = new Server(cfg);
        HttpServer httpd;
        try { httpd = app.create(bindHost, chosen); }
        catch (Exception e) {
            System.err.println("启动服务失败：" + e.getMessage());
            System.exit(1);
            return;
        }
        String url = "http://127.0.0.1:" + chosen;
        System.out.println("=".repeat(58));
        System.out.println("  Aloxaz Launcher v" + Config.VERSION + "  |  " + Config.systemName());
        System.out.println("  界面地址：" + url);
        if (lan) System.out.println("  手机访问：" + Server.lanUrl() + "  （需与电脑同一 Wi-Fi）");
        System.out.println("  数据目录：" + cfg.dataDir);
        System.out.println("  按 Ctrl+C 退出");
        System.out.println("=".repeat(58));

        if (!noBrowser) {
            Thread t = new Thread(() -> {
                try { Thread.sleep(800); } catch (InterruptedException ignored) { }
                openBrowser(url);
            }, "browser-open");
            t.setDaemon(true);
            t.start();
        }
        try { httpd.start(); }
        catch (Exception e) { System.err.println("启动服务失败：" + e.getMessage()); System.exit(1); }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return def; }
    }

    private static int pickPort(String host, int start) {
        for (int p = start; p < start + 20; p++) {
            try (ServerSocket s = new ServerSocket()) {
                s.setReuseAddress(true);
                s.bind(new java.net.InetSocketAddress(host, p));
                return p;
            } catch (Exception ignored) { }
        }
        System.err.println("找不到可用端口，请用 --port 指定");
        System.exit(1);
        return start;
    }

    private static void openBrowser(String url) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(url));
                return;
            }
        } catch (Exception ignored) { }
        try {
            String cmd = "linux".equals(Config.systemName()) ? "xdg-open" : "open";
            new ProcessBuilder(cmd, url).start();
        } catch (Exception ignored) { }
    }

    private static void runDryrun(Config cfg, String vid) {
        Map<String, Object> vjson = Versions.fetchVersionJson(cfg, vid);
        Config.Accounts accounts = new Config.Accounts(cfg);
        Map<String, Object> account = accounts.current();
        if (account == null) account = Auth.offlineAccount(cfg.getStr("player_name").isEmpty() ? "Aloxaz" : cfg.getStr("player_name"));
        int required = Json.num(Json.obj(vjson.get("javaVersion")).get("majorVersion"), 0);
        Map<String, Object> javaInfo = JavaUtil.findJava(cfg, required > 0 ? required : null);
        System.out.println("版本：" + vid + "  所需 Java：" + required);
        System.out.println("Java：" + Json.str(javaInfo.get("path"), "未找到") + "（" + Json.num(javaInfo.get("major"), 0) + "，" + Json.str(javaInfo.get("source")) + "）");
        System.out.println("已安装：" + Versions.isInstalled(cfg, vid));
        List<String> cmd = Launch.buildCommand(cfg, vjson, account, Json.str(javaInfo.get("path"), "java"));
        List<String> quoted = new ArrayList<>();
        for (String c : cmd) {
            if (c.matches("^[A-Za-z0-9_./:@=+,-]+$")) quoted.add(c);
            else quoted.add("'" + c.replace("'", "'\\''") + "'");
        }
        System.out.println("\n启动命令：");
        System.out.println(String.join(" ", quoted));
    }
}
