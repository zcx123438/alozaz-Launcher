package com.aloxaz.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 路径、配置与账号存储；与 Python 版 config.json / accounts.json 格式兼容。 */
public final class Config {
    public static final String APP = "Aloxaz";
    public static final String VERSION = "1.1.0";

    public static String systemName() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) return "windows";
        if (os.contains("mac") || os.contains("darwin")) return "osx";
        return "linux";
    }

    public static String defaultDataDir() {
        String os = systemName();
        String home = System.getProperty("user.home", ".");
        if ("windows".equals(os)) {
            String appdata = System.getenv("APPDATA");
            return Paths.get(appdata != null && !appdata.isEmpty() ? appdata : home, APP).toString();
        }
        if ("osx".equals(os)) {
            return Paths.get(home, "Library", "Application Support", APP).toString();
        }
        String xdg = System.getenv("XDG_DATA_HOME");
        return (xdg != null && !xdg.isEmpty())
                ? Paths.get(xdg, APP).toString() : Paths.get(home, ".aloxaz").toString();
    }

    public static final Map<String, Object> DEFAULTS = new LinkedHashMap<>();
    static {
        DEFAULTS.put("player_name", "Aloxaz");
        DEFAULTS.put("memory_mb", 4096);
        DEFAULTS.put("java_path", "");
        DEFAULTS.put("game_dir", "");
        DEFAULTS.put("auto_java", true);
        DEFAULTS.put("threads", 16);
        DEFAULTS.put("ms_client_id", "");
        DEFAULTS.put("window_width", 0);
        DEFAULTS.put("window_height", 0);
        DEFAULTS.put("jvm_args", "");
        DEFAULTS.put("last_version", "");
        DEFAULTS.put("close_launcher_on_game", false);
    }

    public final Path dataDir;
    public final Path path;
    private final Map<String, Object> data = new LinkedHashMap<>();
    private static final Object LOCK = new Object();

    public Config(String dataDir) {
        this.dataDir = Paths.get(dataDir == null ? defaultDataDir() : dataDir).toAbsolutePath().normalize();
        try { Files.createDirectories(this.dataDir); } catch (IOException ignored) { }
        this.path = this.dataDir.resolve("config.json");
        data.putAll(DEFAULTS);
        load();
    }

    private void load() {
        try {
            if (Files.isRegularFile(path)) {
                Map<String, Object> stored = Json.parseObj(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
                data.putAll(stored);
            }
        } catch (Exception ignored) { }
    }

    static void writeJsonAtomic(Path path, Object value) {
        synchronized (LOCK) {
            try {
                Path tmp = Paths.get(path.toString() + ".tmp");
                Files.write(tmp, Json.stringify(value).getBytes(StandardCharsets.UTF_8));
                try {
                    Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException ignored) { }
        }
    }

    public void save() { writeJsonAtomic(path, data); }

    public Object get(String key) {
        Object v = data.get(key);
        return v == null ? DEFAULTS.get(key) : v;
    }

    public String getStr(String key) { return Json.str(get(key)); }
    public int getInt(String key, int def) { return Json.num(get(key), def); }
    public boolean getBool(String key, boolean def) { return Json.bool(get(key), def); }

    public void update(Map<String, Object> patch) {
        synchronized (LOCK) {
            for (Map.Entry<String, Object> e : patch.entrySet()) {
                if (DEFAULTS.containsKey(e.getKey())) data.put(e.getKey(), e.getValue());
            }
            save();
        }
    }

    public Map<String, Object> view() { return new LinkedHashMap<>(data); }

    public Path versionsDir() { return dataDir.resolve("versions"); }
    public Path librariesDir() { return dataDir.resolve("libraries"); }
    public Path assetsDir() { return dataDir.resolve("assets"); }
    public Path nativesDir() { return dataDir.resolve("natives"); }
    public Path javaDir() { return dataDir.resolve("java"); }
    public Path logsDir() { return dataDir.resolve("logs"); }

    public Path gameDir() {
        String g = getStr("game_dir");
        Path p = g.isEmpty() ? dataDir.resolve("game") : Paths.get(g);
        try { Files.createDirectories(p); } catch (IOException ignored) { }
        return p;
    }

    public void ensureDirs() {
        for (Path p : new Path[]{versionsDir(), librariesDir(), assetsDir(), nativesDir(), javaDir(), logsDir(), gameDir()}) {
            try { Files.createDirectories(p); } catch (IOException ignored) { }
        }
    }

    /** accounts.json 管理。 */
    public static final class Accounts {
        private final Config config;
        private final Path path;
        private Map<String, Object> data = new LinkedHashMap<>();

        public Accounts(Config config) {
            this.config = config;
            this.path = config.dataDir.resolve("accounts.json");
            data.put("current", null);
            data.put("accounts", new ArrayList<>());
            load();
        }

        @SuppressWarnings("unchecked")
        private void load() {
            try {
                if (Files.isRegularFile(path)) {
                    Map<String, Object> stored = Json.parseObj(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
                    if (stored.containsKey("accounts")) data = stored;
                }
            } catch (Exception ignored) { }
        }

        private void save() { writeJsonAtomic(path, data); }

        @SuppressWarnings("unchecked")
        public List<Map<String, Object>> accounts() {
            Object o = data.get("accounts");
            if (!(o instanceof List)) {
                List<Map<String, Object>> empty = new ArrayList<>();
                data.put("accounts", empty);
                return empty;
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : (List<Object>) o) out.add(Json.obj(item));
            return out;
        }

        public Map<String, Object> current() {
            Object cur = data.get("current");
            if (cur == null) return null;
            for (Map<String, Object> a : accounts()) {
                if (cur.equals(a.get("id"))) return a;
            }
            return null;
        }

        public void setCurrent(String id) { data.put("current", id); save(); }

        public Map<String, Object> upsert(Map<String, Object> account) {
            List<Map<String, Object>> list = accounts();
            for (int i = 0; i < list.size(); i++) {
                if (Json.str(account.get("id")).equals(Json.str(list.get(i).get("id")))) {
                    list.set(i, account);
                    data.put("accounts", list);
                    data.put("current", account.get("id"));
                    save();
                    return account;
                }
            }
            list.add(account);
            data.put("accounts", list);
            data.put("current", account.get("id"));
            save();
            return account;
        }

        @SuppressWarnings("unchecked")
        public void remove(String id) {
            List<Object> kept = new ArrayList<>();
            for (Map<String, Object> a : accounts()) {
                if (!id.equals(Json.str(a.get("id")))) kept.add(a);
            }
            data.put("accounts", kept);
            if (id.equals(Json.str(data.get("current")))) {
                data.put("current", kept.isEmpty() ? null : Json.obj(kept.get(0)).get("id"));
            }
            save();
        }

        public Map<String, Object> publicView() {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> a : accounts()) {
                Map<String, Object> safe = new LinkedHashMap<>();
                safe.put("id", a.get("id"));
                safe.put("type", a.get("type"));
                safe.put("name", a.get("name"));
                safe.put("uuid", a.get("uuid"));
                safe.put("skin_head", Json.str(a.get("skin_head")));
                out.add(safe);
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("current", data.get("current"));
            view.put("list", out);
            return view;
        }
    }
}
