package com.aloxaz.launcher;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 启动命令拼装与游戏进程管理。 */
public final class Launch {
    private static final Pattern CDATA = Pattern.compile("<!\\[CDATA\\[(.*?)\\]\\]>");
    private static final Pattern LOG4J_TAG = Pattern.compile("</?log4j:[^>]*>");

    private Launch() { }

    private static Map<String, String> subMap(Config cfg, Map<String, Object> vjson,
                                              Map<String, Object> account, String nativesDir, String classpath) {
        String vid = Json.str(vjson.get("id"));
        String assetIdx = Json.str(Json.obj(vjson.get("assetIndex")).get("id"), Json.str(vjson.get("assets"), "legacy"));
        String token = Json.str(account.get("access_token"));
        String uuid = Json.str(account.get("uuid"));
        Map<String, String> m = new LinkedHashMap<>();
        m.put("auth_player_name", Json.str(account.get("name"), "Player"));
        m.put("version_name", vid);
        m.put("game_directory", cfg.gameDir().toString());
        m.put("assets_root", cfg.assetsDir().toString());
        m.put("assets_index_name", assetIdx);
        m.put("auth_uuid", uuid);
        m.put("auth_access_token", token);
        m.put("auth_session", "token:" + token + ":" + uuid);
        m.put("user_type", Json.str(account.get("user_type"), "legacy"));
        m.put("version_type", Json.str(vjson.get("type"), "release"));
        m.put("user_properties", "{}");
        m.put("clientid", "");
        m.put("auth_xuid", Json.str(account.get("xuid")));
        m.put("natives_directory", nativesDir);
        m.put("launcher_name", "AloxazLauncher");
        m.put("launcher_version", Config.VERSION);
        m.put("classpath", classpath);
        m.put("classpath_separator", java.io.File.pathSeparator);
        m.put("library_directory", cfg.librariesDir().toString());
        m.put("resolution_width", String.valueOf(cfg.getInt("window_width", 0) == 0 ? 854 : cfg.getInt("window_width", 0)));
        m.put("resolution_height", String.valueOf(cfg.getInt("window_height", 0) == 0 ? 480 : cfg.getInt("window_height", 0)));
        m.put("quickPlayPath", "");
        m.put("quickPlaySingleplayer", "");
        m.put("quickPlayMultiplayer", "");
        m.put("quickPlayRealms", "");
        return m;
    }

    private static String apply(String template, Map<String, String> map) {
        String out = template;
        for (Map.Entry<String, String> e : map.entrySet()) {
            out = out.replace("${" + e.getKey() + "}", e.getValue());
        }
        return out;
    }

    public static List<String> buildCommand(Config cfg, Map<String, Object> vjson,
                                            Map<String, Object> account, String javaPath) {
        String vid = Json.str(vjson.get("id"));
        Map<String, Object> features = new LinkedHashMap<>();
        features.put("is_demo_user", false);
        features.put("has_custom_resolution", cfg.getInt("window_width", 0) > 0 && cfg.getInt("window_height", 0) > 0);
        features.put("has_quick_plays_support", false);
        features.put("is_quick_play_singleplayer", false);
        features.put("is_quick_play_multiplayer", false);
        features.put("is_quick_play_realms", false);

        String nativesDir = cfg.nativesDir().resolve(vid).toString();
        try { Files.createDirectories(Paths.get(nativesDir)); } catch (IOException ignored) { }
        List<String> cp = Versions.classpathEntries(cfg, vjson);
        cp.add(Versions.clientJarPath(cfg, vid).toString());
        String classpath = String.join(java.io.File.pathSeparator, cp);
        Map<String, String> mapping = subMap(cfg, vjson, account, nativesDir, classpath);

        Map<String, Object> arguments = Json.obj(vjson.get("arguments"));
        List<String> jvmRaw = Versions.flattenArgs(arguments.get("jvm"), features);
        if (jvmRaw.isEmpty()) jvmRaw = java.util.Arrays.asList("-Djava.library.path=${natives_directory}", "-cp", "${classpath}");

        List<String> gameRaw = Versions.flattenArgs(arguments.get("game"), features);
        if (gameRaw.isEmpty()) {
            String legacy = Json.str(vjson.get("minecraftArguments"));
            gameRaw = legacy.isEmpty() ? new ArrayList<>() : java.util.Arrays.asList(legacy.split("\\s+"));
        }

        List<String> defaultJvm = new ArrayList<>();
        if (arguments.get("default-user-jvm") instanceof List) {
            for (String a : Versions.flattenArgs(arguments.get("default-user-jvm"), features)) {
                if (!a.startsWith("-Xms") && !a.startsWith("-Xmx")) defaultJvm.add(a);
            }
        }

        int memory = cfg.getInt("memory_mb", 4096);
        List<String> extra = splitArgs(cfg.getStr("jvm_args"));

        List<String> cmd = new ArrayList<>();
        cmd.add(javaPath);
        for (String a : jvmRaw) cmd.add(apply(a, mapping));
        cmd.addAll(defaultJvm);
        cmd.add("-Xms" + Math.min(1024, memory) + "M");
        cmd.add("-Xmx" + memory + "M");
        cmd.addAll(extra);

        Map<String, Object> logCfg = Json.obj(Json.obj(vjson.get("logging")).get("client"));
        if (!Json.str(logCfg.get("argument")).isEmpty() && !Json.obj(logCfg.get("file")).isEmpty()) {
            String path = cfg.assetsDir().resolve("log_configs").resolve(Json.str(Json.obj(logCfg.get("file")).get("id"))).toString();
            if (Files.isRegularFile(Paths.get(path))) {
                cmd.add(apply(Json.str(logCfg.get("argument")), java.util.Collections.singletonMap("path", path)));
            }
        }
        cmd.add(Json.str(vjson.get("mainClass"), "net.minecraft.client.main.Main"));
        for (String a : gameRaw) cmd.add(apply(a, mapping));

        List<String> cleaned = new ArrayList<>();
        for (int i = 0; i < cmd.size(); i++) {
            String part = cmd.get(i);
            if (i > 0 && part.contains("${") && part.contains("}")) continue;
            cleaned.add(part);
        }
        return cleaned;
    }

