package com.aloxaz.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 版本清单、依赖解析、安装与进度聚合。 */
public final class Versions {
    public static final String MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    public static final String RESOURCES_URL = "https://resources.download.minecraft.net";

    private static Object manifestCache;
    private static long manifestTime;
    private static final Object MANIFEST_LOCK = new Object();

    private Versions() { }

    public static String osArchString() {
        String a = System.getProperty("os.arch", "").toLowerCase();
        if (a.equals("x86") || a.equals("i386") || a.equals("i686")) return "x86";
        if (a.equals("arm64") || a.equals("aarch64")) return "arm64";
        return "x86_64";
    }

    public static String osVersionString() { return System.getProperty("os.version", ""); }

    public static boolean ruleAllows(Object rulesObj, Map<String, Object> features) {
        if (!(rulesObj instanceof List)) return true;
        List<?> rules = (List<?>) rulesObj;
        if (rules.isEmpty()) return true;
        Map<String, Object> f = features == null ? Collections.emptyMap() : features;
        String osName = Config.systemName();
        String osArch = osArchString();
        String osVer = osVersionString();
        boolean allowed = false;
        for (Object ro : rules) {
            Map<String, Object> rule = Json.obj(ro);
            boolean ok = true;
            Map<String, Object> os = Json.obj(rule.get("os"));
            if (os.containsKey("name") && !osName.equals(Json.str(os.get("name")))) ok = false;
            if (os.containsKey("arch") && !osArch.equals(Json.str(os.get("arch")))) ok = false;
            if (os.containsKey("version")) {
                try {
                    if (!Pattern.compile(Json.str(os.get("version"))).matcher(osVer).find()) ok = false;
                } catch (Exception ignored) { }
            }
            Map<String, Object> feats = Json.obj(rule.get("features"));
            for (Map.Entry<String, Object> e : feats.entrySet()) {
                if (Json.bool(f.get(e.getKey())) != Json.bool(e.getValue())) ok = false;
            }
            if (ok) allowed = "allow".equals(Json.str(rule.get("action")));
        }
        return allowed;
    }

    public static List<String> flattenArgs(Object items, Map<String, Object> features) {
        List<String> out = new ArrayList<>();
        if (!(items instanceof List)) return out;
        for (Object item : (List<?>) items) {
            if (item instanceof String) out.add((String) item);
            else if (item instanceof Map) {
                Map<String, Object> m = Json.obj(item);
                if (!ruleAllows(m.get("rules"), features)) continue;
                Object v = m.get("value");
                if (v instanceof String) out.add((String) v);
                else if (v instanceof List) {
                    for (Object x : (List<?>) v) out.add(String.valueOf(x));
                }
            }
        }
        return out;
    }

    public static Map<String, Object> loadManifest(boolean force) {
        synchronized (MANIFEST_LOCK) {
            long now = System.currentTimeMillis();
            if (!force && manifestCache != null && now - manifestTime < 900_000L)
                return Json.obj(manifestCache);
            manifestCache = Net.getJson(MANIFEST_URL);
            manifestTime = now;
            return Json.obj(manifestCache);
        }
    }

    public static Map<String, Object> loadManifest() { return loadManifest(false); }

