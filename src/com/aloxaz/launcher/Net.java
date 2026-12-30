package com.aloxaz.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

/** HTTP 工具：JSON 请求与带进度、SHA1 校验的并发下载（仅 JDK 标准库）。 */
public final class Net {
    public static final String USER_AGENT = "AloxazLauncher/" + Config.VERSION + " (contact: local)";
    private static final int CHUNK = 1 << 16;
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private Net() { }

    public static final class Result {
        public final int status;
        public final String body;
        public final Map<String, Object> json;

        public Result(int status, String body) {
            this.status = status;
            this.body = body;
            Object parsed = null;
            try { parsed = Json.parse(body); } catch (Exception ignored) { }
            this.json = Json.obj(parsed);
        }
    }

    public static Object getJson(String url, int timeoutSec, int retries) {
        Exception last = null;
        for (int i = 0; i < retries; i++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "application/json")
                        .GET().build();
                HttpResponse<String> r = CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return Json.parse(r.body());
            } catch (Exception e) {
                last = e;
                try { Thread.sleep((long) (600 * (i + 1))); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
        throw new RuntimeException("请求失败 " + url + ": " + last);
    }

    public static Object getJson(String url) { return getJson(url, 30, 3); }

    public static Result request(String method, String url, String contentType, String body,
                                 Map<String, String> extraHeaders, int timeoutSec) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json");
            if (contentType != null) b.header("Content-Type", contentType);
            if (extraHeaders != null) extraHeaders.forEach(b::header);
            HttpRequest.BodyPublisher pub = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
            b.method(method, pub);
            HttpResponse<String> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Result(r.statusCode(), r.body());
        } catch (IOException e) {
            return new Result(0, "{\"error\":\"network_error\",\"error_description\":\"" + e.getMessage() + "\"}");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(0, "{\"error\":\"interrupted\"}");
        }
    }

    public static Result postJson(String url, Object payload, Map<String, String> headers) {
        return request("POST", url, "application/json", Json.stringify(payload), headers, 30);
    }

    public static Result postJson(String url, Object payload) { return postJson(url, payload, null); }

    public static Result getJsonAuth(String url, String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        return request("GET", url, null, null, h, 30);
    }

    public static Result postForm(String url, Map<String, String> data) {
        StringBuilder body = new StringBuilder();
        try {
            for (Map.Entry<String, String> e : data.entrySet()) {
                if (body.length() > 0) body.append('&');
                body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(Json.str(e.getValue()), StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
        return request("POST", url, "application/x-www-form-urlencoded", body.toString(), null, 30);
    }

    public static String sha1Of(Path path) throws IOException {
        MessageDigest md;
        try { md = MessageDigest.getInstance("SHA-1"); }
        catch (Exception e) { throw new IOException(e); }
        byte[] buf = new byte[1 << 20];
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    /** 下载到 dest；已存在且大小/校验一致则跳过；返回 "skip" 或 "ok"。 */
    public static String download(String url, Path dest, String sha1, Long size,
                                  LongConsumer progress, int retries) throws IOException {
        if (Files.isRegularFile(dest)) {
            long actual = Files.size(dest);
            if (size == null || actual == size) {
                if (progress != null && size != null) progress.accept(size);
                return "skip";
            }
        }
        Path parent = dest.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = Paths.get(dest.toString() + ".part");
        Exception last = null;
        for (int i = 0; i < retries; i++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(45))
                        .header("User-Agent", USER_AGENT)
                        .GET().build();
                HttpResponse<InputStream> r = CLIENT.send(req, HttpResponse.BodyHandlers.ofInputStream());
                if (r.statusCode() >= 400) throw new IOException("HTTP " + r.statusCode());
                try (InputStream in = r.body(); java.io.OutputStream out = Files.newOutputStream(tmp)) {
                    byte[] buf = new byte[CHUNK];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        if (progress != null) progress.accept(n);
                    }
                }
                if (sha1 != null && !sha1.isEmpty() && !sha1.equalsIgnoreCase(sha1Of(tmp))) {
                    Files.deleteIfExists(tmp);
                    throw new IOException("SHA1 不匹配: " + dest.getFileName());
                }
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
                return "ok";
            } catch (Exception e) {
                last = e;
                Files.deleteIfExists(tmp);
                try { Thread.sleep((long) (800 * (i + 1))); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
        throw new IOException("下载失败 " + url + ": " + last);
    }

    public static String download(String url, Path dest, String sha1, Long size, LongConsumer progress) throws IOException {
        return download(url, dest, sha1, size, progress, 3);
    }

    /** 并发下载一批任务，聚合进度与错误。 */
    public static final class DownloadBatch {
        private final List<Map<String, Object>> tasks;
        private final int threads;
        private final LongConsumer progress;
        private final Runnable onFile;
        private final List<String> errors = new ArrayList<>();
        private final Object lock = new Object();

        public DownloadBatch(List<Map<String, Object>> tasks, int threads, LongConsumer progress, Runnable onFile) {
            this.tasks = tasks;
            this.threads = Math.max(1, Math.min(32, threads));
            this.progress = progress;
            this.onFile = onFile;
        }

        public List<String> run() {
            if (tasks.isEmpty()) return errors;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (Map<String, Object> t : tasks) {
                    futures.add(pool.submit(() -> {
                        try {
                            String status = download(
                                    Json.str(t.get("url")),
                                    Paths.get(Json.str(t.get("dest"))),
                                    Json.str(t.get("sha1"), null),
                                    t.get("size") == null ? null : Json.num(t.get("size"), 0L),
                                    progress);
                            if ("ok".equals(status) && onFile != null) onFile.run();
                        } catch (Exception e) {
                            synchronized (lock) {
                                errors.add(Paths.get(Json.str(t.get("dest"))).getFileName() + ": " + e.getMessage());
                            }
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    try { f.get(); } catch (Exception ignored) { }
                }
            } finally {
                pool.shutdownNow();
                try { pool.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            }
            return errors;
        }
    }
}
