package com.fongmi.android.tv.setting.script;

import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 本地化引擎：把接口 JSON 及其引用的 spider/sites api/ext/homePage/jar/logo/
 * wallpaper/lives/parses 等文件下载到本地包，改写为相对路径，离线可用。
 * 流程：暂存目录下载 → 复验（清单 md5/大小、config 可解析）→ 原子发布，
 * 失败保留旧包（回滚）；单文件失败保留远程引用并记入清单 missing。
 * 增量更新复用旧包中同 URL 未变化文件（HEAD etag/Last-Modified 或下载比 md5）。
 * 本引擎不做成人内容过滤判定，只负责下载登记，标注由 UI 层处理。
 */
public final class Localizer {

    private Localizer() {
    }

    // ---------- 设置 ----------

    public static class Settings {
        public String path;
        public int threads;
        public int speedKbps;
        public int retries;
    }

    private static final String KEY_PATH = "localize_path";
    private static final String KEY_THREADS = "localize_threads";
    private static final String KEY_SPEED = "localize_speed_kbps";
    private static final String KEY_RETRIES = "localize_retries";

    public static Settings settings() {
        Settings s = new Settings();
        String def = new File(Path.root(), "Download/影视/本地化").getAbsolutePath();
        s.path = Prefers.getString(KEY_PATH, def);
        if (s.path == null || s.path.trim().isEmpty()) s.path = def;
        s.threads = clamp(Prefers.getInt(KEY_THREADS, 4), 1, 16);
        s.speedKbps = Math.max(0, Prefers.getInt(KEY_SPEED, 0));
        s.retries = clamp(Prefers.getInt(KEY_RETRIES, 2), 0, 5);
        return s;
    }