    public static List<Map<String, Object>> listVersions(String kind) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Json.arr(loadManifest().get("versions"))) {
            Map<String, Object> v = Json.obj(o);
            if ("release".equals(kind) && !"release".equals(Json.str(v.get("type")))) continue;
            if ("snapshot".equals(kind) && !"snapshot".equals(Json.str(v.get("type")))) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", v.get("id"));
            item.put("type", v.get("type"));
            item.put("releaseTime", v.get("releaseTime"));
            out.add(item);
        }
        return out;
    }

    public static Map<String, Object> latestIds() { return Json.obj(loadManifest().get("latest")); }

    public static Path versionJsonPath(Config cfg, String vid) {
        return cfg.versionsDir().resolve(vid).resolve(vid + ".json");
    }

    public static Map<String, Object> fetchVersionJson(Config cfg, String vid) {
        return fetchVersionJson(cfg, vid, false);
    }

    public static Map<String, Object> fetchVersionJson(Config cfg, String vid, boolean force) {
        Path path = versionJsonPath(cfg, vid);
        if (!force && Files.isRegularFile(path)) {
            try { return Json.parseObj(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)); }
            catch (Exception ignored) { }
        }
        Map<String, Object> meta = null;
        for (Object o : Json.arr(loadManifest().get("versions"))) {
            Map<String, Object> v = Json.obj(o);
            if (vid.equals(Json.str(v.get("id")))) { meta = v; break; }
        }
        if (meta == null) throw new IllegalArgumentException("未知版本：" + vid);
        Map<String, Object> data = Json.obj(Net.getJson(Json.str(meta.get("url"))));
        try {
            if (path.getParent() != null) Files.createDirectories(path.getParent());
            Files.write(path, Json.stringify(data).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) { }
        return data;
    }

    public static Path installedMarker(Config cfg, String vid) {
        return cfg.versionsDir().resolve(vid).resolve(".installed");
    }

    public static boolean isInstalled(Config cfg, String vid) {
        return Files.isRegularFile(installedMarker(cfg, vid))
                && Files.isRegularFile(clientJarPath(cfg, vid));
    }

    private static boolean isNativeLib(Map<String, Object> lib) {
        if (lib.containsKey("natives")) return true;
        String[] parts = Json.str(lib.get("name")).split(":");
        return parts.length >= 4 && parts[3].startsWith("natives-");
    }

    private static String nativeClassifier(Map<String, Object> lib, String osName) {
        if (lib.containsKey("natives")) return Json.str(Json.obj(lib.get("natives")).get(osName), null);
        String[] parts = Json.str(lib.get("name")).split(":");
        if (parts.length >= 4 && parts[3].startsWith("natives-")) return parts[3];
        return null;
    }

    public static Map<String, List<Map<String, Object>>> libraryTasks(Config cfg, Map<String, Object> vjson) {
        Map<String, Object> features = new LinkedHashMap<>();
        features.put("is_demo_user", false);
        features.put("has_custom_resolution", false);
        List<Map<String, Object>> normal = new ArrayList<>();
        List<Map<String, Object>> natives = new ArrayList<>();
        String osName = Config.systemName();
        for (Object lo : Json.arr(vjson.get("libraries"))) {
            Map<String, Object> lib = Json.obj(lo);
            if (!ruleAllows(lib.get("rules"), features)) continue;
            Map<String, Object> downloads = Json.obj(lib.get("downloads"));
            if (isNativeLib(lib)) {
                String classifier = nativeClassifier(lib, osName);
                if (classifier == null) continue;
                if (lib.containsKey("natives")) {
                    Map<String, Object> art = Json.obj(Json.obj(downloads.get("classifiers")).get(classifier));
                    if (art.isEmpty()) continue;
                    Map<String, Object> t = task(art, cfg.librariesDir().resolve(Json.str(art.get("path"))));
                    if (t == null) continue;
                    Object ex = Json.obj(lib.get("extract")).get("exclude");
                    t.put("exclude", ex instanceof List ? ex : java.util.Arrays.asList("META-INF/"));
                    natives.add(t);
                } else {
                    Map<String, Object> art = Json.obj(downloads.get("artifact"));
                    if (art.isEmpty()) continue;
                    Map<String, Object> t = task(art, cfg.librariesDir().resolve(Json.str(art.get("path"))));
                    if (t == null) continue;
                    t.put("exclude", java.util.Arrays.asList("META-INF/"));
                    natives.add(t);
                }
                continue;
            }
            Map<String, Object> art = Json.obj(downloads.get("artifact"));
            if (art.isEmpty()) continue;
            Map<String, Object> t = task(art, cfg.librariesDir().resolve(Json.str(art.get("path"))));
            if (t != null) normal.add(t);
        }
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        out.put("normal", dedupe(normal));
        out.put("natives", dedupe(natives));
        return out;
    }

    public static Map<String, Object> task(Map<String, Object> art, Path dest) {
        String url = Json.str(art.get("url"));
        if (url.isEmpty()) return null;
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("url", url);
        t.put("dest", dest.toString());
        t.put("sha1", art.get("sha1"));
        t.put("size", art.get("size"));
        return t;
    }

    public static List<String> classpathEntries(Config cfg, Map<String, Object> vjson) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> t : libraryTasks(cfg, vjson).get("normal")) out.add(Json.str(t.get("dest")));
        return out;
    }

    public static Path clientJarPath(Config cfg, String vid) {
        return cfg.versionsDir().resolve(vid).resolve(vid + ".jar");
    }

    public static Path assetIndex(Config cfg, Map<String, Object> vjson) {
        Map<String, Object> info = Json.obj(vjson.get("assetIndex"));
        String idxId = Json.str(info.get("id"), Json.str(vjson.get("assets"), "legacy"));
        return cfg.assetsDir().resolve("indexes").resolve(idxId + ".json");
    }

    public static Map<String, Object> loadAssetIndex(Config cfg, Map<String, Object> vjson) {
        Path path = assetIndex(cfg, vjson);
        if (Files.isRegularFile(path)) {
            try { return Json.parseObj(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)); }
            catch (Exception ignored) { }
        }
        Map<String, Object> info = Json.obj(vjson.get("assetIndex"));
        Map<String, Object> data = Json.obj(Net.getJson(Json.str(info.get("url"))));
        try {
            if (path.getParent() != null) Files.createDirectories(path.getParent());
            Files.write(path, Json.stringify(data).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) { }
        return data;
    }

    public static Path assetObjectPath(Config cfg, String hash) {
        return cfg.assetsDir().resolve("objects").resolve(hash.substring(0, 2)).resolve(hash);
    }

    /** 安装进度聚合器（线程安全）。 */
    public static final class Progress {
        private final Object lock = new Object();
        public String stage = "准备中";
        public long done = 0;
        public long total = 0;
        public int filesDone = 0;
        public int filesTotal = 0;
        public String error = "";
        public boolean finished = false;
        private final long startedAt = System.currentTimeMillis();

        public void addBytes(long n) { synchronized (lock) { done += n; } }
        public void setTotal(long n) { synchronized (lock) { total = n; } }
        public void addFile() { synchronized (lock) { filesDone++; } }
        public void setStage(String text) { synchronized (lock) { stage = text; } }
        public void setFilesTotal(int n) { synchronized (lock) { filesTotal = n; } }
        public void fail(String msg) { synchronized (lock) { error = msg; finished = true; stage = "失败"; } }
        public void finish() { synchronized (lock) { stage = "完成"; finished = true; } }
        public Object lock() { return lock; }

        public Map<String, Object> snapshot() {
            synchronized (lock) {
                double pct = total > 0 ? (done * 100.0 / total) : (finished ? 100.0 : 0.0);
                double elapsed = Math.max(0.001, (System.currentTimeMillis() - startedAt) / 1000.0);
                double speed = done / elapsed / 1048576.0;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("stage", stage);
                m.put("done", done);
                m.put("total", total);
                m.put("percent", Math.round(Math.min(100.0, pct) * 10) / 10.0);
                m.put("files_done", filesDone);
                m.put("files_total", filesTotal);
                m.put("error", error);
                m.put("finished", finished);
                m.put("speed", Math.round(speed * 100) / 100.0);
                return m;
            }
        }
    }

    private static List<Map<String, Object>> dedupe(List<Map<String, Object>> tasks) {
        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : tasks) {
            if (seen.add(Json.str(t.get("dest")))) out.add(t);
        }
        return out;
    }

    public static Map<String, Object> buildTasks(Config cfg, Map<String, Object> vjson, boolean withAssets) {
        String vid = Json.str(vjson.get("id"));
        Map<String, List<Map<String, Object>>> libs = libraryTasks(cfg, vjson);
        Map<String, Object> jar = Json.obj(Json.obj(vjson.get("downloads")).get("client"));
        Map<String, Object> jarTask = task(jar, clientJarPath(cfg, vid));
        if (jarTask == null) jarTask = new LinkedHashMap<>();

        Map<String, Object> loggingTask = null;
        Map<String, Object> logCfg = Json.obj(Json.obj(vjson.get("logging")).get("client"));
        if (!Json.obj(logCfg.get("file")).isEmpty()) {
            Map<String, Object> f = Json.obj(logCfg.get("file"));
            loggingTask = task(f, cfg.assetsDir().resolve("log_configs").resolve(Json.str(f.get("id"))));
        }

        Map<String, Object> assetsIndexTask = null;
        Map<String, Object> assetIndexData = null;
        Map<String, Object> info = Json.obj(vjson.get("assetIndex"));
        if (!Json.str(info.get("url")).isEmpty()) {
            assetsIndexTask = task(info, cfg.assetsDir().resolve("indexes").resolve(Json.str(info.get("id")) + ".json"));
            try { assetIndexData = loadAssetIndex(cfg, vjson); } catch (Exception ignored) { }
        }

        List<Map<String, Object>> assetObjs = new ArrayList<>();
        if (withAssets && assetIndexData != null) {
            for (Object o : Json.obj(assetIndexData.get("objects")).values()) {
                String h = Json.str(Json.obj(o).get("hash"));
                if (h.isEmpty()) continue;
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("url", RESOURCES_URL + "/" + h.substring(0, 2) + "/" + h);
                t.put("dest", assetObjectPath(cfg, h).toString());
                t.put("size", Json.obj(o).get("size"));
                assetObjs.add(t);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jar", jarTask);
        out.put("normal", libs.get("normal"));
        out.put("natives", libs.get("natives"));
        out.put("assets_index", assetsIndexTask);
        out.put("assets", assetObjs);
        out.put("logging", loggingTask);
        out.put("virtual", assetIndexData != null &&
                (Json.bool(assetIndexData.get("virtual")) || Json.bool(assetIndexData.get("map_to_resources"))));
        out.put("asset_index_data", assetIndexData);
        return out;
    }

    @SuppressWarnings("unchecked")
    public static long[] planSize(Map<String, Object> tasks) {
        long total = 0;
        int count = 0;
        List<List<Map<String, Object>>> groups = new ArrayList<>();
        groups.add(Collections.singletonList((Map<String, Object>) tasks.get("jar")));
        groups.add((List<Map<String, Object>>) tasks.get("normal"));
        groups.add((List<Map<String, Object>>) tasks.get("natives"));
        groups.add((List<Map<String, Object>>) tasks.get("assets"));
        if (tasks.get("logging") != null) groups.add(Collections.singletonList((Map<String, Object>) tasks.get("logging")));
        if (tasks.get("assets_index") != null) groups.add(Collections.singletonList((Map<String, Object>) tasks.get("assets_index")));
        for (List<Map<String, Object>> g : groups) {
            for (Map<String, Object> t : g) {
                if (Files.isRegularFile(Paths.get(Json.str(t.get("dest"))))) continue;
                total += Json.num(t.get("size"), 0L);
                count++;
            }
        }
        return new long[]{total, count};
    }

    public static String extractNatives(Config cfg, String vid,
                                        List<Map<String, Object>> nativeTasks, boolean intoSubdir) {
        Path target = intoSubdir ? cfg.nativesDir().resolve(vid).resolve("java") : cfg.nativesDir().resolve(vid);
        try { Files.createDirectories(target); } catch (IOException ignored) { }
        for (Map<String, Object> t : nativeTasks) {
            Path zipPath = Paths.get(Json.str(t.get("dest")));
            if (!Files.isRegularFile(zipPath)) continue;
            List<String> exclude = new ArrayList<>();
            Object ex = t.get("exclude");
            if (ex instanceof List) for (Object x : (List<?>) ex) exclude.add(Json.str(x));
            try (ZipFile z = new ZipFile(zipPath.toFile())) {
                java.util.Enumeration<? extends ZipEntry> en = z.entries();
                while (en.hasMoreElements()) {
                    ZipEntry entry = en.nextElement();
                    if (entry.isDirectory()) continue;
                    String name = entry.getName();
                    boolean skip = false;
                    for (String x : exclude) if (name.startsWith(x)) { skip = true; break; }
                    if (skip) continue;
                    if (name.contains("/") || name.contains("\\")) {
                        int idx = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
                        name = name.substring(idx + 1);
                        if (name.isEmpty()) continue;
                    }
                    Path out = target.resolve(name);
                    try (InputStream in = z.getInputStream(entry)) { Files.copy(in, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
                }
            } catch (Exception ignored) { }
        }
        return target.toString();
    }

    @SuppressWarnings("unchecked")
    public static void install(Config cfg, String vid, Progress progress, boolean withAssets, int threads) {
        cfg.ensureDirs();
        Map<String, Object> vjson = fetchVersionJson(cfg, vid);
        Map<String, Object> tasks = buildTasks(cfg, vjson, withAssets);
        long[] plan = planSize(tasks);
        progress.setTotal(plan[0]);
        progress.setFilesTotal((int) plan[1]);
        java.util.function.LongConsumer tracker = progress::addBytes;
        try {
            progress.setStage("下载客户端");
            Map<String, Object> jar = (Map<String, Object>) tasks.get("jar");
            Net.download(Json.str(jar.get("url")), Paths.get(Json.str(jar.get("dest"))),
                    Json.str(jar.get("sha1"), null), jar.get("size") == null ? null : Json.num(jar.get("size"), 0L), tracker);
            progress.addFile();

            progress.setStage("下载依赖库（" + ((List<?>) tasks.get("normal")).size() + " 个）");
            List<String> errs = new Net.DownloadBatch((List<Map<String, Object>>) tasks.get("normal"), threads, tracker, progress::addFile).run();
            if (!errs.isEmpty()) throw new RuntimeException("依赖库下载失败：" + errs.get(0));

            progress.setStage("下载原生库（" + ((List<?>) tasks.get("natives")).size() + " 个）");
            errs = new Net.DownloadBatch((List<Map<String, Object>>) tasks.get("natives"), Math.min(threads, 8), tracker, progress::addFile).run();
            if (!errs.isEmpty()) throw new RuntimeException("原生库下载失败：" + errs.get(0));

            if (tasks.get("logging") != null) {
                progress.setStage("下载日志配置");
                Map<String, Object> t = (Map<String, Object>) tasks.get("logging");
                Net.download(Json.str(t.get("url")), Paths.get(Json.str(t.get("dest"))),
                        Json.str(t.get("sha1"), null), t.get("size") == null ? null : Json.num(t.get("size"), 0L), tracker);
            }
            if (tasks.get("assets_index") != null) {
                progress.setStage("下载资源索引");
                Map<String, Object> t = (Map<String, Object>) tasks.get("assets_index");
                Net.download(Json.str(t.get("url")), Paths.get(Json.str(t.get("dest"))),
                        Json.str(t.get("sha1"), null), t.get("size") == null ? null : Json.num(t.get("size"), 0L), tracker);
            }
            List<Map<String, Object>> assets = (List<Map<String, Object>>) tasks.get("assets");
            if (withAssets && !assets.isEmpty()) {
                progress.setStage("下载游戏资源（" + assets.size() + " 个文件）");
                errs = new Net.DownloadBatch(assets, threads, tracker, progress::addFile).run();
                if (!errs.isEmpty()) throw new RuntimeException("资源下载失败 " + errs.size() + " 个，例如 " + errs.get(0));
            }
            progress.setStage("解压原生库");
            extractNatives(cfg, vid, (List<Map<String, Object>>) tasks.get("natives"), false);
            if (Json.bool(tasks.get("virtual"))) {
                progress.setStage("构建资源虚拟目录（旧版本）");
                buildVirtualAssets(cfg, vjson, Json.obj(tasks.get("asset_index_data")));
            }
            Map<String, Object> marker = new LinkedHashMap<>();
            marker.put("installed_at", System.currentTimeMillis() / 1000.0);
            marker.put("version", vid);
            Config.writeJsonAtomic(installedMarker(cfg, vid), marker);
            progress.finish();
        } catch (Exception e) {
            progress.fail(e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            throw new RuntimeException(e);
        }
    }

    public static void buildVirtualAssets(Config cfg, Map<String, Object> vjson, Map<String, Object> index) {
        if (index == null) return;
        String idxId = Json.str(vjson.get("assets"), Json.str(Json.obj(vjson.get("assetIndex")).get("id"), "legacy"));
        Path root = cfg.assetsDir().resolve("virtual").resolve(idxId);
        try { Files.createDirectories(root); } catch (IOException ignored) { }
        for (Map.Entry<String, Object> e : Json.obj(index.get("objects")).entrySet()) {
            String resName = e.getKey();
            String hash = Json.str(Json.obj(e.getValue()).get("hash"));
            Path src = assetObjectPath(cfg, hash);
            if (!Files.isRegularFile(src)) continue;
            Path dst = root;
            for (String part : resName.split("/")) dst = dst.resolve(part);
            if (Files.isRegularFile(dst)) continue;
            try {
                if (dst.getParent() != null) Files.createDirectories(dst.getParent());
                Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) { }
        }
    }

    public static List<String> installedVersions(Config cfg) {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(cfg.versionsDir())) return out;
        try (java.util.stream.Stream<Path> s = Files.list(cfg.versionsDir())) {
            s.forEach(p -> {
                if (isInstalled(cfg, p.getFileName().toString())) out.add(p.getFileName().toString());
            });
        } catch (IOException ignored) { }
        Collections.sort(out);
        return out;
    }
}
