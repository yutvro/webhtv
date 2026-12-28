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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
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
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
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
        public volatile String preferredPackageDir;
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
        return enqueue(name, url, proxy, null);
    }

    /**
     * 入队本地化/更新。preferredPackageDir 为登记层已知的该源包目录（更新时
     * 传），身份以 origin 为准、与显示名/别名无关。同 origin 已有排队/运行
     * 任务时直接返回已有任务，不重复入队更新同一包。
     */
    public static Task enqueue(String name, String url, boolean proxy, String preferredPackageDir) {
        String origin = url == null ? "" : url.trim();
        Task task = new Task();
        task.id = UUID.randomUUID().toString();
        task.name = name == null ? "" : name;
        task.url = origin;
        task.proxy = proxy;
        task.preferredPackageDir = preferredPackageDir;
        task.state = State.QUEUED;
        task.message = "排队中";
        synchronized (LOCK) {
            for (Task existing : QUEUE) {
                if (origin.equals(existing.url) && (existing.state == State.QUEUED
                        || existing.state == State.RUNNING || existing.state == State.PAUSED)) {
                    return existing;
                }
            }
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
            }, task.preferredPackageDir == null ? null : new File(task.preferredPackageDir));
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
        Collections.addAll(REF_KEYS, "spider", "api", "ext", "homePage", "home_page", "webHome", "web_home",
                "jar", "logo", "wallpaper", "url", "playUrl", "click", "epg", "danmaku");
        Collections.addAll(FILE_EXTS, "jar", "py", "js", "json", "html", "htm", "txt", "m3u", "xml",
                "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "ico", "zip", "dex", "so", "css", "gz");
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
        JsonElement jsonDoc;     // 下载到的 JSON 文档（对象或顶层数组，引用改写后回写）
        volatile boolean fallback; // 下载失败回退旧包副本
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
        boolean updateMode;      // 旧包与本次同源（manifest sourceUrl 相同），才启用防降级/回退
        int oldMissingCount = -1; // 旧包 manifest missing 数，-1 表示无旧包
        int oldSiteCount = -1;    // 旧包 config sites 数，-1 表示无旧包/不可读
        int oldLiveCount = -1;    // 旧包 config lives 数
        int oldFileCount = -1;    // 旧包 manifest files 数
        final Map<String, String> notes = new ConcurrentHashMap<>(); // 未收集/未扫描原因 url->error，进 manifest missing

        void addNote(String url, String error) {
            if (url != null && !url.isEmpty()) notes.putIfAbsent(url, error);
        }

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


    // ---------- 包身份与互斥 ----------

    /**
     * 同一包操作互斥锁：本地化更新/体检/导出/回滚/删除/导入共用，
     * 键为包身份（清单 packageId，或 origin 哈希），与目录名/别名无关，
     * 旧目录包与新目录包同源同键。进行中再来直接拒绝（fail-fast），
     * 调用方把文案提示给用户稍后再试，不排队堵线程、不并发损坏包。
     * 同线程可重入（登记层删除时先持锁再调 deletePackage）。
     */
    public static final class PackageLock implements AutoCloseable {
        private final ReentrantLock lock;
        private boolean closed;

        private PackageLock(ReentrantLock lock) {
            this.lock = lock;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                lock.unlock();
            }
        }
    }

    private static final Map<String, ReentrantLock> PACKAGE_LOCKS = new ConcurrentHashMap<>();

    private static PackageLock acquirePackageLock(String key) throws IOException {
        ReentrantLock lock = PACKAGE_LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
        if (!lock.tryLock()) {
            throw new IOException("该本地化包正在更新/体检/导出/回滚/删除中，请稍后再试");
        }
        return new PackageLock(lock);
    }

    /** 按包目录取互斥锁（登记层删除等需要跨登记+删包持锁时用）。 */
    public static PackageLock lockPackage(File packageDir) throws IOException {
        return acquirePackageLock(packageLockKey(packageDir));
    }

    /** 该包是否有操作进行中（UI 禁用按钮用；引擎层仍以锁拒绝为准）。 */
    public static boolean isPackageBusy(File packageDir) {
        if (packageDir == null) return false;
        ReentrantLock lock = PACKAGE_LOCKS.get(packageLockKey(packageDir));
        return lock != null && lock.isLocked() && !lock.isHeldByCurrentThread();
    }

    private static String packageLockKey(File packageDir) {
        if (packageDir == null) return "dir:null";
        JsonObject manifest = readManifest(packageDir);
        if (manifest != null) {
            String pid = getString(manifest, "packageId");
            if (!pid.isEmpty()) return "pkg:" + pid;
            String source = getString(manifest, "sourceUrl");
            if (!source.isEmpty()) return "pkg:" + packageId(source);
        }
        try {
            return "dir:" + packageDir.getCanonicalPath();
        } catch (Throwable e) {
            return "dir:" + packageDir.getAbsolutePath();
        }
    }

    /** 包身份：origin URL 的 SHA-256 前 12 位十六进制，与显示名/别名无关。 */
    static String packageId(String origin) {
        return sha256Hex(origin == null ? "" : origin.trim()).substring(0, 12);
    }

    private static String sha256Hex(String text) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Throwable e) {
            return md5Hex(text.getBytes(StandardCharsets.UTF_8))
                    + md5Hex((":" + text).getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * 解析源的包目录：身份绑 origin，不绑显示名。
     * 1) 登记层给的 preferredDir 清单 origin 相符 → 原地用它（旧目录包
     *    不改名迁移，登记路径/当前配置不断，迁移零丢失）；
     * 2) 本地化目录下扫描清单 origin/packageId 相符的已有包 → 原地续用
     *    （含改别名前建的旧目录包，更新仍命中同一包走防降级）；
     * 3) 都没有 → 新建 <显示名>-<origin 哈希> 目录，同名不同源各占一目录
     *    互不覆盖；该名被其它内容占用时加长哈希后缀，绝不触碰占用者。
     */
    private static File resolvePackageDir(File baseDir, String name, String origin,
                                          String identityId, File preferredDir) throws IOException {
        String trimmedOrigin = origin == null ? "" : origin.trim();
        if (preferredDir != null && hasManifest(preferredDir)
                && ((!trimmedOrigin.isEmpty() && trimmedOrigin.equals(manifestSourceUrl(preferredDir)))
                || identityId.equals(getString(readManifest(preferredDir), "packageId")))) {
            return preferredDir;
        }
        File existing = findPackageByIdentity(baseDir, trimmedOrigin, identityId,
                safeName(name, trimmedOrigin.isEmpty() ? identityId : trimmedOrigin));
        if (existing != null) return existing;
        String base = safeName(name, trimmedOrigin.isEmpty() ? identityId : trimmedOrigin);
        String fullHash = trimmedOrigin.isEmpty() ? identityId : sha256Hex(trimmedOrigin);
        for (int len : new int[]{12, 20, 32, 64}) {
            if (len > fullHash.length()) break;
            String suffix = "-" + fullHash.substring(0, len);
            String head = base.length() + suffix.length() > 64
                    ? base.substring(0, 64 - suffix.length()).trim() : base;
            File candidate = new File(baseDir, head + suffix);
            if (!candidate.exists()) return candidate;
            if (hasManifest(candidate) && ((!trimmedOrigin.isEmpty()
                    && trimmedOrigin.equals(manifestSourceUrl(candidate)))
                    || identityId.equals(getString(readManifest(candidate), "packageId")))) {
                return candidate;
            }
            // 被其它源/用户内容占用：加长后缀换目录，不覆盖、不删除占用者
        }
        throw new IOException("本地化包目录被其它内容占用，已取消以免覆盖其它包");
    }

    /** 扫描本地化目录找身份相符的已有包（排除 .backup/暂存/交换目录）。 */
    private static File findPackageByIdentity(File baseDir, String origin,
                                              String identityId, String plainName) {
        File[] children = baseDir.listFiles();
        if (children == null) return null;
        File best = null;
        int bestScore = -1;
        long bestTime = -1;
        for (File child : children) {
            if (!child.isDirectory()) continue;
            String dirName = child.getName();
            if (dirName.endsWith(".backup") || dirName.contains(".staging-")
                    || dirName.contains(".import-staging-") || dirName.contains(".swap-")) continue;
            JsonObject manifest = readManifest(child);
            if (manifest == null) continue;
            boolean match = (!origin.isEmpty() && origin.equals(getString(manifest, "sourceUrl")))
                    || identityId.equals(getString(manifest, "packageId"));
            if (!match) continue;
            // 优先哈希目录，其次旧纯名目录，再按清单时间取最新（历史孤儿不删）
            int score = dirName.endsWith("-" + identityId) ? 2
                    : dirName.equals(plainName) ? 1 : 0;
            long time = 0;
            try {
                if (manifest.has("time")) time = manifest.get("time").getAsLong();
            } catch (Throwable ignored) {
            }
            if (score > bestScore || (score == bestScore && time > bestTime)) {
                best = child;
                bestScore = score;
                bestTime = time;
            }
        }
        return best;
    }

    private static int configCount(JsonObject config, String key) {
        return config != null && config.has(key) && config.get(key).isJsonArray()
                ? config.getAsJsonArray(key).size() : 0;
    }

    /**
     * 空/明显缩水判定，命中返回拒绝文案（保留旧包），否则 null。
     * 空配置（无站点无直播）一律拒绝发布；同源更新时站点+直播总数或
     * 成功文件数较旧包减少过半（旧包基数足够大时）视为源站删库/半删
     * 拒绝发布。newFiles<0 表示下载前先行判定，只看配置。
     */
    static String shrinkReason(Engine engine, JsonObject config, int newFiles) {
        int newSites = configCount(config, "sites");
        int newLives = configCount(config, "lives");
        if (newSites == 0 && newLives == 0) {
            return engine.updateMode
                    ? "更新已拒绝：源站返回的配置没有站点/直播（疑似删库或返回空配置），"
                    + "为避免空包顶掉完好旧包已保留旧包，未做任何替换。"
                    + "请检查源站状态后重试；如确认源站已清空，可删除本地包后重新本地化。"
                    : "本地化已拒绝：源站返回的配置没有站点/直播（疑似删库或返回空配置），未发布空包。";
        }
        if (!engine.updateMode) return null;
        int oldTotal = Math.max(0, engine.oldSiteCount) + Math.max(0, engine.oldLiveCount);
        int newTotal = newSites + newLives;
        if (engine.oldSiteCount >= 0 && oldTotal >= 4 && newTotal * 2 < oldTotal) {
            return "更新已拒绝：新配置站点/直播从 " + oldTotal + " 个降到 " + newTotal
                    + " 个（减少过半，疑似源站删库/半删），为避免降级已保留旧包，未做任何替换。"
                    + "请检查源站状态后重试；如确认源站确实大幅删减，可删除本地包后重新本地化。";
        }
        if (newFiles >= 0 && engine.oldFileCount >= 10 && newFiles * 2 < engine.oldFileCount) {
            return "更新已拒绝：新包成功文件从 " + engine.oldFileCount + " 个降到 " + newFiles
                    + " 个（减少过半，疑似源站删库/半删），为避免降级已保留旧包，未做任何替换。"
                    + "请检查网络或源站状态后重试，或先做体检补全。";
        }
        return null;
    }

    // ---------- 主入口：本地化 ----------

    public static Result localize(String name, String url, boolean proxy, Progress progress) throws Exception {
        return localize(name, url, proxy, progress, null);
    }

    /**
     * 本地化/更新一个源。包身份只绑 origin URL（目录名带 origin 哈希，
     * 显示名/别名只作目录名前缀），同名不同源互不覆盖，改别名更新仍命中
     * 同一个包并走防降级，不留孤儿。preferredDir 为登记层已知的该源包
     * 目录，清单 origin 相符时优先原地更新。同一包与体检/导出/回滚/
     * 删除/导入互斥，进行中直接拒绝并提示稍后再试，不并发损坏包。
     */
    public static Result localize(String name, String url, boolean proxy, Progress progress,
                                  File preferredDir) throws Exception {
        String origin = url == null ? "" : url.trim();
        if (!(origin.startsWith("http://") || origin.startsWith("https://"))) {
            throw new IllegalArgumentException("接口地址必须是 http/https 链接");
        }
        try (PackageLock ignored = acquirePackageLock("pkg:" + packageId(origin))) {
            return localizeLocked(name, origin, proxy, progress, preferredDir);
        }
    }

    private static Result localizeLocked(String name, String url, boolean proxy, Progress progress,
                                         File preferredDir) throws Exception {
        Settings settings = settings();
        File baseDir = new File(settings.path);
        if (!baseDir.exists() && !baseDir.mkdirs()) throw new IOException("无法创建本地化目录：" + settings.path);
        File packageDir = resolvePackageDir(baseDir, name, url, packageId(url), preferredDir);
        String stamp = String.valueOf(System.currentTimeMillis());
        File stagingParent = packageDir.getParentFile() == null ? baseDir : packageDir.getParentFile();
        File stagingDir = new File(stagingParent,
                packageDir.getName() + ".staging-" + packageId(url) + "-" + stamp);
        // 上一版备份固定为同级 <包目录名>.backup，保留不删，供 UI 回滚
        File backupDir = backupDirOf(packageDir);
        deleteRecursively(stagingDir);
        if (!stagingDir.mkdirs()) throw new IOException("无法创建暂存目录");

        Engine engine = new Engine(settings, proxy, progress, packageDir, stagingDir);
        loadOldManifest(engine, url);
        try {
            // 1. 下载接口 JSON（容错注释/尾逗号）
            byte[] configBytes = downloadBytes(url, proxy, settings, MAX_FILE_BYTES);
            String configText = stripBom(new String(configBytes, StandardCharsets.UTF_8));
            if (looksLikeHtml(configText)) throw new IOException("接口返回的是网页而非 JSON");
            JsonElement parsed = JsonParser.parseString(cleanJson(configText));
            if (!parsed.isJsonObject()) throw new IOException("接口 JSON 不是对象结构");
            JsonObject config = parsed.getAsJsonObject();
            // 空/明显缩水配置先行拒绝（不等下载完）：源站删库/半删返回空配置
            // 或站点大减时保留旧包，不让空包顶掉完好旧包
            String earlyShrink = shrinkReason(engine, config, -1);
            if (earlyShrink != null) throw new IOException(earlyShrink);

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

            // 8. 防降级：同源更新时新包未本地化数多于旧包则拒绝发布，保留旧包。
            // 下载失败但回退到旧包副本的文件已算成功，不计入；源站删库/半删时
            // 这里挡住把完好旧包换成降级包。拒绝以异常形式带警告文案给 UI。
            int successFiles = 0;
            for (Item item : engine.items.values()) if (item.success) successFiles++;
            String shrink = shrinkReason(engine, config, successFiles);
            if (shrink != null) throw new IOException(shrink);
            int effectiveMissing = effectiveMissing(engine);
            if (engine.updateMode && engine.oldMissingCount >= 0
                    && effectiveMissing > engine.oldMissingCount) {
                throw new IOException("更新已拒绝：新包有 " + effectiveMissing
                        + " 个文件未能本地化（旧包 " + engine.oldMissingCount
                        + " 个），为避免降级已保留旧包，未做任何替换。"
                        + "请检查网络或源站状态后重试更新，或先做体检补全。");
            }

            // 9. 发布：旧包改名到 .backup 保留 → 暂存改名就位；失败回滚
            publish(packageDir, stagingDir, backupDir, engine.updateMode);
            invalidateReportCache(packageDir);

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
            result.missing = effectiveMissing(engine);
            result.bytes = bytes;
            engine.report(true);
            return result;
        } catch (Throwable e) {
            deleteRecursively(stagingDir);
            if (e instanceof Exception) throw (Exception) e;
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * 发布暂存包。同源更新时旧包移到 .backup 并保留（可回滚，只保留上一版）；
     * 非同源同名替换时旧包同样先移走，发布成功后删除，避免张冠李戴的回滚。
     * 删除只动 backupDir 这一个已校验的同级目录。
     */
    private static void publish(File packageDir, File stagingDir, File backupDir,
                                boolean keepBackup) throws IOException {
        boolean hadOld = packageDir.exists();
        // 无旧包时清掉同名孤儿备份，避免新包误认上一版可回滚
        deleteGuardedSibling(backupDir, packageDir);
        if (hadOld) {
            if (!packageDir.renameTo(backupDir)) {
                throw new IOException("旧包备份失败，已保留原包");
            }
        }
        if (!stagingDir.renameTo(packageDir)) {
            if (hadOld) backupDir.renameTo(packageDir);
            throw new IOException("发布失败，已回滚旧包");
        }
        if (!keepBackup && hadOld) {
            try {
                deleteGuardedSibling(backupDir, packageDir);
            } catch (IOException ignored) {
                // 新包已发布成功；旧内容非本地化包时保留在 .backup 供找回，不报失败
            }
        }
    }

    /** 上一版备份目录：包目录同级 <包名>.backup。 */
    public static File backupDirOf(File packageDir) {
        if (packageDir == null) return null;
        File parent = packageDir.getParentFile();
        return parent == null ? new File(packageDir.getName() + ".backup")
                : new File(parent, packageDir.getName() + ".backup");
    }

    public static boolean hasBackup(File packageDir) {
        File backup = backupDirOf(packageDir);
        return backup != null && hasManifest(backup);
    }

    /**
     * 回滚到上一版：当前包与 .backup 互换（回滚后仍可再换回）。
     * 只动包目录与它的 .backup 同级目录，两者都必须带本地化清单。
     */
    public static void rollback(File packageDir) throws IOException {
        try (PackageLock ignored = lockPackage(packageDir)) {
            rollbackLocked(packageDir);
        }
    }

    private static void rollbackLocked(File packageDir) throws IOException {
        File backup = backupDirOf(packageDir);
        if (packageDir == null || !hasManifest(packageDir) || !hasBackup(packageDir)) {
            throw new IOException("没有可回滚的上一版备份");
        }
        File parent = packageDir.getCanonicalFile().getParentFile();
        if (parent == null || !parent.equals(backup.getCanonicalFile().getParentFile())) {
            throw new IOException("备份目录异常，已取消回滚");
        }
        File swap = new File(parent, packageDir.getName() + ".swap-" + System.currentTimeMillis());
        if (!packageDir.renameTo(swap)) throw new IOException("回滚失败：当前包无法移走，未做更改");
        if (!backup.renameTo(packageDir)) {
            swap.renameTo(packageDir);
            throw new IOException("回滚失败，已恢复当前包");
        }
        if (!swap.renameTo(backup)) {
            throw new IOException("已回滚到上一版，但原包未能存为备份，位于：" + swap.getAbsolutePath());
        }
        invalidateReportCache(packageDir);
    }

    /** 只删除包目录的 .backup 同级目录（名字与父目录双校验），绝不碰其它目录。 */
    private static void deleteGuardedSibling(File target, File packageDir) throws IOException {
        if (target == null || !target.exists()) return;
        File canonicalTarget = target.getCanonicalFile();
        File canonicalPackage = packageDir.getCanonicalFile();
        if (!canonicalTarget.getName().equals(canonicalPackage.getName() + ".backup")
                || canonicalTarget.getParentFile() == null
                || !canonicalTarget.getParentFile().equals(canonicalPackage.getParentFile())) {
            throw new IOException("备份目录校验失败，已取消操作");
        }
        // 只删带清单的备份包或空目录；同名用户文件/目录拒绝触碰
        if (!canonicalTarget.isDirectory()
                || (!hasManifest(canonicalTarget)
                && canonicalTarget.list() != null && canonicalTarget.list().length > 0)) {
            throw new IOException("同名备份位置已有非本地化内容，已取消操作，请先移走："
                    + canonicalTarget.getAbsolutePath());
        }
        deleteRecursively(canonicalTarget);
    }

    /**
     * 删除本地化包及其 .backup：只动带清单的包目录本身与它的备份目录，
     * 父目录/根目录/无清单目录一律拒绝，防误删用户其它文件。
     */
    public static void deletePackage(File packageDir) throws IOException {
        if (packageDir == null) return;
        try (PackageLock ignored = lockPackage(packageDir)) {
            deletePackageLocked(packageDir);
        }
    }

    private static void deletePackageLocked(File packageDir) throws IOException {
        File canonical = packageDir.getCanonicalFile();
        if (!hasManifest(canonical) || canonical.getParentFile() == null
                || canonical.getCanonicalPath().length() <= 8) {
            throw new IOException("不是本地化包目录，已取消删除");
        }
        deleteRecursively(canonical);
        deleteGuardedSibling(backupDirOf(canonical), canonical);
        invalidateReportCache(canonical);
    }

    /** 未本地化总数：下载失败项 + 未收集/未扫描备注（与失败项同 URL 的不重复计）。 */
    private static int effectiveMissing(Engine engine) {
        int count = 0;
        for (Item item : engine.items.values()) if (!item.success) count++;
        for (String url : engine.notes.keySet()) {
            Item item = engine.items.get(url);
            if (item == null || item.success) count++;
        }
        return count;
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
        manifest.addProperty("v", 2);
        manifest.addProperty("packageId", packageId(sourceUrl));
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
        // 未收集/未扫描备注也进 missing，完整性报告与防降级判定都看得见
        for (Map.Entry<String, String> note : engine.notes.entrySet()) {
            Item item = engine.items.get(note.getKey());
            if (item != null && !item.success) continue; // 已作为失败项记录
            JsonObject entry = new JsonObject();
            entry.addProperty("url", note.getKey());
            entry.addProperty("error", note.getValue());
            missing.add(entry);
        }
        manifest.add("files", files);
        manifest.add("missing", missing);
        writeFile(new File(engine.stagingDir, MANIFEST_NAME),
                GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
    }

    private static void loadOldManifest(Engine engine, String sourceUrl) {
        JsonObject manifest = readManifest(engine.packageDir);
        if (manifest == null) return;
        engine.updateMode = sourceUrl != null && sourceUrl.equals(getString(manifest, "sourceUrl"));
        // v2 起 missing 含未收集/未扫描备注且收集字段扩围，与旧版口径不同：
        // 旧包首次更新不做防降级拒绝（.backup 仍保留可回滚），之后同口径再比
        int manifestVersion = 0;
        try {
            if (manifest.has("v")) manifestVersion = manifest.get("v").getAsInt();
        } catch (Throwable ignored) {
        }
        engine.oldMissingCount = manifestVersion < 2 ? Integer.MAX_VALUE
                : manifest.has("missing") && manifest.get("missing").isJsonArray()
                ? manifest.getAsJsonArray("missing").size() : 0;
        engine.oldFileCount = manifest.has("files") && manifest.get("files").isJsonArray()
                ? manifest.getAsJsonArray("files").size() : 0;
        // 旧包 config 站点/直播数，供空/缩水防降级比较（与清单版本无关）
        try {
            File oldConfigFile = new File(engine.packageDir, CONFIG_NAME);
            if (oldConfigFile.isFile()) {
                JsonElement oldParsed = JsonParser.parseString(cleanJson(readText(oldConfigFile)));
                if (oldParsed.isJsonObject()) {
                    engine.oldSiteCount = configCount(oldParsed.getAsJsonObject(), "sites");
                    engine.oldLiveCount = configCount(oldParsed.getAsJsonObject(), "lives");
                }
            }
        } catch (Throwable ignored) {
        }
        if (!manifest.has("files") || !manifest.get("files").isJsonArray()) return;
        for (JsonElement element : manifest.getAsJsonArray("files")) {
            if (!element.isJsonObject()) continue;
            JsonObject obj = element.getAsJsonObject();
            OldEntry entry = new OldEntry();
            entry.url = getString(obj, "url");
            entry.path = getString(obj, "path");
            try {
                entry.size = obj.has("size") ? obj.get("size").getAsLong() : 0;
            } catch (Throwable ignored) {
                entry.size = -1;
            }
            entry.md5 = getString(obj, "md5");
            entry.etag = getString(obj, "etag");
            entry.lastModified = getString(obj, "lastModified");
            // 清单路径必须落在包目录内（导入包的清单也不可信），防路径穿越读写包外文件
            if (!isSafeRelPath(engine.packageDir, entry.path)) continue;
            if (!entry.url.isEmpty()) engine.oldByUrl.put(entry.url, entry);
            if (!entry.path.isEmpty()) engine.oldByPath.put(entry.path, entry);
        }
    }

    // ---------- 引用收集 ----------

    private static void collectFromObject(Engine engine, JsonObject obj, String baseUrl, boolean isConfig) {
        collectFromObject(engine, obj, baseUrl, isConfig, false);
    }

    /**
     * heuristic=true 时（ext 内嵌 JSON）任意字段的文件型 URL 值也收集，
     * 不只白名单字段；普通 config/JSON 文档不启发式，避免把图片目录等整片下下来。
     */
    private static void collectFromObject(Engine engine, JsonObject obj, String baseUrl,
                                          boolean isConfig, boolean heuristic) {
        for (Map.Entry<String, JsonElement> entry : new ArrayList<>(obj.entrySet())) {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if (isConfig && (key.equals("sites_bac") || key.equals("lives_bac"))) continue;
            if (value.isJsonObject()) {
                collectFromObject(engine, value.getAsJsonObject(), baseUrl, false, heuristic);
            } else if (value.isJsonArray()) {
                collectFromArray(engine, value.getAsJsonArray(), baseUrl, heuristic);
            } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    && (REF_KEYS.contains(key) || heuristic)) {
                handleRefValue(engine, REF_KEYS.contains(key) ? key : "url",
                        value.getAsString(), baseUrl,
                        newValue -> obj.addProperty(key, newValue));
            }
        }
    }

    private static void collectFromArray(Engine engine, JsonArray array, String baseUrl) {
        collectFromArray(engine, array, baseUrl, false);
    }

    private static void collectFromArray(Engine engine, JsonArray array, String baseUrl, boolean heuristic) {
        for (int i = 0; i < array.size(); i++) {
            JsonElement value = array.get(i);
            if (value.isJsonObject()) {
                collectFromObject(engine, value.getAsJsonObject(), baseUrl, false, heuristic);
            } else if (value.isJsonArray()) {
                collectFromArray(engine, value.getAsJsonArray(), baseUrl, heuristic);
            } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                // 顶层数组 JSON / ext 数组里的字符串元素：文件型引用也收集并改写，
                // 不再静默丢弃（非文件型由 isCollectable 过滤，报告层另行列残留）
                int index = i;
                handleRefValue(engine, "url", value.getAsString(), baseUrl,
                        newValue -> array.set(index, new com.google.gson.JsonPrimitive(newValue)));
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
                    collectFromObject(engine, innerObj, baseUrl, false, true);
                    engine.postActions.add(() -> setter.accept(innerObj.toString()));
                    return;
                }
                if (inner.isJsonArray()) {
                    collectFromArray(engine, inner.getAsJsonArray(), baseUrl, true);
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
            case "home_page":
            case "webHome":
            case "web_home":
            case "logo":
            case "wallpaper":
                return true;
            case "playUrl":
            case "click":
                // 文件型脚本收集；解析模板（?url= / %s / 结尾=）是运行时服务，进报告不下载
                return hasFileExt(path) && !value.contains("url=") && !value.contains("%s")
                        && !value.endsWith("=");
            case "epg":
            case "danmaku":
                // 文件型（xml/txt/json/gz 等）收集；接口型地址进报告的运行时联网清单
                return hasFileExt(path) && !value.contains("url=");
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
            engine.addNote(url, "超过 " + MAX_FILES + " 个文件上限，未收集");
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
            if (!file.isFile()) return;
            if (file.length() > 4L * 1024 * 1024) {
                if (item.kind.equals("py") || item.kind.equals("js") || item.kind.equals("json")) {
                    engine.addNote(item.url, "文件超过 4MB，未扫描子依赖（" + item.relPath + "）");
                }
                return;
            }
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
                if (parsed.isJsonObject() || parsed.isJsonArray()) {
                    // 顶层数组 JSON 同样登记文档，引用改写后回写，不再只收集不回写
                    item.jsonDoc = parsed;
                    int refsBefore = engine.refs.size();
                    collectFromJsonDoc(engine, item);
                    item.jsonDirty = engine.refs.size() > refsBefore;
                } else {
                    engine.addNote(item.url, "JSON 顶层不是对象/数组，未扫描子依赖");
                }
            }
        } catch (Throwable e) {
            // 依赖扫描失败不影响主文件，但记入清单 missing，完整性报告可见
            if (item.kind.equals("py") || item.kind.equals("js") || item.kind.equals("json")) {
                engine.addNote(item.url, "子依赖扫描失败：" + String.valueOf(e.getMessage()));
            }
        }
    }

    /**
     * 扫描下载到的 JSON：引用按该文件 URL 解析；已改写的 ./files/... 引用
     * （增量复用的旧文件）按旧清单映射回原 URL，保证依赖一并进入新包。
     */
    private static void collectFromJsonDoc(Engine engine, Item item) {
        if (item.jsonDoc != null && item.jsonDoc.isJsonObject()) {
            collectFromObject(engine, item.jsonDoc.getAsJsonObject(), item.url, false);
        } else if (item.jsonDoc != null && item.jsonDoc.isJsonArray()) {
            collectFromArray(engine, item.jsonDoc.getAsJsonArray(), item.url);
        }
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
            // 下载失败优先回退旧包副本并改写为本地引用：源站删库时旧文件继续可用，
            // 不把引用降级回远程。仅同源更新（或体检引擎）且旧副本校验完好时回退。
            if (old != null && (engine.updateMode || engine.stagingDir.equals(engine.packageDir))
                    && fallbackOldCopy(engine, item, old, target)) {
                item.error = null;
                finishItem(engine, item, true);
                return;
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

    /** 回退旧包副本：校验大小/md5/期望 md5 后复制进暂存包，引用改写走本地路径。 */
    private static boolean fallbackOldCopy(Engine engine, Item item, OldEntry old, File target) {
        try {
            File oldFile = new File(engine.packageDir, old.path);
            if (!oldFile.isFile() || oldFile.length() != old.size) return false;
            if (old.md5 != null && !old.md5.isEmpty() && !old.md5.equals(md5File(oldFile))) return false;
            if (item.expectedMd5 != null && !item.expectedMd5.equals(old.md5)) return false;
            if (!oldFile.getCanonicalFile().equals(target.getCanonicalFile())) {
                ensureParent(target);
                copyFile(oldFile, target);
            }
            item.size = old.size;
            item.md5 = old.md5;
            item.etag = old.etag;
            item.lastModified = old.lastModified;
            item.fallback = true;
            item.reused = true;
            engine.reusedCount.incrementAndGet();
            engine.doneBytes.addAndGet(item.size);
            engine.totalBytes.addAndGet(item.size);
            return true;
        } catch (Throwable e) {
            return false;
        }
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
            if (!oldFile.getCanonicalFile().equals(target.getCanonicalFile())) {
                ensureParent(target);
                copyFile(oldFile, target);
            }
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

    /** 体检结果：修复数 + 剩余未本地化数与清单（剩余为 0 才算补全）。 */
    public static class RepairResult {
        public int repaired;
        public int remaining;
        public final List<String> remainingLines = new ArrayList<>();
    }

    /**
     * 体检补全：按清单查缺失/大小/md5 不符并重新下载，同时重试 missing 项；
     * 补上的文件继续扫描子依赖并下载；全包引用改写（config.json + 下载的
     * JSON + ext 内嵌 JSON），spider/jar 的 ;md5; 后缀同步更新；
     * 单项失败把原因写回 manifest 的 error 字段，剩余清单随结果返回。
     */
    public static RepairResult checkAndRepair(File packageDir, boolean proxy, Progress progress) throws Exception {
        try (PackageLock ignored = lockPackage(packageDir)) {
            return checkAndRepairLocked(packageDir, proxy, progress);
        }
    }

    private static RepairResult checkAndRepairLocked(File packageDir, boolean proxy, Progress progress) throws Exception {
        JsonObject manifest = readManifest(packageDir);
        if (manifest == null) throw new IllegalStateException("该目录没有本地化清单，无法体检");
        Settings settings = settings();
        String sourceUrl = getString(manifest, "sourceUrl");
        JsonArray files = manifest.has("files") && manifest.get("files").isJsonArray()
                ? manifest.getAsJsonArray("files") : new JsonArray();
        JsonArray missing = manifest.has("missing") && manifest.get("missing").isJsonArray()
                ? manifest.getAsJsonArray("missing") : new JsonArray();
        RepairResult result = new RepairResult();
        Map<String, String> repairedRefs = new HashMap<>();   // url -> ./相对路径
        Map<String, String> repairedPaths = new HashMap<>();  // 相对路径 -> 新 md5
        List<String[]> depQueue = new ArrayList<>();          // {url, relPath} 待扫子依赖
        int done = 0;
        long doneBytes = 0;
        long start = System.currentTimeMillis();

        List<JsonObject> broken = new ArrayList<>();
        for (JsonElement element : files) {
            if (!element.isJsonObject()) continue;
            JsonObject entry = element.getAsJsonObject();
            if (!manifestEntryOk(packageDir, entry)) broken.add(entry);
        }
        int total = broken.size() + missing.size();
        if (progress != null) progress.onProgress(total, 0, 0, 0, 0, 0, 0);

        for (JsonObject entry : broken) {
            awaitResumed();
            String url = getString(entry, "url");
            String path = getString(entry, "path");
            if (!isSafeRelPath(packageDir, path)) {
                entry.addProperty("error", "清单路径非法，已拒绝写入包外");
                done++;
                continue;
            }
            try {
                byte[] bytes = downloadBytes(url, proxy, settings, MAX_FILE_BYTES);
                rejectHtmlIfExpected(url, bytes);
                writeFileAtomic(new File(packageDir, path), bytes);
                entry.addProperty("size", bytes.length);
                entry.addProperty("md5", md5Hex(bytes));
                entry.remove("error");
                result.repaired++;
                doneBytes += bytes.length;
                repairedRefs.put(url, "./" + path);
                repairedPaths.put(path, md5Hex(bytes));
                depQueue.add(new String[]{url, path});
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Throwable e) {
                entry.addProperty("error", String.valueOf(e.getMessage()));
            }
            done++;
            reportRepair(progress, total, done, doneBytes, start, result.repaired, total - result.repaired);
        }

        List<JsonElement> stillMissing = new ArrayList<>();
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
                JsonObject fileEntry = findFileEntry(files, url);
                if (fileEntry == null) {
                    fileEntry = new JsonObject();
                    fileEntry.addProperty("url", url);
                    files.add(fileEntry);
                }
                fileEntry.addProperty("path", relPath);
                fileEntry.addProperty("size", bytes.length);
                fileEntry.addProperty("md5", md5Hex(bytes));
                fileEntry.addProperty("etag", "");
                fileEntry.addProperty("lastModified", "");
                fileEntry.remove("error");
                repairedRefs.put(url, "./" + relPath);
                repairedPaths.put(relPath, md5Hex(bytes));
                depQueue.add(new String[]{url, relPath});
                result.repaired++;
                doneBytes += bytes.length;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Throwable e) {
                entry.addProperty("error", String.valueOf(e.getMessage()));
                stillMissing.add(element);
            }
            done++;
            reportRepair(progress, total, done, doneBytes, start, result.repaired, total - result.repaired);
        }
        JsonArray newMissing = new JsonArray();
        for (JsonElement element : stillMissing) newMissing.add(element);
        manifest.addProperty("v", 2);
        manifest.add("files", files);
        manifest.add("missing", newMissing);
        writeFileAtomic(new File(packageDir, MANIFEST_NAME),
                GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));

        // 补上的文件继续扫子依赖：复用本地化引擎（暂存目录即包目录本身，
        // 已有文件走复用/回退，新增依赖下载进包并登记 manifest）
        if (!depQueue.isEmpty()) {
            Engine engine = new Engine(settings, proxy, null, packageDir, packageDir);
            engine.updateMode = true;
            loadOldManifest(engine, sourceUrl);
            for (String[] dep : depQueue) {
                Item item = itemFor(engine, dep[0], null);
                if (item == null) continue;
                item.relPath = dep[1];
                item.kind = kindOf(dep[0]);
                item.success = true;
                item.done = true;
                item.scanned = true;
                scanDependencies(engine, item);
            }
            downloadRounds(engine);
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
            Set<String> engineModified = new HashSet<>();
            for (Item item : engine.items.values()) {
                if (item.success && item.jsonDoc != null && item.jsonDirty) {
                    byte[] bytes = GSON.toJson(item.jsonDoc).getBytes(StandardCharsets.UTF_8);
                    writeFileAtomic(new File(packageDir, item.relPath), bytes);
                    item.size = bytes.length;
                    item.md5 = md5Hex(bytes);
                    engineModified.add(item.relPath);
                }
            }
            JsonObject reread = readManifest(packageDir);
            if (reread != null) manifest = reread;
            files = manifest.has("files") && manifest.get("files").isJsonArray()
                    ? manifest.getAsJsonArray("files") : files;
            missing = manifest.has("missing") && manifest.get("missing").isJsonArray()
                    ? manifest.getAsJsonArray("missing") : newMissing;
            Set<String> queuedUrls = new HashSet<>();
            for (String[] dep : depQueue) queuedUrls.add(dep[0]);
            for (Item item : engine.items.values()) {
                if (queuedUrls.contains(item.url)) continue;
                if (item.success) {
                    JsonObject fileEntry = findFileEntry(files, item.url);
                    boolean isNew = fileEntry == null;
                    if (isNew) {
                        fileEntry = new JsonObject();
                        fileEntry.addProperty("url", item.url);
                        files.add(fileEntry);
                    }
                    fileEntry.addProperty("path", item.relPath);
                    fileEntry.addProperty("size", item.size);
                    fileEntry.addProperty("md5", item.md5 == null ? "" : item.md5);
                    fileEntry.addProperty("etag", item.etag == null ? "" : item.etag);
                    fileEntry.addProperty("lastModified", item.lastModified == null ? "" : item.lastModified);
                    fileEntry.remove("error");
                    removeMissingEntry(missing, item.url);
                    repairedRefs.put(item.url, "./" + item.relPath);
                    repairedPaths.put(item.relPath, item.md5 == null ? "" : item.md5);
                    if (isNew) result.repaired++;
                } else if (item.done) {
                    upsertMissingEntry(missing, item.url,
                            item.error == null ? "子依赖下载失败" : item.error);
                }
            }
            for (Map.Entry<String, String> note : engine.notes.entrySet()) {
                Item item = engine.items.get(note.getKey());
                if (item != null && !item.success) continue;
                upsertMissingEntry(missing, note.getKey(), note.getValue());
            }
            for (JsonElement element : files) {
                if (!element.isJsonObject()) continue;
                JsonObject entry = element.getAsJsonObject();
                if (engineModified.contains(getString(entry, "path"))) {
                    File file = new File(packageDir, getString(entry, "path"));
                    if (file.isFile()) {
                        entry.addProperty("size", file.length());
                        entry.addProperty("md5", md5File(file));
                        entry.remove("error");
                    }
                }
            }
            manifest.add("files", files);
            manifest.add("missing", missing);
            // 子依赖全失败/只有备注时也要落盘，否则报告与剩余清单对不上
            writeFileAtomic(new File(packageDir, MANIFEST_NAME),
                    GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
        }

        // 全包引用改写 + spider ;md5; 后缀更新，被改写的 JSON 同步 manifest 大小/md5
        if (!repairedRefs.isEmpty() || !repairedPaths.isEmpty()) {
            Set<String> modified = rewriteAllRefs(packageDir, repairedRefs, repairedPaths, sourceUrl, files);
            for (JsonElement element : files) {
                if (!element.isJsonObject()) continue;
                JsonObject entry = element.getAsJsonObject();
                String path = getString(entry, "path");
                if (modified.contains(path)) {
                    File file = new File(packageDir, path);
                    if (file.isFile()) {
                        entry.addProperty("size", file.length());
                        entry.addProperty("md5", md5File(file));
                    }
                }
            }
            manifest.add("files", files);
            manifest.add("missing", missing);
            writeFileAtomic(new File(packageDir, MANIFEST_NAME),
                    GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
        }

        // 剩余清单：manifest missing + 仍损坏的文件项（同 URL 只计一次）
        Set<String> counted = new HashSet<>();
        for (JsonElement element : missing) {
            if (!element.isJsonObject()) continue;
            JsonObject entry = element.getAsJsonObject();
            String url = getString(entry, "url");
            if (!counted.add(url)) continue;
            String error = getString(entry, "error");
            result.remainingLines.add(url + (error.isEmpty() ? "" : "（" + error + "）"));
        }
        for (JsonElement element : files) {
            if (!element.isJsonObject()) continue;
            JsonObject entry = element.getAsJsonObject();
            if (manifestEntryOk(packageDir, entry)) continue;
            String url = getString(entry, "url");
            if (!counted.add(url)) continue;
            String error = getString(entry, "error");
            result.remainingLines.add(url + "（本地文件缺失/校验不符"
                    + (error.isEmpty() ? "" : "：" + error) + "）");
        }
        result.remaining = result.remainingLines.size();
        invalidateReportCache(packageDir);
        return result;
    }

    /** 相对路径是否安全落在包目录内（防清单/zip 路径穿越）。 */
    private static boolean isSafeRelPath(File packageDir, String rel) {
        if (packageDir == null || rel == null || rel.isEmpty()) return false;
        try {
            String root = packageDir.getCanonicalPath();
            String target = new File(packageDir, rel).getCanonicalPath();
            return target.startsWith(root + File.separator);
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean manifestEntryOk(File packageDir, JsonObject entry) {
        if (!isSafeRelPath(packageDir, getString(entry, "path"))) return false;
        File file = new File(packageDir, getString(entry, "path"));
        long size;
        try {
            size = entry.has("size") ? entry.get("size").getAsLong() : -1;
        } catch (Throwable ignored) {
            return false;
        }
        String md5 = getString(entry, "md5");
        return file.isFile() && file.length() == size
                && (md5.isEmpty() || md5.equals(md5File(file)));
    }

    private static JsonObject findFileEntry(JsonArray files, String url) {
        for (JsonElement element : files) {
            if (element.isJsonObject() && url.equals(getString(element.getAsJsonObject(), "url"))) {
                return element.getAsJsonObject();
            }
        }
        return null;
    }

    private static void removeMissingEntry(JsonArray missing, String url) {
        for (int i = missing.size() - 1; i >= 0; i--) {
            JsonElement element = missing.get(i);
            if (element.isJsonObject() && url.equals(getString(element.getAsJsonObject(), "url"))) {
                missing.remove(i);
            }
        }
    }

    private static void upsertMissingEntry(JsonArray missing, String url, String error) {
        for (JsonElement element : missing) {
            if (element.isJsonObject() && url.equals(getString(element.getAsJsonObject(), "url"))) {
                element.getAsJsonObject().addProperty("error", error);
                return;
            }
        }
        JsonObject entry = new JsonObject();
        entry.addProperty("url", url);
        entry.addProperty("error", error);
        missing.add(entry);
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

    /**
     * 体检补全后全包引用改写：config.json + 包内下载的 JSON + ext 内嵌 JSON，
     * 远程 URL 改本地相对路径，已本地引用更新 ;md5; 后缀。返回被改写的文件相对路径集。
     */
    private static Set<String> rewriteAllRefs(File packageDir, Map<String, String> urlToLocal,
                                              Map<String, String> pathToMd5, String sourceUrl,
                                              JsonArray manifestFiles) {
        Set<String> modified = new HashSet<>();
        Map<String, String> pathToUrl = new HashMap<>();
        Map<String, String> pathMd5 = new HashMap<>(pathToMd5);
        for (JsonElement element : manifestFiles) {
            if (!element.isJsonObject()) continue;
            JsonObject entry = element.getAsJsonObject();
            pathToUrl.put(getString(entry, "path"), getString(entry, "url"));
            if (!pathMd5.containsKey(getString(entry, "path"))) {
                pathMd5.put(getString(entry, "path"), getString(entry, "md5"));
            }
        }
        List<File> targets = new ArrayList<>();
        File config = new File(packageDir, CONFIG_NAME);
        if (config.isFile()) targets.add(config);
        collectJsonFiles(new File(packageDir, "files"), targets, 1000);
        String rootPath = packageDir.getAbsolutePath();
        for (File target : targets) {
            try {
                if (target.length() > 4L * 1024 * 1024) continue;
                JsonElement parsed = JsonParser.parseString(cleanJson(readText(target)));
                String rel = target.getAbsolutePath().substring(rootPath.length() + 1)
                        .replace(File.separatorChar, '/');
                String baseUrl = pathToUrl.containsKey(rel) ? pathToUrl.get(rel) : sourceUrl;
                int[] changed = new int[1];
                rewriteElement(parsed, urlToLocal, pathMd5, baseUrl, false, changed);
                if (changed[0] > 0) {
                    writeFileAtomic(target, GSON.toJson(parsed).getBytes(StandardCharsets.UTF_8));
                    modified.add(rel);
                }
            } catch (Throwable ignored) {
                // 单个 JSON 改写失败不中断体检，残留会在完整性报告里可见
            }
        }
        return modified;
    }

    private static void collectJsonFiles(File dir, List<File> out, int cap) {
        if (dir == null || out.size() >= cap || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (out.size() >= cap) return;
            if (child.isDirectory()) collectJsonFiles(child, out, cap);
            else if (child.getName().toLowerCase(Locale.ROOT).endsWith(".json")) out.add(child);
        }
    }

    private static void rewriteElement(JsonElement element, Map<String, String> urlToLocal,
                                       Map<String, String> pathMd5, String baseUrl,
                                       boolean heuristic, int[] changed) {
        if (element == null) return;
        if (element.isJsonObject()) {
            JsonObject obj = element.getAsJsonObject();
            for (Map.Entry<String, JsonElement> entry : new ArrayList<>(obj.entrySet())) {
                String key = entry.getKey();
                JsonElement value = entry.getValue();
                if (value.isJsonObject() || value.isJsonArray()) {
                    rewriteElement(value, urlToLocal, pathMd5, baseUrl, heuristic, changed);
                } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    String raw = value.getAsString();
                    if (key.equals("ext") && (raw.trim().startsWith("{") || raw.trim().startsWith("["))) {
                        try {
                            JsonElement inner = JsonParser.parseString(cleanJson(raw.trim()));
                            int before = changed[0];
                            rewriteElement(inner, urlToLocal, pathMd5, baseUrl, true, changed);
                            if (changed[0] > before) obj.addProperty(key, inner.toString());
                        } catch (Throwable ignored) {
                        }
                    } else if (REF_KEYS.contains(key) || heuristic) {
                        String rewritten = rewriteValue(key, raw, urlToLocal, pathMd5, baseUrl);
                        if (rewritten != null && !rewritten.equals(raw)) {
                            obj.addProperty(key, rewritten);
                            changed[0]++;
                        }
                    }
                }
            }
        } else if (element.isJsonArray()) {
            JsonArray array = element.getAsJsonArray();
            for (int i = 0; i < array.size(); i++) {
                JsonElement value = array.get(i);
                if (value.isJsonObject() || value.isJsonArray()) {
                    rewriteElement(value, urlToLocal, pathMd5, baseUrl, heuristic, changed);
                } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    String rewritten = rewriteValue("url", value.getAsString(),
                            urlToLocal, pathMd5, baseUrl);
                    if (rewritten != null && !rewritten.equals(value.getAsString())) {
                        array.set(i, new com.google.gson.JsonPrimitive(rewritten));
                        changed[0]++;
                    }
                }
            }
        }
    }

    private static String rewriteValue(String key, String raw, Map<String, String> urlToLocal,
                                       Map<String, String> pathMd5, String baseUrl) {
        if (raw == null) return null;
        String value = raw.trim();
        String base = value;
        boolean hadMd5 = false;
        int semi = value.indexOf(';');
        if (semi > 0) {
            base = value.substring(0, semi).trim();
            hadMd5 = value.substring(semi).toLowerCase(Locale.ROOT).contains("md5");
        }
        String local = urlToLocal.get(base);
        if (local == null && baseUrl != null && !baseUrl.isEmpty()) {
            String resolved = resolveUrl(baseUrl, base);
            if (resolved != null) local = urlToLocal.get(resolved);
        }
        if (local != null) {
            String rel = local.startsWith("./") ? local.substring(2) : local;
            String md5 = pathMd5.get(rel);
            if ((hadMd5 || key.equals("spider") || key.equals("jar"))
                    && md5 != null && !md5.isEmpty()) {
                return local + ";md5;" + md5;
            }
            return local;
        }
        // 已本地引用：只更新过期的 ;md5; 后缀
        String rel = base.startsWith("./") ? base.substring(2) : base;
        if (hadMd5 && pathMd5.containsKey(rel)) {
            String md5 = pathMd5.get(rel);
            if (md5 != null && !md5.isEmpty()) return base + ";md5;" + md5;
        }
        return null;
    }

    // ---------- 完整性报告 ----------

    /**
     * 完整性报告：状态由 manifest + config + 包内文件现算，重启后仍在；
     * deep 时再扫包内 JSON 并逐文件核 md5。residualCount = 远程残留 +
     * 本地文件缺失/损坏；已在包内未扫描备注（noteCount）分开列、不称远程
     * 残留，但子依赖未确认，仍不算完全本地化。
     */
    public static class Report {
        public boolean complete;
        public int residualCount;
        public int localBrokenCount;
        public int noteCount;
        public String summary = "";
        public final List<String> lines = new ArrayList<>();
    }

    /** 行状态缓存：指纹含清单/config 与每个包内文件的存在/大小/mtime。 */
    private static class CachedReport {
        final Report report;
        final long fingerprint;
        volatile long checkedAt;

        CachedReport(Report report, long fingerprint) {
            this.report = report;
            this.fingerprint = fingerprint;
            this.checkedAt = System.currentTimeMillis();
        }
    }

    private static final Map<String, CachedReport> REPORT_CACHE = new ConcurrentHashMap<>();
    // 行刷新在 UI 线程：2 秒内直接用缓存，避免进度回调连刷时反复 stat 全包；
    // 超过后只做存在/大小/mtime 轻量指纹（不读文件内容），指纹不变不重算报告。
    private static final long REPORT_CACHE_TTL_MS = 2000;

    private static void invalidateReportCache(File packageDir) {
        if (packageDir == null) return;
        REPORT_CACHE.remove(packageDir.getAbsolutePath());
    }

    public static Report report(File packageDir) {
        return report(packageDir, false);
    }

    public static Report report(File packageDir, boolean deep) {
        Report report = new Report();
        if (packageDir == null || !hasManifest(packageDir)) {
            report.complete = false;
            report.residualCount = 1;
            report.summary = "未完全本地化（无本地化清单）";
            report.lines.add(report.summary);
            report.lines.add("该目录没有 .localize_manifest.json，无法确认完整性。");
            return report;
        }
        String cacheKey = packageDir.getAbsolutePath();
        CachedReport cached = deep ? null : REPORT_CACHE.get(cacheKey);
        if (cached != null
                && System.currentTimeMillis() - cached.checkedAt < REPORT_CACHE_TTL_MS) {
            return cached.report;
        }
        JsonObject manifest = readManifest(packageDir);
        // 包内文件逐条查存在+大小（deep 再核 md5）：导入缺 jar、文件被删/
        // 截断时不得显示完全本地化。指纹供行状态缓存判定是否重算。
        List<String> brokenLines = new ArrayList<>();
        Set<String> brokenPaths = new HashSet<>();
        Set<String> brokenUrls = new HashSet<>();
        Set<String> fileUrls = new HashSet<>();
        long fingerprint = packageFingerprint(packageDir, manifest, deep,
                brokenLines, brokenPaths, brokenUrls, fileUrls);
        if (cached != null && cached.fingerprint == fingerprint) {
            cached.checkedAt = System.currentTimeMillis();
            return cached.report;
        }
        Set<String> missingUrls = new HashSet<>();
        List<String> missingLines = new ArrayList<>();
        List<String> noteLines = new ArrayList<>();
        if (manifest != null && manifest.has("missing") && manifest.get("missing").isJsonArray()) {
            for (JsonElement element : manifest.getAsJsonArray("missing")) {
                if (!element.isJsonObject()) continue;
                JsonObject entry = element.getAsJsonObject();
                String url = getString(entry, "url");
                if (!missingUrls.add(url)) continue;
                String error = getString(entry, "error");
                String line = "• " + url + (error.isEmpty() ? "" : "（" + error + "）");
                // 已在包内（files 有登记）只是未扫描子依赖的备注，不称远程残留；
                // 该文件本身缺失/损坏时已计入本地缺失，不再重复列备注
                if (fileUrls.contains(url)) {
                    if (!brokenUrls.contains(url)) noteLines.add(line);
                } else {
                    missingLines.add(line);
                }
            }
        }
        List<String> residuals = new ArrayList<>();
        Set<String> residualSeen = new HashSet<>();
        List<String> runtime = new ArrayList<>();
        Set<String> runtimeSeen = new HashSet<>();
        boolean hasBackupFields = false;
        if (manifest == null && brokenPaths.add(MANIFEST_NAME)) {
            brokenLines.add("• 本地文件缺失/损坏：" + MANIFEST_NAME + "（清单无法解析）");
        }
        try {
            File configFile = new File(packageDir, CONFIG_NAME);
            if (!configFile.isFile()) {
                if (brokenPaths.add(CONFIG_NAME)) {
                    brokenLines.add("• 本地文件缺失/损坏：" + CONFIG_NAME + "（文件不存在）");
                }
            } else {
                JsonElement parsed = JsonParser.parseString(cleanJson(readText(configFile)));
                if (parsed.isJsonObject()) {
                    JsonObject config = parsed.getAsJsonObject();
                    hasBackupFields = config.has("sites_bac") || config.has("lives_bac");
                    scanConfigForReport(config, missingUrls, residuals, residualSeen, runtime, runtimeSeen);
                } else {
                    residuals.add("• config.json 结构异常（不是对象）");
                    residualSeen.add("config-not-object");
                }
            }
        } catch (Throwable e) {
            residuals.add("• config.json 无法解析（" + String.valueOf(e.getMessage()) + "）");
            residualSeen.add("config-parse-error");
        }
        if (deep) {
            List<File> jsonFiles = new ArrayList<>();
            collectJsonFiles(new File(packageDir, "files"), jsonFiles, 500);
            for (File file : jsonFiles) {
                try {
                    if (file.length() > 4L * 1024 * 1024) {
                        String line = "• 包内 JSON 超过 4MB 未扫描：" + file.getName();
                        if (runtimeSeen.add(line)) runtime.add(line);
                        continue;
                    }
                    JsonElement parsed = JsonParser.parseString(cleanJson(readText(file)));
                    scanElementForReport(parsed, false, missingUrls,
                            residuals, residualSeen, runtime, runtimeSeen);
                } catch (Throwable ignored) {
                }
            }
        }
        int remoteCount = missingLines.size() + residuals.size();
        report.localBrokenCount = brokenLines.size();
        report.noteCount = noteLines.size();
        report.residualCount = remoteCount + report.localBrokenCount;
        report.complete = report.residualCount == 0 && report.noteCount == 0;
        if (report.complete) {
            report.summary = "完全本地化";
        } else {
            List<String> parts = new ArrayList<>();
            if (remoteCount > 0) parts.add(remoteCount + " 个远程残留");
            if (report.localBrokenCount > 0) {
                parts.add(report.localBrokenCount + " 个本地文件缺失/损坏");
            }
            if (report.noteCount > 0) parts.add(report.noteCount + " 个未扫描备注");
            report.summary = "未完全本地化（" + String.join("，", parts) + "）";
        }
        report.lines.add(report.summary);
        if (!brokenLines.isEmpty()) {
            report.lines.add("【本地文件缺失/损坏】" + brokenLines.size()
                    + " 个（体检补全可重新下载）");
            report.lines.addAll(brokenLines);
        }
        if (!missingLines.isEmpty()) {
            report.lines.add("【未下载/未收集】" + missingLines.size() + " 个");
            report.lines.addAll(missingLines);
        }
        if (!residuals.isEmpty()) {
            report.lines.add("【未收集字段残留】" + residuals.size() + " 个");
            report.lines.addAll(residuals);
        }
        if (!noteLines.isEmpty()) {
            report.lines.add("【已在包内未扫描备注】" + noteLines.size()
                    + " 个（文件已在包内，不计远程残留；子依赖未确认）");
            report.lines.addAll(noteLines);
        }
        if (!runtime.isEmpty() || hasBackupFields) {
            report.lines.add("【运行时联网】以下不计入残留数，断网时对应功能不可用");
            report.lines.addAll(runtime);
            if (hasBackupFields) {
                report.lines.add("• sites_bac/lives_bac 为原始配置备份，未计入残留");
            }
        }
        report.lines.add("注意：脚本内部硬编码的远程地址无法检测，零缺失不等于绝对离线。");
        if (!deep) REPORT_CACHE.put(cacheKey, new CachedReport(report, fingerprint));
        return report;
    }

    /**
     * 包指纹 + 包内文件存在/大小检查（deep 再核 md5，后台调用）。
     * 清单 files 逐条：路径非法、文件不存在、大小与清单不符（deep 时 md5
     * 不符）都记入 brokenLines 并计入残留；指纹含每条的存在/大小/mtime，
     * 文件被删/截断/替换后行状态缓存自动失效。只 stat 不读内容（deep 除外），
     * 行刷新可承受；2 秒 TTL 内连指纹也不重算（见 report）。
     */
    private static long packageFingerprint(File packageDir, JsonObject manifest, boolean deep,
                                           List<String> brokenLines, Set<String> brokenPaths,
                                           Set<String> brokenUrls, Set<String> fileUrls) {
        long hash = 1469598103934665603L;
        File manifestFile = new File(packageDir, MANIFEST_NAME);
        File configFile = new File(packageDir, CONFIG_NAME);
        hash = mixFingerprint(hash, MANIFEST_NAME, manifestFile);
        hash = mixFingerprint(hash, CONFIG_NAME, configFile);
        if (manifest == null || !manifest.has("files")
                || !manifest.get("files").isJsonArray()) {
            return hash;
        }
        for (JsonElement element : manifest.getAsJsonArray("files")) {
            if (!element.isJsonObject()) continue;
            JsonObject entry = element.getAsJsonObject();
            String url = getString(entry, "url");
            String path = getString(entry, "path");
            if (!url.isEmpty()) fileUrls.add(url);
            long expectedSize;
            try {
                expectedSize = entry.has("size") ? entry.get("size").getAsLong() : -1;
            } catch (Throwable ignored) {
                expectedSize = -1;
            }
            String problem = null;
            File file = null;
            if (path.isEmpty() || !isSafeRelPath(packageDir, path)) {
                problem = "清单路径非法";
            } else {
                file = new File(packageDir, path);
                if (!file.isFile()) {
                    problem = "文件不存在";
                } else if (expectedSize < 0) {
                    problem = "清单无大小记录";
                } else if (file.length() != expectedSize) {
                    problem = "大小不符（清单 " + expectedSize
                            + " 字节，实际 " + file.length() + " 字节）";
                } else if (deep) {
                    String md5 = getString(entry, "md5");
                    if (!md5.isEmpty() && !md5.equals(md5File(file))) {
                        problem = "md5 校验不符";
                    }
                }
            }
            hash = mixFingerprint(hash, path, file);
            hash = hash * 31 + expectedSize;
            if (problem != null && brokenPaths.add(path.isEmpty() ? url : path)) {
                brokenLines.add("• 本地文件缺失/损坏："
                        + (path.isEmpty() ? url : path) + "（" + problem + "）");
                if (!url.isEmpty()) brokenUrls.add(url);
            }
        }
        return hash;
    }

    private static long mixFingerprint(long hash, String path, File file) {
        hash = hash * 31 + (path == null ? 0 : path.hashCode());
        if (file == null || !file.isFile()) return hash * 31 - 1;
        hash = hash * 31 + file.length();
        return hash * 31 + file.lastModified();
    }

    private static void scanConfigForReport(JsonObject config, Set<String> missingUrls,
                                            List<String> residuals, Set<String> residualSeen,
                                            List<String> runtime, Set<String> runtimeSeen) {
        for (Map.Entry<String, JsonElement> entry : config.entrySet()) {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if (key.equals("sites_bac") || key.equals("lives_bac")) continue;
            if (key.equals("sites") && value.isJsonArray()) {
                for (JsonElement element : value.getAsJsonArray()) {
                    if (!element.isJsonObject()) continue;
                    JsonObject site = element.getAsJsonObject();
                    int type = 3;
                    try {
                        if (site.has("type") && site.get("type").isJsonPrimitive()) {
                            type = site.get("type").getAsInt();
                        }
                    } catch (Throwable ignored) {
                    }
                    String api = getString(site, "api");
                    if ((type == 0 || type == 1) && isHttp(api)) {
                        String line = "• 采集站接口（type" + type + "）：" + getString(site, "name")
                                + " " + api;
                        if (runtimeSeen.add(line)) runtime.add(line);
                    }
                    scanObjectForReport(site, false, missingUrls, residuals, residualSeen,
                            runtime, runtimeSeen, (type == 0 || type == 1) ? "api" : null);
                }
            } else if (key.equals("parses") && value.isJsonArray()) {
                for (JsonElement element : value.getAsJsonArray()) {
                    if (!element.isJsonObject()) continue;
                    JsonObject parse = element.getAsJsonObject();
                    String url = getString(parse, "url");
                    if (isHttp(url)) {
                        String line = "• 解析服务：" + getString(parse, "name") + " " + url;
                        if (runtimeSeen.add(line)) runtime.add(line);
                    }
                    scanObjectForReport(parse, false, missingUrls, residuals, residualSeen,
                            runtime, runtimeSeen, "url");
                }
            } else {
                scanElementForReport(value, false, missingUrls, residuals, residualSeen,
                        runtime, runtimeSeen, key);
            }
        }
    }

    private static void scanElementForReport(JsonElement element, boolean heuristic,
                                             Set<String> missingUrls,
                                             List<String> residuals, Set<String> residualSeen,
                                             List<String> runtime, Set<String> runtimeSeen) {
        scanElementForReport(element, heuristic, missingUrls, residuals, residualSeen,
                runtime, runtimeSeen, null);
    }

    private static void scanElementForReport(JsonElement element, boolean heuristic,
                                             Set<String> missingUrls,
                                             List<String> residuals, Set<String> residualSeen,
                                             List<String> runtime, Set<String> runtimeSeen,
                                             String fieldKey) {
        if (element == null) return;
        if (element.isJsonObject()) {
            scanObjectForReport(element.getAsJsonObject(), heuristic, missingUrls,
                    residuals, residualSeen, runtime, runtimeSeen, null);
        } else if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) {
                if (child.isJsonPrimitive() && child.getAsJsonPrimitive().isString()) {
                    classifyReportValue("url", child.getAsString(), missingUrls,
                            residuals, residualSeen, runtime, runtimeSeen);
                } else {
                    scanElementForReport(child, heuristic, missingUrls,
                            residuals, residualSeen, runtime, runtimeSeen);
                }
            }
        } else if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                && fieldKey != null) {
            classifyReportValue(fieldKey, element.getAsString(), missingUrls,
                    residuals, residualSeen, runtime, runtimeSeen);
        }
    }

    private static void scanObjectForReport(JsonObject obj, boolean heuristic,
                                            Set<String> missingUrls,
                                            List<String> residuals, Set<String> residualSeen,
                                            List<String> runtime, Set<String> runtimeSeen,
                                            String skipKey) {
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            String key = entry.getKey();
            if (key.equals(skipKey)) continue;
            JsonElement value = entry.getValue();
            if (value.isJsonObject() || value.isJsonArray()) {
                scanElementForReport(value, heuristic, missingUrls,
                        residuals, residualSeen, runtime, runtimeSeen);
            } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    && (REF_KEYS.contains(key) || heuristic)) {
                String raw = value.getAsString();
                if (key.equals("ext") && (raw.trim().startsWith("{") || raw.trim().startsWith("["))) {
                    try {
                        JsonElement inner = JsonParser.parseString(cleanJson(raw.trim()));
                        scanElementForReport(inner, true, missingUrls,
                                residuals, residualSeen, runtime, runtimeSeen);
                        continue;
                    } catch (Throwable ignored) {
                    }
                }
                classifyReportValue(key, raw, missingUrls, residuals, residualSeen, runtime, runtimeSeen);
            }
        }
    }

    private static boolean isHttp(String value) {
        return value != null && (value.startsWith("http://") || value.startsWith("https://"));
    }

    /** 远程值分类：文件型未收集计入残留；接口/模板型列入运行时联网。 */
    private static void classifyReportValue(String key, String raw, Set<String> missingUrls,
                                            List<String> residuals, Set<String> residualSeen,
                                            List<String> runtime, Set<String> runtimeSeen) {
        if (raw == null) return;
        String value = raw.trim();
        String base = value;
        int semi = value.indexOf(';');
        if (semi > 0) base = value.substring(0, semi).trim();
        if (!isHttp(base)) return;
        boolean fileLike = hasFileExt(pathOf(base));
        boolean template = base.contains("url=") || base.contains("%s")
                || base.contains("{") || base.endsWith("=");
        boolean runtimeOnly = template
                || ((key.equals("api") || key.equals("url") || key.equals("epg")
                || key.equals("danmaku") || key.equals("playUrl") || key.equals("click"))
                && !fileLike);
        if (runtimeOnly) {
            String line = "• " + key + "：" + base;
            if (runtimeSeen.add(line)) runtime.add(line);
            return;
        }
        if (missingUrls.contains(base)) return; // 已在未下载清单里，不重复计
        String line = "• " + key + "：" + base;
        if (residualSeen.add(key + "|" + base)) residuals.add(line);
    }

    // ---------- 整包导出 / 导入 ----------

    /** 导出整包 zip 到 Download/影视/导出/，只读包目录自身文件。返回 zip 文件。 */
    public static File exportPackage(File packageDir) throws IOException {
        if (packageDir == null || !hasManifest(packageDir)) {
            throw new IOException("不是本地化包，无法导出");
        }
        try (PackageLock ignored = lockPackage(packageDir)) {
            return exportPackageLocked(packageDir);
        }
    }

    private static File exportPackageLocked(File packageDir) throws IOException {
        File canonical = packageDir.getCanonicalFile();
        File exportDir = new File(Path.root(), "Download/影视/导出");
        if (!exportDir.exists() && !exportDir.mkdirs()) throw new IOException("无法创建导出目录");
        // 导出文件名带包身份：同名不同源（旧目录包）导出互不覆盖
        JsonObject manifest = readManifest(canonical);
        String identity = getString(manifest, "packageId");
        if (!identity.matches("[0-9a-fA-F]{8,64}")) identity = "";
        if (identity.isEmpty() && !getString(manifest, "sourceUrl").isEmpty()) {
            identity = packageId(getString(manifest, "sourceUrl"));
        }
        String zipBase = canonical.getName();
        if (!identity.isEmpty() && !zipBase.endsWith("-" + identity)) zipBase = zipBase + "-" + identity;
        File zipFile = new File(exportDir, zipBase + "-本地化包.zip");
        File temp = new File(exportDir, zipFile.getName() + ".part");
        List<File> files = new ArrayList<>();
        collectPackageFiles(canonical, files);
        files.sort(Comparator.comparing(File::getAbsolutePath));
        String rootPath = canonical.getAbsolutePath();
        try (ZipOutputStream zip = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(temp)))) {
            byte[] buffer = new byte[16 * 1024];
            for (File file : files) {
                if (!file.getCanonicalPath().startsWith(rootPath + File.separator)) continue;
                String entryName = file.getAbsolutePath().substring(rootPath.length() + 1)
                        .replace(File.separatorChar, '/');
                zip.putNextEntry(new ZipEntry(entryName));
                try (InputStream input = new BufferedInputStream(new FileInputStream(file))) {
                    int read;
                    while ((read = input.read(buffer)) != -1) zip.write(buffer, 0, read);
                }
                zip.closeEntry();
            }
        } catch (IOException e) {
            deleteRecursively(temp);
            throw e;
        }
        // 只覆盖导出目录里同名的旧导出文件
        if (zipFile.exists() && exportDir.getCanonicalFile().equals(
                zipFile.getCanonicalFile().getParentFile())) {
            deleteRecursively(zipFile);
        }
        if (!temp.renameTo(zipFile)) {
            copyFile(temp, zipFile);
            deleteRecursively(temp);
        }
        return zipFile;
    }

    private static void collectPackageFiles(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) collectPackageFiles(child, out);
            else if (!child.getName().endsWith(".part")) out.add(child);
        }
    }

    /** zip 是否为本地化整包（根目录或单层文件夹内含 .localize_manifest.json）。 */
    public static boolean isLocalizedZip(File zipFile) {
        return localizedZipPrefix(zipFile) != null;
    }

    private static String localizedZipPrefix(File zipFile) {
        if (zipFile == null || !zipFile.isFile()) return null;
        try (ZipFile zip = new ZipFile(zipFile)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            String prefix = null;
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName().replace('\\', '/');
                if (name.equals(MANIFEST_NAME)) return "";
                if (name.endsWith("/" + MANIFEST_NAME)) {
                    String candidate = name.substring(0, name.length() - MANIFEST_NAME.length());
                    if (!candidate.contains("/../") && candidate.indexOf('/') == candidate.length() - 1) {
                        prefix = candidate;
                    }
                }
            }
            return prefix;
        } catch (Throwable e) {
            return null;
        }
    }

    public static class ImportResult {
        public String packageDir;
        public String configFile;
        public String name;
        public String origin;
    }

    /**
     * 整包导入：含清单的 zip 还原到本地化目录并保留 origin（可更新/体检），
     * 不走拆文件登记。防 zip-slip、条目/大小上限；同名旧包移入 .backup，
     * 同名非本地化目录拒绝触碰。
     */
    public static ImportResult importPackageZip(File zipFile) throws IOException {
        String prefix = localizedZipPrefix(zipFile);
        if (prefix == null) throw new IOException("压缩包内没有本地化清单，不是本地化整包");
        String manifestName = "";
        String origin = "";
        String identityId = "";
        try (ZipFile zip = new ZipFile(zipFile)) {
            ZipEntry manifestEntry = zip.getEntry(prefix + MANIFEST_NAME);
            if (manifestEntry == null) throw new IOException("压缩包内没有本地化清单");
            byte[] bytes = readZipEntry(zip, manifestEntry, 4L * 1024 * 1024);
            JsonElement parsed = JsonParser.parseString(cleanJson(
                    new String(bytes, StandardCharsets.UTF_8)));
            if (parsed.isJsonObject()) {
                JsonObject manifest = parsed.getAsJsonObject();
                manifestName = getString(manifest, "name");
                origin = getString(manifest, "sourceUrl").trim();
                identityId = importIdentityId(manifest, origin);
            }
        }
        if (identityId.isEmpty()) identityId = packageId(zipFile.getName());
        // 身份绑 origin/清单 packageId：同名不同源导入各占一目录，
        // 与该包的更新/体检/导出/回滚/删除互斥
        try (PackageLock ignored = acquirePackageLock("pkg:" + identityId)) {
            return importPackageZipLocked(zipFile, prefix, manifestName, origin, identityId);
        }
    }

    /** 导入包身份：清单 packageId 优先，其次 origin 哈希，无 origin 时按清单文件清单哈希。 */
    private static String importIdentityId(JsonObject manifest, String origin) {
        // 清单不可信：packageId 只接受十六进制形态，防路径字符进目录名
        String pid = getString(manifest, "packageId");
        if (pid.matches("[0-9a-fA-F]{8,64}")) return pid.toLowerCase(Locale.ROOT);
        if (origin != null && !origin.trim().isEmpty()) return packageId(origin);
        StringBuilder seed = new StringBuilder(getString(manifest, "name"));
        if (manifest.has("files") && manifest.get("files").isJsonArray()) {
            List<String> urls = new ArrayList<>();
            for (JsonElement element : manifest.getAsJsonArray("files")) {
                if (element.isJsonObject()) {
                    JsonObject entry = element.getAsJsonObject();
                    urls.add(getString(entry, "url") + "|" + getString(entry, "path"));
                }
            }
            Collections.sort(urls);
            for (String url : urls) seed.append('\n').append(url);
        }
        return sha256Hex(seed.toString()).substring(0, 12);
    }

    private static ImportResult importPackageZipLocked(File zipFile, String prefix,
                                                       String manifestName, String origin,
                                                       String identityId) throws IOException {
        Settings settings = settings();
        File baseDir = new File(settings.path);
        if (!baseDir.exists() && !baseDir.mkdirs()) throw new IOException("无法创建本地化目录");
        String safe = safeName(manifestName, origin.isEmpty() ? zipFile.getName() : origin);
        File packageDir = resolvePackageDir(baseDir,
                manifestName.isEmpty() ? safe : manifestName, origin, identityId, null);
        File stagingParent = packageDir.getParentFile() == null ? baseDir : packageDir.getParentFile();
        File stagingDir = new File(stagingParent, packageDir.getName()
                + ".import-staging-" + identityId + "-" + System.currentTimeMillis());
        deleteRecursively(stagingDir);
        if (!stagingDir.mkdirs()) throw new IOException("无法创建导入暂存目录");
        try {
            extractPackageZip(zipFile, prefix, stagingDir);
            if (!hasManifest(stagingDir) || !new File(stagingDir, CONFIG_NAME).isFile()) {
                throw new IOException("整包不完整：缺少清单或 config.json，已取消导入");
            }
            JsonElement parsed = JsonParser.parseString(cleanJson(
                    readText(new File(stagingDir, CONFIG_NAME))));
            if (!parsed.isJsonObject()) throw new IOException("整包 config.json 结构异常，已取消导入");
            // 给导入包清单补 packageId（旧包无此字段），后续互斥/识别按身份走
            JsonObject stagingManifest = readManifest(stagingDir);
            if (stagingManifest != null && getString(stagingManifest, "packageId").isEmpty()) {
                stagingManifest.addProperty("packageId", identityId);
                writeFileAtomic(new File(stagingDir, MANIFEST_NAME),
                        GSON.toJson(stagingManifest).getBytes(StandardCharsets.UTF_8));
            }
            File backupDir = backupDirOf(packageDir);
            boolean hadOld = packageDir.exists();
            deleteGuardedSibling(backupDir, packageDir);
            if (hadOld) {
                if (!packageDir.renameTo(backupDir)) {
                    throw new IOException("旧包备份失败，已保留原包并取消导入");
                }
            }
            if (!stagingDir.renameTo(packageDir)) {
                if (hadOld) backupDir.renameTo(packageDir);
                throw new IOException("导入发布失败，已回滚旧包");
            }
        } catch (IOException e) {
            deleteRecursively(stagingDir);
            throw e;
        }
        invalidateReportCache(packageDir);
        ImportResult result = new ImportResult();
        result.packageDir = packageDir.getAbsolutePath();
        result.configFile = new File(packageDir, CONFIG_NAME).getAbsolutePath();
        result.name = manifestName.isEmpty() ? safe : manifestName;
        result.origin = origin;
        return result;
    }

    private static byte[] readZipEntry(ZipFile zip, ZipEntry entry, long maxBytes) throws IOException {
        try (InputStream input = zip.getInputStream(entry);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16 * 1024];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) throw new IOException("压缩包内文件过大，已取消导入");
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static void extractPackageZip(File zipFile, String prefix, File stagingDir) throws IOException {
        String root = stagingDir.getCanonicalPath();
        long total = 0;
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            byte[] buffer = new byte[16 * 1024];
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (entry.isDirectory() || name.startsWith("__MACOSX/")) continue;
                if (!prefix.isEmpty()) {
                    if (!name.startsWith(prefix)) continue;
                    name = name.substring(prefix.length());
                }
                if (name.isEmpty()) continue;
                if (++count > 5000) throw new IOException("压缩包内文件过多，已取消导入");
                File target = new File(stagingDir, name).getCanonicalFile();
                if (!target.getCanonicalPath().startsWith(root + File.separator)) {
                    throw new IOException("压缩包内含非法路径，已取消导入：" + entry.getName());
                }
                ensureParent(target);
                long written = 0;
                try (OutputStream output = new BufferedOutputStream(new FileOutputStream(target))) {
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        written += read;
                        total += read;
                        if (written > 128L * 1024 * 1024 || total > 512L * 1024 * 1024) {
                            throw new IOException("压缩包解压后过大，已取消导入");
                        }
                        output.write(buffer, 0, read);
                    }
                }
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
        if (obj == null) return "";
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