    public static void saveSettings(Settings s) {
        if (s == null) return;
        Settings cur = settings();
        String path = s.path == null || s.path.trim().isEmpty() ? cur.path : s.path.trim();
        Prefers.put(KEY_PATH, path);
        Prefers.put(KEY_THREADS, clamp(s.threads, 1, 16));
        Prefers.put(KEY_SPEED, Math.max(0, s.speedKbps));
        Prefers.put(KEY_RETRIES, clamp(s.retries, 0, 5));
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    // ---------- 队列 ----------

    public enum State {QUEUED, RUNNING, PAUSED, DONE, FAILED}

    public static class Task {
        public String id;
        public String name;
        public String url;
        public boolean proxy;
        public volatile State state;
        public volatile int totalFiles;
        public volatile int doneFiles;
        public volatile long totalBytes;
        public volatile long doneBytes;
        public volatile long speedBps;
        public volatile int reused;
        public volatile int missing;
        public volatile String message;
        public volatile String packageDir;
        public volatile String configFile;
    }

    public interface Listener {
        void onUpdate(Task task);
    }

    public interface Progress {
        void onProgress(int totalFiles, int doneFiles, long totalBytes, long doneBytes, long speedBps, int reused, int missing);
    }

    public static class Result {
        public String packageDir;
        public String configFile;
        public int files;
        public int reused;
        public int missing;
        public long bytes;
    }

    private static final Object LOCK = new Object();
    private static final List<Task> QUEUE = new ArrayList<>();
    private static volatile Listener listener;
    private static volatile boolean paused;
    private static Thread dispatcher;

    public static void setListener(Listener l) {
        listener = l;
    }

    public static Task enqueue(String name, String url, boolean proxy) {
        Task task = new Task();
        task.id = UUID.randomUUID().toString();
        task.name = name == null ? "" : name;
        task.url = url == null ? "" : url.trim();
        task.proxy = proxy;
        task.state = State.QUEUED;
        task.message = "排队中";
        synchronized (LOCK) {
            QUEUE.add(task);
            ensureDispatcherLocked();
            LOCK.notifyAll();
        }
        notifyListener(task);
        return task;
    }

    public static List<Task> tasks() {
        synchronized (LOCK) {
            return new ArrayList<>(QUEUE);
        }
    }

    public static void pauseAll() {
        paused = true;
        for (Task t : tasks()) {
            if (t.state == State.RUNNING) {
                t.state = State.PAUSED;
                t.message = "已暂停";
                notifyListener(t);
            }
        }
    }

    public static void resumeAll() {
        paused = false;
        synchronized (LOCK) {
            LOCK.notifyAll();
        }
        for (Task t : tasks()) {
            if (t.state == State.PAUSED) {
                t.state = State.RUNNING;
                t.message = "下载中";
                notifyListener(t);
            }
        }
    }

    public static boolean isPaused() {
        return paused;
    }

    /** 仅排队中的任务可排序，delta 为在排队序列中移动的步数。 */
    public static void move(String taskId, int delta) {
        if (taskId == null || delta == 0) return;
        synchronized (LOCK) {
            List<Integer> queuedIdx = new ArrayList<>();
            int from = -1;
            for (int i = 0; i < QUEUE.size(); i++) {
                if (QUEUE.get(i).state == State.QUEUED) {
                    if (QUEUE.get(i).id.equals(taskId)) from = queuedIdx.size();
                    queuedIdx.add(i);
                }
            }
            if (from < 0) return;
            int to = clamp(from + delta, 0, queuedIdx.size() - 1);
            if (to == from) return;
            Task task = QUEUE.remove((int) queuedIdx.get(from));
            // 移除后目标位置按排队序列重新计算
            List<Integer> after = new ArrayList<>();
            for (int i = 0; i < QUEUE.size(); i++) {
                if (QUEUE.get(i).state == State.QUEUED) after.add(i);
            }
            int insertAt;
            if (to >= after.size()) insertAt = QUEUE.size();
            else insertAt = after.get(to) + (to > from ? 1 : 0);
            QUEUE.add(Math.min(insertAt, QUEUE.size()), task);
        }
        for (Task t : tasks()) notifyListener(t);
    }

    /** 排队/完成/失败的任务可移除，运行中（含暂停等待）的不可移除。 */
    public static void remove(String taskId) {
        if (taskId == null) return;
        synchronized (LOCK) {
            QUEUE.removeIf(t -> t.id.equals(taskId)
                    && (t.state == State.QUEUED || t.state == State.DONE || t.state == State.FAILED));
        }
    }

    private static void ensureDispatcherLocked() {
        if (dispatcher != null && dispatcher.isAlive()) return;
        dispatcher = new Thread(Localizer::dispatchLoop, "localizer-dispatcher");
        dispatcher.setDaemon(true);
        dispatcher.start();
    }

    private static void dispatchLoop() {
        while (true) {
            Task next = null;
            synchronized (LOCK) {
                while (next == null) {
                    if (!paused) {
                        for (Task t : QUEUE) {
                            if (t.state == State.QUEUED) {
                                next = t;
                                break;
                            }
                        }
                    }
                    if (next == null) {
                        try {
                            LOCK.wait(1000);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                }
                next.state = State.RUNNING;
                next.message = "下载中";
            }
            notifyListener(next);
            runTask(next);
        }
    }

    private static void runTask(Task task) {
        try {
            Result r = localize(task.name, task.url, task.proxy, (total, done, totalBytes, doneBytes, speed, reused, missing) -> {
                task.totalFiles = total;
                task.doneFiles = done;
                task.totalBytes = totalBytes;
                task.doneBytes = doneBytes;
                task.speedBps = speed;
                task.reused = reused;
                task.missing = missing;
                notifyListener(task);
            });
            task.packageDir = r.packageDir;
            task.configFile = r.configFile;
            task.reused = r.reused;
            task.missing = r.missing;
            task.doneFiles = task.totalFiles;
            task.speedBps = 0;
            task.state = State.DONE;
            task.message = r.missing > 0 ? "完成，" + r.missing + " 个文件保留远程引用" : "完成";
        } catch (Throwable e) {
            task.state = State.FAILED;
            task.speedBps = 0;
            task.message = e.getMessage() == null ? "本地化失败" : e.getMessage();
        }
        notifyListener(task);
    }

    private static void notifyListener(Task task) {
        Listener l = listener;
        if (l == null) return;
        try {
            l.onUpdate(task);
        } catch (Throwable ignored) {
        }
    }

    /** 暂停等待：全局暂停时阻塞下载循环，线程中断可退出。 */
    private static void awaitResumed() throws InterruptedException {
        while (paused) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("已取消");
            Thread.sleep(200);
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("已取消");
    }

    // ---------- 常量 ----------

    private static final long MAX_FILE_BYTES = 16L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 256L * 1024 * 1024;
    private static final int MAX_FILES = 2000;
    private static final String MANIFEST_NAME = ".localize_manifest.json";
    private static final String CONFIG_NAME = "config.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final Set<String> REF_KEYS = new HashSet<>();
    private static final Set<String> FILE_EXTS = new HashSet<>();

    static {
        Collections.addAll(REF_KEYS, "spider", "api", "ext", "homePage", "jar", "logo", "wallpaper", "url");
        Collections.addAll(FILE_EXTS, "jar", "py", "js", "json", "html", "htm", "txt", "m3u", "xml",
                "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "ico", "zip", "dex", "so", "css");
    }

    // ---------- 内部模型 ----------

    /** 一个待下载文件（按 URL 去重）。 */
    private static class Item {
        String url;
        String relPath;          // 包内相对路径 files/<host>/<path>
        String kind;             // jar/py/js/json/html/image/other
        String expectedMd5;      // spider/jar 的 ;md5; 后缀，可为 null
        volatile boolean done;
        volatile boolean success;
        volatile boolean reused;
        volatile boolean scanned;
        volatile long size;
        volatile String md5;
        volatile String etag;
        volatile String lastModified;
        volatile String error;
        JsonObject jsonDoc;      // 下载到的 JSON 文档（引用改写后回写）
        boolean jsonDirty;
    }

    /** 一处引用（改写点）。 */
    private static class Ref {
        Item item;
        String original;         // 原始引用值（识别已本地化的 ./files/...）
        boolean md5Suffix;       // 原值带 ;md5; 后缀，改写时保留格式
        Consumer<String> setter; // 成功时写入新相对路径；失败不调用，保留远程
    }

    private static class OldEntry {
        String url;
        String path;
        long size;
        String md5;
        String etag;
        String lastModified;
    }

    private static class Engine {
        final Settings settings;
        final boolean proxy;
        final Progress progress;
        final File packageDir;
        final File stagingDir;
        final Map<String, Item> items = new ConcurrentHashMap<>();
        final List<Ref> refs = Collections.synchronizedList(new ArrayList<>());
        final List<Runnable> postActions = Collections.synchronizedList(new ArrayList<>());
        final Map<String, OldEntry> oldByUrl = new HashMap<>();
        final Map<String, OldEntry> oldByPath = new HashMap<>();
        final AtomicLong totalBytes = new AtomicLong();
        final AtomicLong doneBytes = new AtomicLong();
        final AtomicInteger doneFiles = new AtomicInteger();
        final AtomicInteger reusedCount = new AtomicInteger();
        final AtomicInteger missingCount = new AtomicInteger();
        final AtomicLong lastReport = new AtomicLong();
        final AtomicLong lastReportBytes = new AtomicLong();
        final AtomicLong lastReportTime = new AtomicLong(System.currentTimeMillis());
        volatile long speedBps;
        boolean capped;          // 达到文件数/总量上限后不再收集

        Engine(Settings settings, boolean proxy, Progress progress, File packageDir, File stagingDir) {
            this.settings = settings;
            this.proxy = proxy;
            this.progress = progress;
            this.packageDir = packageDir;
            this.stagingDir = stagingDir;
        }

        void report(boolean force) {
            if (progress == null) return;
            long now = System.currentTimeMillis();
            if (!force && now - lastReport.get() < 200) return;
            lastReport.set(now);
            long bytes = doneBytes.get();
            long dt = now - lastReportTime.get();
            if (dt >= 500) {
                speedBps = Math.max(0, (bytes - lastReportBytes.get()) * 1000 / dt);
                lastReportBytes.set(bytes);
                lastReportTime.set(now);
            }
            try {
                progress.onProgress(items.size(), doneFiles.get(), Math.max(totalBytes.get(), bytes),
                        bytes, speedBps, reusedCount.get(), missingCount.get());
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------- 主入口：本地化 ----------

    public static Result localize(String name, String url, boolean proxy, Progress progress) throws Exception {
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
            throw new IllegalArgumentException("接口地址必须是 http/https 链接");
        }
        Settings settings = settings();
        File baseDir = new File(settings.path);
        if (!baseDir.exists() && !baseDir.mkdirs()) throw new IOException("无法创建本地化目录：" + settings.path);
        String safeName = safeName(name, url);
        File packageDir = new File(baseDir, safeName);
        String stamp = String.valueOf(System.currentTimeMillis());
        File stagingDir = new File(baseDir, safeName + ".staging-" + stamp);
        File backupDir = new File(baseDir, safeName + ".old-" + stamp);
        deleteRecursively(stagingDir);
        if (!stagingDir.mkdirs()) throw new IOException("无法创建暂存目录");

        Engine engine = new Engine(settings, proxy, progress, packageDir, stagingDir);
        loadOldManifest(engine);
        try {
            // 1. 下载接口 JSON（容错注释/尾逗号）
            byte[] configBytes = downloadBytes(url, proxy, settings, MAX_FILE_BYTES);
            String configText = stripBom(new String(configBytes, StandardCharsets.UTF_8));
            if (looksLikeHtml(configText)) throw new IOException("接口返回的是网页而非 JSON");
            JsonElement parsed = JsonParser.parseString(cleanJson(configText));
            if (!parsed.isJsonObject()) throw new IOException("接口 JSON 不是对象结构");
            JsonObject config = parsed.getAsJsonObject();

            // 保留原始备份（照 OK：sites_bac / lives_bac）
            if (config.has("sites") && !config.has("sites_bac")) {
                config.add("sites_bac", config.get("sites").deepCopy());
            }
            if (config.has("lives") && !config.has("lives_bac")) {
                config.add("lives_bac", config.get("lives").deepCopy());
            }

            // 2. 递归收集引用（备份字段不收集，避免重复下载同一批文件）
            collectFromObject(engine, config, url, true);
            fixupLocalRefs(engine);
            engine.report(true);

            // 3. 分轮下载：每轮下载后扫描 py/js/json 的相对依赖再补收集
            downloadRounds(engine);

            // 4. 改写引用：成功改相对路径，失败保留远程
            synchronized (engine.refs) {
                for (Ref ref : engine.refs) {
                    if (ref.item.success && ref.setter != null) {
                        String value = "./" + ref.item.relPath;
                        if (ref.md5Suffix) value = value + ";md5;" + ref.item.md5;
                        ref.setter.accept(value);
                    }
                }
            }
            synchronized (engine.postActions) {
                for (Runnable action : engine.postActions) action.run();
            }

            // 5. 回写被改写的 JSON 文件并重算 md5/大小
            for (Item item : engine.items.values()) {
                if (item.success && item.jsonDoc != null && item.jsonDirty) {
                    File file = new File(stagingDir, item.relPath);
                    byte[] bytes = GSON.toJson(item.jsonDoc).getBytes(StandardCharsets.UTF_8);
                    writeFile(file, bytes);
                    item.size = bytes.length;
                    item.md5 = md5Hex(bytes);
                }
            }

            // 6. 写 config 与清单
            writeFile(new File(stagingDir, CONFIG_NAME),
                    GSON.toJson(config).getBytes(StandardCharsets.UTF_8));
            writeManifest(engine, name, url);

            // 7. 复验暂存包
            verifyStaging(engine);

            // 8. 发布：旧包改名备份 → 暂存改名就位 → 删备份；失败回滚
            publish(packageDir, stagingDir, backupDir);

            Result result = new Result();
            result.packageDir = packageDir.getAbsolutePath();
            result.configFile = new File(packageDir, CONFIG_NAME).getAbsolutePath();
            long bytes = 0;
            int files = 0;
            for (Item item : engine.items.values()) {
                if (item.success) {
                    files++;
                    bytes += item.size;
                }
            }
            result.files = files;
            result.reused = engine.reusedCount.get();
            result.missing = engine.missingCount.get();
            result.bytes = bytes;
            engine.report(true);
            return result;
        } catch (Throwable e) {
            deleteRecursively(stagingDir);
            if (e instanceof Exception) throw (Exception) e;
            throw new IOException(e.getMessage(), e);
        }
    }

    private static void publish(File packageDir, File stagingDir, File backupDir) throws IOException {
        boolean hadOld = packageDir.exists();
        if (hadOld && !packageDir.renameTo(backupDir)) {
            throw new IOException("旧包备份失败，已保留原包");
        }
        if (!stagingDir.renameTo(packageDir)) {
            if (hadOld) backupDir.renameTo(packageDir);
            throw new IOException("发布失败，已回滚旧包");
        }
        deleteRecursively(backupDir);
    }

    private static void verifyStaging(Engine engine) throws Exception {
        File configFile = new File(engine.stagingDir, CONFIG_NAME);
        JsonElement parsed = JsonParser.parseString(readText(configFile));
        if (!parsed.isJsonObject()) throw new IOException("复验失败：config.json 结构异常");
        for (Item item : engine.items.values()) {
            if (!item.success) continue;
            File file = new File(engine.stagingDir, item.relPath);
            if (!file.isFile()) throw new IOException("复验失败：文件缺失 " + item.relPath);
            if (file.length() != item.size) throw new IOException("复验失败：大小不符 " + item.relPath);
            if (item.md5 != null && !item.md5.equals(md5File(file))) {
                throw new IOException("复验失败：md5 不符 " + item.relPath);
            }
        }
    }

    private static void writeManifest(Engine engine, String name, String sourceUrl) throws IOException {
        JsonObject manifest = new JsonObject();
        manifest.addProperty("sourceUrl", sourceUrl);
        manifest.addProperty("name", name == null ? "" : name);
        manifest.addProperty("time", System.currentTimeMillis());
        JsonArray files = new JsonArray();
        JsonArray missing = new JsonArray();
        List<Item> sorted = new ArrayList<>(engine.items.values());
        sorted.sort(Comparator.comparing(i -> i.url));
        for (Item item : sorted) {
            if (item.success) {
                JsonObject entry = new JsonObject();
                entry.addProperty("url", item.url);
                entry.addProperty("path", item.relPath);
                entry.addProperty("size", item.size);
                entry.addProperty("md5", item.md5 == null ? "" : item.md5);
                entry.addProperty("etag", item.etag == null ? "" : item.etag);
                entry.addProperty("lastModified", item.lastModified == null ? "" : item.lastModified);
                files.add(entry);
            } else {
                JsonObject entry = new JsonObject();
                entry.addProperty("url", item.url);
                entry.addProperty("error", item.error == null ? "下载失败" : item.error);
                missing.add(entry);
            }
        }
        manifest.add("files", files);
        manifest.add("missing", missing);
        writeFile(new File(engine.stagingDir, MANIFEST_NAME),
                GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
    }

    private static void loadOldManifest(Engine engine) {
        JsonObject manifest = readManifest(engine.packageDir);
        if (manifest == null || !manifest.has("files") || !manifest.get("files").isJsonArray()) return;
        for (JsonElement element : manifest.getAsJsonArray("files")) {
            if (!element.isJsonObject()) continue;
            JsonObject obj = element.getAsJsonObject();
            OldEntry entry = new OldEntry();
            entry.url = getString(obj, "url");
            entry.path = getString(obj, "path");
            entry.size = obj.has("size") ? obj.get("size").getAsLong() : 0;
            entry.md5 = getString(obj, "md5");
            entry.etag = getString(obj, "etag");
            entry.lastModified = getString(obj, "lastModified");
            if (!entry.url.isEmpty()) engine.oldByUrl.put(entry.url, entry);
            if (!entry.path.isEmpty()) engine.oldByPath.put(entry.path, entry);
        }
    }

    // ---------- 引用收集 ----------

    private static void collectFromObject(Engine engine, JsonObject obj, String baseUrl, boolean isConfig) {
        for (Map.Entry<String, JsonElement> entry : new ArrayList<>(obj.entrySet())) {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if (isConfig && (key.equals("sites_bac") || key.equals("lives_bac"))) continue;
            if (value.isJsonObject()) {
                collectFromObject(engine, value.getAsJsonObject(), baseUrl, false);
            } else if (value.isJsonArray()) {
                collectFromArray(engine, value.getAsJsonArray(), baseUrl);
            } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    && REF_KEYS.contains(key)) {
                handleRefValue(engine, key, value.getAsString(), baseUrl,
                        newValue -> obj.addProperty(key, newValue));
            }
        }
    }

    private static void collectFromArray(Engine engine, JsonArray array, String baseUrl) {
        for (int i = 0; i < array.size(); i++) {
            JsonElement value = array.get(i);
            if (value.isJsonObject()) {
                collectFromObject(engine, value.getAsJsonObject(), baseUrl, false);
            } else if (value.isJsonArray()) {
                collectFromArray(engine, value.getAsJsonArray(), baseUrl);
            }
        }
    }

    /**
     * 处理一处字符串引用。只收集 http/https 与相对路径引用；
     * csp_xxx、纯文本 ext、带占位符的模板、流媒体地址不下载。
     */
    private static void handleRefValue(Engine engine, String key, String raw, String baseUrl,
                                       Consumer<String> setter) {
        if (raw == null) return;
        String value = raw.trim();
        if (value.isEmpty()) return;

        // ext 可能是 JSON 字符串（内含 url 等字段）
        if (key.equals("ext") && (value.startsWith("{") || value.startsWith("["))) {
            try {
                JsonElement inner = JsonParser.parseString(cleanJson(value));
                if (inner.isJsonObject()) {
                    JsonObject innerObj = inner.getAsJsonObject();
                    collectFromObject(engine, innerObj, baseUrl, false);
                    engine.postActions.add(() -> setter.accept(innerObj.toString()));
                    return;
                }
                if (inner.isJsonArray()) {
                    collectFromArray(engine, inner.getAsJsonArray(), baseUrl);
                    JsonArray innerArr = inner.getAsJsonArray();
                    engine.postActions.add(() -> setter.accept(innerArr.toString()));
                    return;
                }
            } catch (Throwable ignored) {
                return; // 不是合法 JSON 的 ext 按纯文本处理，不下载
            }
            return;
        }

        // spider/jar 的 ;md5; 后缀
        String refPart = value;
        String expectedMd5 = null;
        boolean md5Suffix = false;
        int semi = value.indexOf(';');
        if (semi > 0 && (key.equals("spider") || key.equals("jar"))) {
            String[] parts = value.split(";");
            refPart = parts[0].trim();
            for (int i = 1; i + 1 < parts.length; i++) {
                if (parts[i].trim().equalsIgnoreCase("md5")) {
                    expectedMd5 = parts[i + 1].trim().toLowerCase(Locale.ROOT);
                    md5Suffix = true;
                }
            }
        }

        if (!isCollectable(key, refPart)) return;
        String resolved = resolveUrl(baseUrl, refPart);
        if (resolved == null) return;
        Item item = itemFor(engine, resolved, expectedMd5);
        if (item == null) return;
        Ref ref = new Ref();
        ref.item = item;
        ref.original = refPart;
        ref.md5Suffix = md5Suffix;
        ref.setter = setter;
        engine.refs.add(ref);
    }

    private static boolean isCollectable(String key, String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("csp_") || lower.startsWith("data:") || lower.startsWith("file:")
                || lower.startsWith("clouddrive") || lower.startsWith("push://")
                || lower.startsWith("magnet:") || lower.startsWith("rtmp")) return false;
        if (value.contains("{") || value.contains("}") || value.contains(" ")
                || value.contains("$$$") || value.contains("\n")) return false;
        // 流媒体/视频直链不是本地化对象
        String path = pathOf(value);
        if (path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".mkv")
                || path.endsWith(".ts") || path.endsWith(".flv") || path.endsWith(".mp3")) return false;

        boolean http = lower.startsWith("http://") || lower.startsWith("https://");
        boolean relative = value.startsWith("./") || value.startsWith("../") || value.startsWith("/")
                || (!value.contains("://") && hasFileExt(path));
        if (!http && !relative) return false;

        switch (key) {
            case "spider":
            case "jar":
            case "homePage":
            case "logo":
            case "wallpaper":
                return true;
            case "api":
                // 只收脚本/文件型 api，采集站接口地址（.../provide/vod/）不下载
                return hasFileExt(path) && (path.endsWith(".py") || path.endsWith(".js")
                        || path.endsWith(".json") || path.endsWith(".jar") || path.endsWith(".txt")
                        || path.endsWith(".html") || path.endsWith(".htm"));
            case "ext":
                return hasFileExt(path);
            case "url":
            default:
                // lives/parses 的 url：只收文件型引用，解析服务入口（?url= 占位）不下载
                return hasFileExt(path) && !value.contains("url=");
        }
    }

    private static String pathOf(String value) {
        String path = value;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int h = path.indexOf('#');
        if (h >= 0) path = path.substring(0, h);
        return path.toLowerCase(Locale.ROOT);
    }

    private static boolean hasFileExt(String path) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) return false;
        return FILE_EXTS.contains(path.substring(dot + 1));
    }

    private static String resolveUrl(String baseUrl, String ref) {
        try {
            URL resolved = new URL(new URL(baseUrl), ref);
            String protocol = resolved.getProtocol();
            if (!protocol.equals("http") && !protocol.equals("https")) return null;
            return resolved.toString();
        } catch (Throwable e) {
            return null;
        }
    }

    private static Item itemFor(Engine engine, String url, String expectedMd5) {
        Item existing = engine.items.get(url);
        if (existing != null) {
            if (existing.expectedMd5 == null && expectedMd5 != null) existing.expectedMd5 = expectedMd5;
            return existing;
        }
        if (engine.items.size() >= MAX_FILES) {
            engine.capped = true;
            return null;
        }
        Item item = new Item();
        item.url = url;
        item.relPath = localRelPath(url);
        item.kind = kindOf(url);
        item.expectedMd5 = expectedMd5;
        Item raced = engine.items.putIfAbsent(url, item);
        return raced == null ? item : raced;
    }

    /** 包内路径保留 host 与 URL 目录结构，py/js 相对依赖可直接工作。 */
    private static String localRelPath(String url) {
        try {
            URL parsed = new URL(url);
            StringBuilder sb = new StringBuilder("files/");
            sb.append(sanitizeSegment(parsed.getHost()));
            if (parsed.getPort() > 0) sb.append('_').append(parsed.getPort());
            String path = parsed.getPath() == null ? "" : parsed.getPath();
            String[] segments = path.split("/");
            List<String> clean = new ArrayList<>();
            for (String segment : segments) {
                if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) continue;
                clean.add(sanitizeSegment(decodeSegment(segment)));
            }
            if (clean.isEmpty()) clean.add("index");
            for (int i = 0; i < clean.size(); i++) {
                sb.append('/');
                String segment = clean.get(i);
                if (i == clean.size() - 1) {
                    if (!segment.contains(".")) segment = segment + ".bin";
                    if (parsed.getQuery() != null && !parsed.getQuery().isEmpty()) {
                        int dot = segment.lastIndexOf('.');
                        String hash = md5Hex(url.getBytes(StandardCharsets.UTF_8)).substring(0, 8);
                        segment = segment.substring(0, dot) + "-" + hash + segment.substring(dot);
                    }
                }
                sb.append(segment);
            }
            return sb.toString();
        } catch (Throwable e) {
            return "files/" + md5Hex(url.getBytes(StandardCharsets.UTF_8)) + ".bin";
        }
    }

    private static String decodeSegment(String segment) {
        try {
            return java.net.URLDecoder.decode(segment, "UTF-8");
        } catch (Throwable e) {
            return segment;
        }
    }

    private static String sanitizeSegment(String segment) {
        String cleaned = segment.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) return "_";
        if (cleaned.length() > 100) cleaned = cleaned.substring(0, 100);
        return cleaned;
    }