    private static List<String> splitArgs(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.trim().isEmpty()) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        boolean started = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else cur.append(c);
            } else if (c == '"' || c == '\'') {
                quote = c;
                started = true;
            } else if (Character.isWhitespace(c)) {
                if (started) { out.add(cur.toString()); cur.setLength(0); started = false; }
            } else {
                cur.append(c);
                started = true;
            }
        }
        if (started) out.add(cur.toString());
        return out;
    }

    public static String cleanLog(String line) {
        Matcher m = CDATA.matcher(line);
        if (m.find()) line = m.group(1);
        return LOG4J_TAG.matcher(line).replaceAll("").stripTrailing();
    }

    public static void prepareNatives(Config cfg, Map<String, Object> vjson) {
        String vid = Json.str(vjson.get("id"));
        Path target = cfg.nativesDir().resolve(vid);
        List<Map<String, Object>> natives = Versions.libraryTasks(cfg, vjson).get("natives");
        boolean needSub = String.valueOf(Json.arr(Json.obj(vjson.get("arguments")).get("jvm")))
                .contains("${natives_directory}/java");
        boolean empty = true;
        try (java.util.stream.Stream<Path> s = Files.list(target)) { empty = !s.findAny().isPresent(); }
        catch (IOException ignored) { }
        if (!Files.isDirectory(target) || empty) Versions.extractNatives(cfg, vid, natives, false);
        Path sub = target.resolve("java");
        boolean subEmpty = true;
        try (java.util.stream.Stream<Path> s = Files.list(sub)) { subEmpty = !s.findAny().isPresent(); }
        catch (IOException ignored) { }
        if (needSub && (!Files.isDirectory(sub) || subEmpty)) Versions.extractNatives(cfg, vid, natives, true);
    }

    public static final class LaunchManager {
        private final Config cfg;
        private final Config.Accounts accounts;
        private Process proc;
        private final Object lock = new Object();
        private final List<String> lines = new ArrayList<>();
        private int seq = 0;
        private String version = "";
        private long startedAt = 0;
        private Integer exitCode = null;
        private String logPath = "";
        private volatile boolean preparing = false;
        private String error = "";

        public LaunchManager(Config cfg, Config.Accounts accounts) {
            this.cfg = cfg;
            this.accounts = accounts;
        }

        private boolean isRunning() { return proc != null && proc.isAlive(); }

        public Map<String, Object> status() {
            boolean running = isRunning();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("running", running);
            m.put("preparing", preparing);
            m.put("error", error);
            m.put("version", version);
            m.put("pid", running ? proc.pid() : 0);
            m.put("started_at", startedAt / 1000.0);
            m.put("exit_code", exitCode);
            m.put("uptime", running ? (System.currentTimeMillis() - startedAt) / 1000 : 0);
            m.put("log_path", logPath);
            return m;
        }

        private void append(String text) {
            synchronized (lock) {
                seq++;
                lines.add(text);
                if (lines.size() > 6000) lines.subList(0, 2000).clear();
            }
        }

        public Map<String, Object> logs(int after) {
            synchronized (lock) {
                int start = Math.max(0, after);
                List<String> chunk = start <= lines.size() ? new ArrayList<>(lines.subList(start, lines.size())) : new ArrayList<>();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("next", lines.size());
                m.put("lines", chunk);
                return m;
            }
        }

        public Map<String, Object> launch(String vid, Versions.Progress progress) {
            if (isRunning()) throw new RuntimeException("游戏已经在运行了");
            Map<String, Object> account = accounts.current();
            if (account == null) throw new RuntimeException("还没有登录账号，请先添加离线或微软账号");
            Map<String, Object> vjson = Versions.fetchVersionJson(cfg, vid);
            if (!Versions.isInstalled(cfg, vid)) throw new RuntimeException("版本 " + vid + " 还没安装完整，请先点击安装");
            account = Auth.ensureValid(account, cfg.getStr("ms_client_id"));
            accounts.upsert(account);
            synchronized (lock) { lines.clear(); seq = 0; }

            int required = Json.num(Json.obj(vjson.get("javaVersion")).get("majorVersion"), 8);
            append("[Aloxaz] 版本 " + vid + " 需要 Java " + required);
            Map<String, Object> found = JavaUtil.ensureJava(cfg, required, progress, cfg.getBool("auto_java", true));
            String javaPath = Json.str(found.get("path"));
            int major = Json.num(found.get("major"), 0);
            if (javaPath.isEmpty()) throw new RuntimeException("没有找到 Java " + required + "。请在设置里指定 Java 路径，或安装后重试。");
            if (major < required) throw new RuntimeException("当前 Java 版本过低（" + major + "），" + vid + " 需要 Java " + required + " 或更高。");
            append("[Aloxaz] 使用 Java：" + javaPath + "（" + major + "，" + Json.str(found.get("source")) + "）");

            prepareNatives(cfg, vjson);
            List<String> cmd = buildCommand(cfg, vjson, account, javaPath);
            try {
                Files.createDirectories(cfg.logsDir());
                logPath = cfg.logsDir().resolve("launch-" + vid + "-" +
                        java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".log").toString();
            } catch (IOException ignored) { }
            append("[Aloxaz] 启动参数：-cp <" + cmd.size() + " 个参数> " + Json.str(vjson.get("mainClass")));

            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(cfg.gameDir().toFile());
                pb.redirectErrorStream(true);
                proc = pb.start();
            } catch (IOException e) {
                throw new RuntimeException("启动游戏进程失败：" + e.getMessage());
            }
            version = vid;
            startedAt = System.currentTimeMillis();
            exitCode = null;

            final Process p = proc;
            final String lp = logPath;
            Thread pump = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                     java.io.BufferedWriter logf = Files.newBufferedWriter(Paths.get(lp), StandardCharsets.UTF_8)) {
                    logf.write("# 完整启动命令：\n# " + String.join(" ", cmd) + "\n");
                    String raw;
                    while ((raw = br.readLine()) != null) {
                        logf.write(raw + "\n");
                        logf.flush();
                        String clean = cleanLog(raw);
                        if (!clean.trim().isEmpty()) append(clean);
                    }
                } catch (Exception e) {
                    append("[Aloxaz] 日志读取中断：" + e.getMessage());
                }
                try { exitCode = p.waitFor(); } catch (InterruptedException ignored) { }
                append("[Aloxaz] 游戏进程已退出，返回码 " + exitCode);
            }, "game-log-pump");
            pump.setDaemon(true);
            pump.start();

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("pid", proc.pid());
            out.put("log", logPath);
            return out;
        }

        public Map<String, Object> launchAsync(String vid, Versions.Progress progress) {
            if (isRunning() || preparing) throw new RuntimeException("游戏已经在运行或正在启动");
            preparing = true;
            error = "";
            Thread t = new Thread(() -> {
                try { launch(vid, progress); }
                catch (Exception e) { error = e.getMessage() == null ? String.valueOf(e) : e.getMessage(); append("[Aloxaz] 启动失败：" + error); }
                finally { preparing = false; }
            }, "launch-worker");
            t.setDaemon(true);
            t.start();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("started", true);
            return out;
        }

        public Map<String, Object> stop() {
            Map<String, Object> out = new LinkedHashMap<>();
            if (!isRunning()) { out.put("ok", false); out.put("message", "游戏没有在运行"); return out; }
            Process p = proc;
            p.destroy();
            try {
                if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly();
                out.put("ok", true);
            } catch (InterruptedException e) {
                p.destroyForcibly();
                out.put("ok", false);
                out.put("message", e.getMessage());
            }
            return out;
        }
    }
}
