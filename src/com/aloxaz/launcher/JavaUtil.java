package com.aloxaz.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Java 运行时：检测、版本识别、自动下载 Mojang 官方运行时。 */
public final class JavaUtil {
    private static final String RUNTIME_ALL_URL =
            "https://launchermeta.mojang.com/v1/products/java-runtime/2ec0cc96c44e5a76b9c8b7c39df7210883d12871/all.json";
    private static final Map<Integer, List<String>> COMPONENTS = new LinkedHashMap<>();
    static {
        COMPONENTS.put(8, Arrays.asList("jre-legacy"));
        COMPONENTS.put(16, Arrays.asList("java-runtime-alpha"));
        COMPONENTS.put(17, Arrays.asList("java-runtime-beta", "java-runtime-gamma"));
        COMPONENTS.put(21, Arrays.asList("java-runtime-delta"));
        COMPONENTS.put(25, Arrays.asList("java-runtime-epsilon"));
    }
    private static final Map<String, String[]> PROBE_CACHE = new LinkedHashMap<>();

    private JavaUtil() { }

    public static String platformKey() {
        String os = Config.systemName();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        String mach = (arch.equals("x86_64") || arch.equals("amd64")) ? "x86_64"
                : (arch.equals("arm64") || arch.equals("aarch64")) ? "arm64" : "x86";
        if ("windows".equals(os)) {
            if ("x86_64".equals(mach)) return "windows-x64";
            if ("arm64".equals(mach)) return "windows-arm64";
            return "windows-x86";
        }
        if ("osx".equals(os)) return "arm64".equals(mach) ? "mac-os-arm64" : "mac-os";
        return "x86".equals(mach) ? "linux-i386" : "linux";
    }

    public static String javaExe(String home) {
        return Paths.get(home, "bin", "windows".equals(Config.systemName()) ? "javaw.exe" : "java").toString();
    }

    public static int parseMajor(String text) {
        Matcher m = Pattern.compile("version \"([^\"]+)\"").matcher(text);
        String ver;
        if (m.find()) ver = m.group(1);
        else {
            Matcher m2 = Pattern.compile("(\\d+)[.\\d_]*").matcher(text);
            if (!m2.find()) return 0;
            ver = m2.group(1);
        }
        String[] parts = ver.split("[._+-]");
        try {
            int first = Integer.parseInt(parts[0]);
            if (first == 1 && parts.length > 1) return Integer.parseInt(parts[1]);
            return first;
        } catch (Exception e) { return 0; }
    }