    private static String kindOf(String url) {
        String path = pathOf(url);
        if (path.endsWith(".jar")) return "jar";
        if (path.endsWith(".py")) return "py";
        if (path.endsWith(".js")) return "js";
        if (path.endsWith(".json")) return "json";
        if (path.endsWith(".html") || path.endsWith(".htm")) return "html";
        if (path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg")
                || path.endsWith(".gif") || path.endsWith(".webp") || path.endsWith(".bmp")
                || path.endsWith(".svg") || path.endsWith(".ico")) return "image";
        return "other";
    }

    // ---------- 下载 ----------

    private static void downloadRounds(Engine engine) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(engine.settings.threads);
        try {
            while (true) {
                List<Item> pending = new ArrayList<>();
                for (Item item : engine.items.values()) {
                    if (!item.done) pending.add(item);
                }
                if (pending.isEmpty()) break;
                List<Future<?>> futures = new ArrayList<>();
                for (Item item : pending) {
                    futures.add(pool.submit((Callable<Void>) () -> {
                        downloadItem(engine, item);
                        return null;
                    }));
                }
                for (Future<?> future : futures) future.get();
                // 扫描本轮成功文件的相对依赖（py import / js require / json 引用）
                boolean added = false;
                for (Item item : pending) {
                    if (item.success && !item.scanned) {
                        item.scanned = true;
                        int before = engine.items.size();
                        scanDependencies(engine, item);
                        if (engine.items.size() > before) added = true;
                    }
                }
                engine.report(true);
                if (!added) {
                    boolean anyPending = false;
                    for (Item item : engine.items.values()) if (!item.done) anyPending = true;
                    if (!anyPending) break;
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static final Pattern PY_REL_IMPORT =
            Pattern.compile("(?m)^[ \\t]*from[ \\t]+(\\.+)([\\w.]*)[ \\t]+import[ \\t]+(.+)$");
    private static final Pattern JS_REQUIRE =
            Pattern.compile("(?:require|import)\\s*\\(\\s*['\"](\\.{1,2}/[^'\"]+)['\"]\\s*\\)"
                    + "|from\\s+['\"](\\.{1,2}/[^'\"]+)['\"]"
                    + "|import\\s+['\"](\\.{1,2}/[^'\"]+)['\"]");

    private static void scanDependencies(Engine engine, Item item) {
        try {
            File file = new File(engine.stagingDir, item.relPath);
            if (!file.isFile() || file.length() > 4L * 1024 * 1024) return;
            if (item.kind.equals("py")) {
                String text = readText(file);
                Matcher matcher = PY_REL_IMPORT.matcher(text);
                while (matcher.find()) {
                    int level = matcher.group(1).length();
                    String module = matcher.group(2);
                    String names = matcher.group(3);
                    if (module != null && !module.isEmpty()) {
                        addDependency(engine, item, level, module.replace('.', '/') + ".py");
                    } else if (names != null) {
                        for (String name : names.replaceAll("[()\\\\]", " ").split(",")) {
                            String trimmed = name.trim().split("\\s+")[0];
                            if (trimmed.matches("[A-Za-z_]\\w*")) {
                                addDependency(engine, item, level, trimmed + ".py");
                            }
                        }
                    }
                }
            } else if (item.kind.equals("js")) {
                String text = readText(file);
                Matcher matcher = JS_REQUIRE.matcher(text);
                while (matcher.find()) {
                    String dep = matcher.group(1) != null ? matcher.group(1)
                            : matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
                    if (dep == null) continue;
                    if (!hasFileExt(pathOf(dep))) dep = dep + ".js";
                    String resolved = resolveUrl(item.url, dep);
                    if (resolved != null) itemFor(engine, resolved, null);
                }
            } else if (item.kind.equals("json")) {
                String text = stripBom(readText(file));
                if (looksLikeHtml(text)) return;
                JsonElement parsed = JsonParser.parseString(cleanJson(text));
                if (parsed.isJsonObject()) {
                    item.jsonDoc = parsed.getAsJsonObject();
                    int refsBefore = engine.refs.size();
                    collectFromJsonDoc(engine, item);
                    item.jsonDirty = engine.refs.size() > refsBefore;
                } else if (parsed.isJsonArray()) {
                    collectFromArray(engine, parsed.getAsJsonArray(), item.url);
                }
            }
        } catch (Throwable ignored) {
            // 依赖扫描失败不影响主文件，缺失依赖在运行时由远程/报错兜底
        }
    }

    /**
     * 扫描下载到的 JSON：引用按该文件 URL 解析；已改写的 ./files/... 引用
     * （增量复用的旧文件）按旧清单映射回原 URL，保证依赖一并进入新包。
     */
    private static void collectFromJsonDoc(Engine engine, Item item) {
        collectFromObject(engine, item.jsonDoc, item.url, false);
        fixupLocalRefs(engine);
    }

    /**
     * 已本地化的 ./files/... 引用（增量复用的旧 JSON / 重新本地化已本地包的
     * config）按旧清单映射回原 URL，保证依赖一并进入新包；清单里没有的
     * 这类引用直接丢弃，不去远程 host 下猜路径。
     */
    private static void fixupLocalRefs(Engine engine) {
        synchronized (engine.refs) {
            List<Ref> bogus = new ArrayList<>();
            for (Ref ref : engine.refs) {
                if (ref.original == null) continue;
                String original = ref.original.trim();
                String rel = null;
                if (original.startsWith("./files/")) rel = original.substring(2);
                else if (original.startsWith("files/")) rel = original;
                if (rel == null) continue;
                OldEntry old = engine.oldByPath.get(rel);
                if (old == null) {
                    bogus.add(ref);
                } else if (!ref.item.url.equals(old.url)) {
                    Item real = itemFor(engine, old.url, null);
                    if (real != null) ref.item = real;
                    else bogus.add(ref);
                }
            }
            for (Ref ref : bogus) {
                engine.refs.remove(ref);
                if (!ref.item.done && !ref.item.url.equals(
                        engine.oldByUrl.containsKey(ref.item.url) ? ref.item.url : null)) {
                    boolean stillUsed = false;
                    for (Ref other : engine.refs) if (other.item == ref.item) stillUsed = true;
                    if (!stillUsed) engine.items.remove(ref.item.url);
                }
            }
        }
    }

    private static void addDependency(Engine engine, Item from, int level, String relativePath) {
        StringBuilder prefix = new StringBuilder();
        for (int i = 1; i < level; i++) prefix.append("../");
        if (level == 1) prefix.append("./");
        String resolved = resolveUrl(from.url, prefix + relativePath);
        if (resolved != null) itemFor(engine, resolved, null);
    }

    private static void downloadItem(Engine engine, Item item) {
        try {
            awaitResumed();
            File target = new File(engine.stagingDir, item.relPath);
            // 增量复用：旧包同 URL 文件完好且 HEAD 证明未变化
            OldEntry old = engine.oldByUrl.get(item.url);
            if (old != null && tryReuse(engine, item, old, target)) {
                finishItem(engine, item, true);
                return;
            }
            Exception lastError = null;
            int attempts = engine.settings.retries + 1;
            for (int attempt = 0; attempt < attempts; attempt++) {
                try {
                    awaitResumed();
                    downloadToFile(engine, item, target);
                    // 下载后与旧包比 md5，未变化计复用
                    if (old != null && item.md5 != null && item.md5.equals(old.md5)) {
                        item.reused = true;
                        engine.reusedCount.incrementAndGet();
                    }
                    finishItem(engine, item, true);
                    return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw e;
                } catch (Exception e) {
                    lastError = e;
                    if (attempt + 1 < attempts) Thread.sleep(Math.min(8000, 1000L << attempt));
                }
            }
            item.error = lastError == null ? "下载失败" : String.valueOf(lastError.getMessage());
            finishItem(engine, item, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            item.error = "已取消";
            finishItem(engine, item, false);
        } catch (Throwable e) {
            item.error = String.valueOf(e.getMessage());
            finishItem(engine, item, false);
        }
    }

    private static void finishItem(Engine engine, Item item, boolean success) {
        item.success = success;
        item.done = true;
        engine.doneFiles.incrementAndGet();
        if (!success) engine.missingCount.incrementAndGet();
        engine.report(false);
    }

    private static boolean tryReuse(Engine engine, Item item, OldEntry old, File target) {
        try {
            File oldFile = new File(engine.packageDir, old.path);
            if (!oldFile.isFile() || oldFile.length() != old.size) return false;
            if (old.md5 != null && !old.md5.isEmpty() && !old.md5.equals(md5File(oldFile))) return false;
            if (item.expectedMd5 != null && !item.expectedMd5.equals(old.md5)) return false;
            // HEAD 校验 etag / Last-Modified+大小，未变化才复用
            String[] head = headInfo(item.url, engine.proxy);
            if (head == null) return false;
            String etag = head[0];
            String lastModified = head[1];
            long length = -1;
            try {
                length = Long.parseLong(head[2]);
            } catch (Throwable ignored) {
            }
            boolean unchanged = false;
            if (etag != null && old.etag != null && !old.etag.isEmpty() && etag.equals(old.etag)) {
                unchanged = true;
            } else if (lastModified != null && old.lastModified != null && !old.lastModified.isEmpty()
                    && lastModified.equals(old.lastModified) && length == old.size) {
                unchanged = true;
            }
            if (!unchanged) return false;
            ensureParent(target);
            copyFile(oldFile, target);
            item.size = old.size;
            item.md5 = old.md5;
            item.etag = etag;
            item.lastModified = lastModified;
            item.reused = true;
            engine.reusedCount.incrementAndGet();
            engine.doneBytes.addAndGet(item.size);
            engine.totalBytes.addAndGet(item.size);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 返回 {etag, lastModified, contentLength}，HEAD 不可用返回 null。 */
    private static String[] headInfo(String url, boolean proxy) {
        try {
            Request request = new Request.Builder().url(url).head()
                    .header("User-Agent", "Mozilla/5.0").build();
            try (Response response = client(proxy).newCall(request).execute()) {
                if (!response.isSuccessful()) return null;
                return new String[]{response.header("ETag"), response.header("Last-Modified"),
                        String.valueOf(response.body() == null ? -1 : response.body().contentLength())};
            }
        } catch (Throwable e) {
            return null;
        }
    }

    private static void downloadToFile(Engine engine, Item item, File target) throws Exception {
        Request request = new Request.Builder().url(item.url)
                .header("User-Agent", "Mozilla/5.0").build();
        try (Response response = client(engine.proxy).newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IOException("响应为空");
            long length = body.contentLength();
            if (length > MAX_FILE_BYTES) throw new IOException("文件超过 16MB 上限");
            String contentType = body.contentType() == null ? "" : body.contentType().toString();
            ensureParent(target);
            File temp = new File(target.getParentFile(), target.getName() + ".part");
            MessageDigest digest = MessageDigest.getInstance("MD5");
            long total = 0;
            byte[] head = new byte[512];
            int headLength = 0;
            try (InputStream input = body.byteStream(); OutputStream output = new FileOutputStream(temp)) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    awaitResumed();
                    RateLimiter.acquire(engine.settings.speedKbps, read);
                    total += read;
                    if (total > MAX_FILE_BYTES) throw new IOException("文件超过 16MB 上限");
                    if (engine.doneBytes.get() + total > MAX_TOTAL_BYTES) {
                        throw new IOException("本地化总大小超过 256MB 上限");
                    }
                    if (headLength < head.length) {
                        int copy = Math.min(read, head.length - headLength);
                        System.arraycopy(buffer, 0, head, headLength, copy);
                        headLength += copy;
                    }
                    digest.update(buffer, 0, read);
                    output.write(buffer, 0, read);
                    engine.doneBytes.addAndGet(read);
                    engine.report(false);
                }
            } catch (Exception e) {
                engine.doneBytes.addAndGet(-total);
                deleteRecursively(temp);
                throw e;
            }
            if (total == 0) {
                deleteRecursively(temp);
                throw new IOException("文件为空");
            }
            // 疑似 HTML 错误页拦截：期望 jar/py/js/json 却返回网页
            String headText = new String(head, 0, headLength, StandardCharsets.UTF_8);
            boolean expectCode = item.kind.equals("jar") || item.kind.equals("py")
                    || item.kind.equals("js") || item.kind.equals("json");
            if (expectCode && (looksLikeHtml(headText) || contentType.contains("text/html"))) {
                engine.doneBytes.addAndGet(-total);
                deleteRecursively(temp);
                throw new IOException("返回的是网页而非 " + item.kind + " 文件");
            }
            if (item.kind.equals("jar") && !(headLength >= 2 && head[0] == 'P' && head[1] == 'K')) {
                engine.doneBytes.addAndGet(-total);
                deleteRecursively(temp);
                throw new IOException("jar 文件头不合法");
            }
            String md5 = toHex(digest.digest());
            if (item.expectedMd5 != null && !item.expectedMd5.equals(md5)) {
                engine.doneBytes.addAndGet(-total);
                deleteRecursively(temp);
                throw new IOException("spider md5 校验不符");
            }
            deleteRecursively(target);
            if (!temp.renameTo(target)) {
                copyFile(temp, target);
                deleteRecursively(temp);
            }
            item.size = total;
            item.md5 = md5;
            item.etag = response.header("ETag");
            item.lastModified = response.header("Last-Modified");
            engine.totalBytes.addAndGet(total);
        }
    }

    /** 整文件下载（接口 JSON / 体检补全用），带重试、限速、暂停。 */
    private static byte[] downloadBytes(String url, boolean proxy, Settings settings, long maxBytes)
            throws Exception {
        Exception lastError = null;
        int attempts = settings.retries + 1;
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                awaitResumed();
                Request request = new Request.Builder().url(url)
                        .header("User-Agent", "Mozilla/5.0").build();
                try (Response response = client(proxy).newCall(request).execute()) {
                    if (!response.isSuccessful()) throw new IOException("下载失败，HTTP " + response.code());
                    ResponseBody body = response.body();
                    if (body == null) throw new IOException("下载失败，响应为空");
                    if (body.contentLength() > maxBytes) throw new IOException("文件过大，已取消下载");
                    try (InputStream input = body.byteStream();
                         ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                        byte[] buffer = new byte[16 * 1024];
                        long total = 0;
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            awaitResumed();
                            RateLimiter.acquire(settings.speedKbps, read);
                            total += read;
                            if (total > maxBytes) throw new IOException("文件过大，已取消下载");
                            output.write(buffer, 0, read);
                        }
                        if (total == 0) throw new IOException("下载失败，文件为空");
                        return output.toByteArray();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                lastError = e;
                if (attempt + 1 < attempts) Thread.sleep(Math.min(8000, 1000L << attempt));
            }
        }
        throw lastError == null ? new IOException("下载失败") : lastError;
    }

    private static OkHttpClient client(boolean proxy) {
        return proxy ? OkHttp.client() : OkHttp.client().newBuilder().proxy(Proxy.NO_PROXY).build();
    }

    /** 全局限速令牌桶（近似）：speedKbps=0 不限速。 */
    private static final class RateLimiter {
        private static double tokens;
        private static long lastRefill = System.currentTimeMillis();

        static synchronized void acquire(int speedKbps, int bytes) throws InterruptedException {
            if (speedKbps <= 0) return;
            double rate = speedKbps * 1024.0;
            while (true) {
                long now = System.currentTimeMillis();
                tokens = Math.min(rate, tokens + (now - lastRefill) * rate / 1000.0);
                lastRefill = now;
                if (tokens >= bytes) {
                    tokens -= bytes;
                    return;
                }
                long waitMs = (long) Math.ceil((bytes - tokens) * 1000.0 / rate);
                // synchronized 内等待会阻塞其它线程取令牌，限速场景下可接受（近似）
                RateLimiter.class.wait(Math.max(10, Math.min(waitMs, 500)));
            }
        }
    }

    // ---------- 体检补全 ----------

    public static boolean hasManifest(File packageDir) {
        return packageDir != null && new File(packageDir, MANIFEST_NAME).isFile();
    }

    public static String manifestSourceUrl(File packageDir) {
        JsonObject manifest = readManifest(packageDir);
        if (manifest == null) return "";
        return getString(manifest, "sourceUrl");
    }

    private static JsonObject readManifest(File packageDir) {
        if (packageDir == null) return null;
        File file = new File(packageDir, MANIFEST_NAME);
        if (!file.isFile()) return null;
        try {
            JsonElement parsed = JsonParser.parseString(cleanJson(readText(file)));
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 体检：按清单查缺失/大小/md5 不符并重新下载补全，同时重试 missing 项
     * （补上后改写 config 中对应远程引用为相对路径）。返回修复数，无清单抛异常。
     */
    public static int checkAndRepair(File packageDir, boolean proxy, Progress progress) throws Exception {
        JsonObject manifest = readManifest(packageDir);
        if (manifest == null) throw new IllegalStateException("该目录没有本地化清单，无法体检");
        Settings settings = settings();
        JsonArray files = manifest.has("files") && manifest.get("files").isJsonArray()
                ? manifest.getAsJsonArray("files") : new JsonArray();
        JsonArray missing = manifest.has("missing") && manifest.get("missing").isJsonArray()
                ? manifest.getAsJsonArray("missing") : new JsonArray();

        // 找出需要修复的清单项
        List<JsonObject> broken = new ArrayList<>();
        for (JsonElement element : files) {
            if (!element.isJsonObject()) continue;
            JsonObject entry = element.getAsJsonObject();
            File file = new File(packageDir, getString(entry, "path"));
            long size = entry.has("size") ? entry.get("size").getAsLong() : -1;
            String md5 = getString(entry, "md5");
            boolean ok = file.isFile() && file.length() == size
                    && (md5.isEmpty() || md5.equals(md5File(file)));
            if (!ok) broken.add(entry);
        }
        int total = broken.size() + missing.size();
        int done = 0;
        int repaired = 0;
        long doneBytes = 0;
        long start = System.currentTimeMillis();
        if (progress != null) progress.onProgress(total, 0, 0, 0, 0, 0, 0);

        for (JsonObject entry : broken) {
            awaitResumed();
            String url = getString(entry, "url");
            String path = getString(entry, "path");
            try {
                byte[] bytes = downloadBytes(url, proxy, settings, MAX_FILE_BYTES);
                rejectHtmlIfExpected(url, bytes);
                File target = new File(packageDir, path);
                writeFileAtomic(target, bytes);
                entry.addProperty("size", bytes.length);
                entry.addProperty("md5", md5Hex(bytes));
                repaired++;
                doneBytes += bytes.length;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Throwable ignored) {
                // 单个补全失败保留原状，计入 missing 汇报
            }
            done++;
            reportRepair(progress, total, done, doneBytes, start, repaired, total - repaired);
        }

        // 重试 missing：补上后登记进 files 并改写 config 引用
        List<JsonElement> stillMissing = new ArrayList<>();
        Map<String, String> repairedRefs = new HashMap<>();
        for (JsonElement element : missing) {
            awaitResumed();
            if (!element.isJsonObject()) continue;
            JsonObject entry = element.getAsJsonObject();
            String url = getString(entry, "url");
            try {
                byte[] bytes = downloadBytes(url, proxy, settings, MAX_FILE_BYTES);
                rejectHtmlIfExpected(url, bytes);
                String relPath = localRelPath(url);
                writeFileAtomic(new File(packageDir, relPath), bytes);
                JsonObject fileEntry = new JsonObject();
                fileEntry.addProperty("url", url);
                fileEntry.addProperty("path", relPath);
                fileEntry.addProperty("size", bytes.length);
                fileEntry.addProperty("md5", md5Hex(bytes));
                fileEntry.addProperty("etag", "");
                fileEntry.addProperty("lastModified", "");
                files.add(fileEntry);
                repairedRefs.put(url, "./" + relPath);
                repaired++;
                doneBytes += bytes.length;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Throwable e) {
                stillMissing.add(element);
            }
            done++;
            reportRepair(progress, total, done, doneBytes, start, repaired, total - repaired);
        }
        JsonArray newMissing = new JsonArray();
        for (JsonElement element : stillMissing) newMissing.add(element);
        manifest.add("files", files);
        manifest.add("missing", newMissing);
        writeFileAtomic(new File(packageDir, MANIFEST_NAME),
                GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
        if (!repairedRefs.isEmpty()) rewriteConfigRefs(packageDir, repairedRefs, getString(manifest, "sourceUrl"));
        return repaired;
    }

    private static void reportRepair(Progress progress, int total, int done, long doneBytes,
                                     long start, int repaired, int missing) {
        if (progress == null) return;
        long elapsed = Math.max(1, System.currentTimeMillis() - start);
        try {
            progress.onProgress(total, done, doneBytes, doneBytes,
                    doneBytes * 1000 / elapsed, 0, Math.max(0, missing));
        } catch (Throwable ignored) {
        }
    }

    private static void rejectHtmlIfExpected(String url, byte[] bytes) throws IOException {
        String kind = kindOf(url);
        boolean expectCode = kind.equals("jar") || kind.equals("py")
                || kind.equals("js") || kind.equals("json");
        if (!expectCode) return;
        String head = new String(bytes, 0, Math.min(bytes.length, 512), StandardCharsets.UTF_8);
        if (looksLikeHtml(head)) throw new IOException("返回的是网页而非 " + kind + " 文件");
        if (kind.equals("jar") && !(bytes.length >= 2 && bytes[0] == 'P' && bytes[1] == 'K')) {
            throw new IOException("jar 文件头不合法");
        }
    }

    /** 把 config 中仍指向远程 URL 的引用改写为本地相对路径（体检补全后）。 */
    private static void rewriteConfigRefs(File packageDir, Map<String, String> urlToLocal, String baseUrl) {
        try {
            File configFile = new File(packageDir, CONFIG_NAME);
            if (!configFile.isFile()) return;
            JsonElement parsed = JsonParser.parseString(cleanJson(readText(configFile)));
            if (!parsed.isJsonObject()) return;
            rewriteRefsInObject(parsed.getAsJsonObject(), urlToLocal, baseUrl);
            writeFileAtomic(configFile, GSON.toJson(parsed).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static void rewriteRefsInObject(JsonObject obj, Map<String, String> urlToLocal, String baseUrl) {
        for (Map.Entry<String, JsonElement> entry : new ArrayList<>(obj.entrySet())) {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if (value.isJsonObject()) {
                rewriteRefsInObject(value.getAsJsonObject(), urlToLocal, baseUrl);
            } else if (value.isJsonArray()) {
                for (JsonElement element : value.getAsJsonArray()) {
                    if (element.isJsonObject()) rewriteRefsInObject(element.getAsJsonObject(), urlToLocal, baseUrl);
                }
            } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    && REF_KEYS.contains(key)) {
                String raw = value.getAsString().trim();
                String base = raw;
                String suffix = "";
                int semi = raw.indexOf(';');
                if (semi > 0) {
                    base = raw.substring(0, semi).trim();
                    suffix = raw.substring(semi);
                }
                String local = urlToLocal.get(base);
                if (local == null && baseUrl != null && !baseUrl.isEmpty()) {
                    String resolved = resolveUrl(baseUrl, base);
                    if (resolved != null) local = urlToLocal.get(resolved);
                }
                if (local != null) obj.addProperty(key, local + suffix);
            }
        }
    }

    // ---------- JSON 容错清理 ----------

    /**
     * 去掉 // 与 /* *\/ 注释、尾逗号；字符串内部的 // 等内容不受影响。
     */
    static String cleanJson(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                out.append(c);
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
            } else if (c == '/' && i + 1 < text.length() && text.charAt(i + 1) == '/') {
                while (i < text.length() && text.charAt(i) != '\n') i++;
                if (i < text.length()) out.append('\n');
            } else if (c == '/' && i + 1 < text.length() && text.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < text.length() && !(text.charAt(i) == '*' && text.charAt(i + 1) == '/')) i++;
                i++;
            } else {
                out.append(c);
            }
        }
        // 去尾逗号（同样避开字符串）
        String stripped = out.toString();
        StringBuilder result = new StringBuilder(stripped.length());
        inString = false;
        escaped = false;
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            if (inString) {
                result.append(c);
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') {
                inString = true;
                result.append(c);
            } else if (c == ',') {
                int j = i + 1;
                while (j < stripped.length() && Character.isWhitespace(stripped.charAt(j))) j++;
                if (j < stripped.length() && (stripped.charAt(j) == '}' || stripped.charAt(j) == ']')) {
                    continue; // 丢弃尾逗号
                }
                result.append(c);
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }

    private static boolean looksLikeHtml(String text) {
        if (text == null) return false;
        String trimmed = stripBom(text).trim().toLowerCase(Locale.ROOT);
        return trimmed.startsWith("<!doctype html") || trimmed.startsWith("<html")
                || trimmed.startsWith("<head") || trimmed.startsWith("<body");
    }

    private static String stripBom(String text) {
        return text != null && text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    // ---------- 工具 ----------

    private static String safeName(String name, String url) {
        String candidate = name == null ? "" : name.trim();
        if (candidate.isEmpty()) {
            try {
                URL parsed = new URL(url);
                String path = parsed.getPath() == null ? "" : parsed.getPath();
                int slash = path.lastIndexOf('/');
                String file = slash >= 0 ? path.substring(slash + 1) : path;
                int dot = file.lastIndexOf('.');
                if (dot > 0) file = file.substring(0, dot);
                candidate = file.isEmpty() ? parsed.getHost() : file;
            } catch (Throwable ignored) {
                candidate = "本地化包";
            }
        }
        String cleaned = candidate.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_")
                .replaceAll("^\\.+", "").replaceAll("\\.+$", "").trim();
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) cleaned = "本地化包";
        if (cleaned.length() > 60) cleaned = cleaned.substring(0, 60).trim();
        return cleaned;
    }

    private static String getString(JsonObject obj, String key) {
        try {
            return obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : "";
        } catch (Throwable e) {
            return "";
        }
    }

    private static String readText(File file) throws IOException {
        try (InputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static void ensureParent(File file) {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
    }

    private static void writeFile(File file, byte[] bytes) throws IOException {
        ensureParent(file);
        try (OutputStream output = new FileOutputStream(file)) {
            output.write(bytes);
        }
    }

    private static void writeFileAtomic(File file, byte[] bytes) throws IOException {
        ensureParent(file);
        File temp = new File(file.getParentFile(), file.getName() + ".part");
        writeFile(temp, bytes);
        deleteRecursively(file);
        if (!temp.renameTo(file)) {
            copyFile(temp, file);
            deleteRecursively(temp);
        }
    }

    private static void copyFile(File from, File to) throws IOException {
        ensureParent(to);
        try (InputStream input = new FileInputStream(from);
             OutputStream output = new FileOutputStream(to)) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static String md5Hex(byte[] bytes) {
        try {
            return toHex(MessageDigest.getInstance("MD5").digest(bytes));
        } catch (Throwable e) {
            return "";
        }
    }

    private static String md5File(File file) {
        try (InputStream input = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
            return toHex(digest.digest());
        } catch (Throwable e) {
            return "";
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }
}