    public static Map<String, Object> probe(String path) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("major", 0);
        out.put("desc", "");
        if (path == null || path.isEmpty()) { out.put("desc", "未设置"); return out; }
        String p = path;
        if (Files.isDirectory(Paths.get(p))) p = javaExe(p);
        if (!Files.isRegularFile(Paths.get(p))) { out.put("desc", "路径不存在"); return out; }
        synchronized (PROBE_CACHE) {
            if (PROBE_CACHE.containsKey(p)) {
                String[] c = PROBE_CACHE.get(p);
                out.put("major", Integer.parseInt(c[0]));
                out.put("desc", c[1]);
                return out;
            }
        }
        try {
            Process proc = new ProcessBuilder(p, "-version")
                    .redirectErrorStream(true).start();
            byte[] bytes;
            try {
                if (!proc.waitFor(20, TimeUnit.SECONDS)) { proc.destroyForcibly(); out.put("desc", "执行超时"); return out; }
                bytes = proc.getInputStream().readAllBytes();
            } finally { proc.destroy(); }
            String text = new String(bytes, StandardCharsets.UTF_8);
            int major = parseMajor(text);
            String first = text.trim().isEmpty() ? "" : text.trim().split("\\R")[0];
            out.put("major", major);
            out.put("desc", first);
            if (major > 0) synchronized (PROBE_CACHE) { PROBE_CACHE.put(p, new String[]{String.valueOf(major), first}); }
        } catch (Exception e) {
            out.put("desc", "无法执行：" + e.getMessage());
        }
        return out;
    }

    private static List<String> candidateDirs() {
        List<String> out = new ArrayList<>();
        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome != null && !javaHome.isEmpty()) out.add(javaHome);
        String javaBin = Paths.get(System.getProperty("java.home"), "bin",
                "windows".equals(Config.systemName()) ? "java.exe" : "java").toString();
        if (Files.isRegularFile(Paths.get(javaBin))) {
            out.add(Paths.get(System.getProperty("java.home")).toString());
        }
        String os = Config.systemName();
        if ("windows".equals(os)) {
            for (String root : Arrays.asList(System.getenv("APPDATA"), System.getenv("LOCALAPPDATA"))) {
                if (root == null || root.isEmpty()) continue;
                Path base = Paths.get(root, "Programs", "Eclipse Adoptium");
                addChildren(out, base, false);
                Path local = Paths.get(root, "Programs");
                addChildren(out, local, false);
            }
            for (String root : Arrays.asList(System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"))) {
                if (root == null || root.isEmpty()) continue;
                for (String sub : Arrays.asList("Java", "Eclipse Adoptium", "Microsoft", "Amazon Corretto", "Zulu", "BellSoft", "Semeru")) {
                    Path base = Paths.get(root, sub);
                    if (!Files.isDirectory(base)) continue;
                    try (java.util.stream.Stream<Path> s = Files.list(base)) {
                        s.sorted(Comparator.reverseOrder()).forEach(d -> {
                            out.add(d.toString());
                            out.add(d.resolve("jre").toString());
                        });
                    } catch (IOException ignored) { }
                }
            }
        } else if ("osx".equals(os)) {
            addChildren(out, Paths.get("/Library/Java/JavaVirtualMachines"), true);
            out.add("/opt/homebrew/opt/openjdk");
        } else {
            for (String base : Arrays.asList("/usr/lib/jvm", "/usr/java", "/opt/java")) {
                addChildren(out, Paths.get(base), false);
            }
        }
        return out;
    }

    private static void addChildren(List<String> out, Path base, boolean macBundle) {
        if (!Files.isDirectory(base)) return;
        try (java.util.stream.Stream<Path> s = Files.list(base)) {
            s.sorted(Comparator.reverseOrder()).forEach(d -> {
                out.add(macBundle ? d.resolve("Contents").resolve("Home").toString() : d.toString());
                if (!macBundle) out.add(d.resolve("jre").toString());
            });
        } catch (IOException ignored) { }
    }

    public static List<Map<String, Object>> installedRuntimes(Config cfg) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(cfg.javaDir())) return out;
        try (java.util.stream.Stream<Path> s = Files.list(cfg.javaDir())) {
            s.forEach(comp -> {
                String home = comp.toString();
                String exe = javaExe(home);
                if (Files.isRegularFile(Paths.get(exe))) {
                    Map<String, Object> p = probe(exe);
                    Map<String, Object> rt = new LinkedHashMap<>();
                    rt.put("component", comp.getFileName().toString());
                    rt.put("home", home);
                    rt.put("path", exe);
                    rt.put("major", p.get("major"));
                    rt.put("desc", p.get("desc"));
                    out.add(rt);
                }
            });
        } catch (IOException ignored) { }
        return out;
    }

    public static Map<String, Object> findJava(Config cfg, Integer requiredMajor) {
        String setting = cfg.getStr("java_path").trim();
        if (!setting.isEmpty()) {
            Map<String, Object> p = probe(setting);
            int major = Json.num(p.get("major"), 0);
            if (major > 0) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("path", Files.isDirectory(Paths.get(setting)) ? javaExe(setting) : setting);
                r.put("major", major);
                r.put("desc", p.get("desc"));
                r.put("source", "手动设置");
                return r;
            }
        }
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (Map<String, Object> rt : installedRuntimes(cfg)) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("path", rt.get("path"));
            r.put("major", rt.get("major"));
            r.put("desc", rt.get("desc"));
            r.put("source", "官方运行时 " + Json.str(rt.get("component")));
            candidates.add(r);
        }
        for (String d : candidateDirs()) {
            Map<String, Object> p = probe(d);
            int major = Json.num(p.get("major"), 0);
            if (major > 0) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("path", Files.isDirectory(Paths.get(d)) ? javaExe(d) : d);
                r.put("major", major);
                r.put("desc", p.get("desc"));
                r.put("source", "系统检测");
                candidates.add(r);
            }
        }
        if (candidates.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("path", ""); r.put("major", 0); r.put("desc", ""); r.put("source", "未找到");
            return r;
        }
        int need = Math.max(requiredMajor == null ? 0 : requiredMajor, 8);
        List<Map<String, Object>> ok = new ArrayList<>();
        for (Map<String, Object> c : candidates) if (Json.num(c.get("major"), 0) >= need) ok.add(c);
        if (!ok.isEmpty()) {
            ok.sort(Comparator.comparingInt(c -> Json.num(c.get("major"), 0)));
            return ok.get(0);
        }
        candidates.sort(Comparator.comparingInt((Map<String, Object> c) -> Json.num(c.get("major"), 0)).reversed());
        return candidates.get(0);
    }

    private static String[] runtimeManifest(String component) {
        Map<String, Object> data = Json.obj(Net.getJson(RUNTIME_ALL_URL));
        String key = platformKey();
        List<Object> entries = Json.arr(Json.obj(data.get(key)).get(component));
        if (entries.isEmpty()) throw new RuntimeException("官方没有为当前平台提供 " + component);
        Object best = null;
        String bestVer = "";
        for (Object o : entries) {
            String v = Json.str(Json.obj(Json.obj(o).get("version")).get("released"));
            if (v.compareTo(bestVer) >= 0) { bestVer = v; best = o; }
        }
        Map<String, Object> e = Json.obj(best);
        return new String[]{Json.str(Json.obj(e.get("manifest")).get("url")),
                Json.str(Json.obj(e.get("version")).get("name"))};
    }

    public static String installRuntime(Config cfg, String component, Versions.Progress progress, int threads) {
        String[] info = runtimeManifest(component);
        Map<String, Object> manifest = Json.obj(Net.getJson(info[0]));
        Path home = cfg.javaDir().resolve(component);
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (Map.Entry<String, Object> e : Json.obj(manifest.get("files")).entrySet()) {
            Map<String, Object> fi = Json.obj(e.getValue());
            String rel = e.getKey().replaceFirst("^\\./", "");
            Path dest = home;
            for (String part : rel.split("/")) dest = dest.resolve(part);
            String type = Json.str(fi.get("type"));
            if ("directory".equals(type)) { try { Files.createDirectories(dest); } catch (IOException ignored) { } continue; }
            if ("link".equals(type)) continue;
            Map<String, Object> dl = Json.obj(Json.obj(fi.get("downloads")).get("raw"));
            if (dl.isEmpty()) continue;
            Map<String, Object> t = Versions.task(dl, dest);
            if (t == null) continue;
            t.put("exec", Json.bool(fi.get("executable")));
            tasks.add(t);
        }
        List<String> errors = new Net.DownloadBatch(tasks, threads, progress == null ? null : progress::addBytes, null).run();
        if (!errors.isEmpty()) throw new RuntimeException("Java 运行时下载失败：" + errors.get(0));
        if (!"windows".equals(Config.systemName())) {
            for (Map<String, Object> t : tasks) {
                if (Json.bool(t.get("exec"))) {
                    try {
                        Path p = Paths.get(Json.str(t.get("dest")));
                        p.toFile().setExecutable(true, false);
                    } catch (Exception ignored) { }
                }
            }
        }
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("component", component);
        marker.put("version", info[1]);
        marker.put("installed_at", 0);
        Config.writeJsonAtomic(home.resolve(".aloxaz-runtime.json"), marker);
        return home.toString();
    }

    public static Map<String, Object> ensureJava(Config cfg, Integer requiredMajor,
                                                 Versions.Progress progress, boolean allowDownload) {
        int need = requiredMajor == null ? 8 : requiredMajor;
        Map<String, Object> found = findJava(cfg, need);
        if (!Json.str(found.get("path")).isEmpty() && Json.num(found.get("major"), 0) >= need) return found;
        if (!allowDownload) return found;
        for (Map.Entry<Integer, List<String>> e : COMPONENTS.entrySet()) {
            if (e.getKey() >= need) {
                List<String> comps = e.getValue();
                String comp = comps.get(comps.size() - 1);
                try {
                    String home = installRuntime(cfg, comp, progress, 12);
                    Map<String, Object> p = probe(javaExe(home));
                    int major = Json.num(p.get("major"), 0);
                    if (major >= need) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("path", javaExe(home));
                        r.put("major", major);
                        r.put("desc", p.get("desc"));
                        r.put("source", "自动下载 " + comp);
                        return r;
                    }
                } catch (Exception ignored) { }
            }
        }
        return findJava(cfg, need);
    }
}
