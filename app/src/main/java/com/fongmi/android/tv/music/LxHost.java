package com.fongmi.android.tv.music;

import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Prefers;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.FormBody;
import okhttp3.Headers;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 洛雪音源宿主：在独立 QuickJS 上下文中运行用户导入的脚本。
 * 通过反射适配 webhtv 现有 QuickJS 封装，避免触碰 JS 视频爬虫路径。
 */
public final class LxHost {

    private static final String TAG = "LxHost";
    private static final Object LOCK = new Object();
    private static final ScheduledExecutorService TIMERS = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "lx-timers");
        thread.setDaemon(true);
        return thread;
    });
    /**
     * QuickJS 上下文只能在创建它的线程上使用（跨线程调用直接抛
     * "Must be call same thread in QuickJSContext.create!"）。所以上下文的创建、
     * 全部 evaluate（预加载 / 用户脚本 / 分发 / 网络回调 / 定时器）和销毁
     * 一律收敛到这条专用单线程，调用方线程只等待结果。
     */
    private static final ExecutorService JS = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "lx-js");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile Object context;
    private static String loadedSourceId;
    private static volatile JsonObject inited;
    private static volatile CountDownLatch initedLatch;
    private static final Map<Integer, Call> calls = new ConcurrentHashMap<>();
    private static final Map<Integer, ScheduledFuture<?>> timers = new ConcurrentHashMap<>();
    private static final Map<Integer, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
    private static int nextDispatchId;

    private LxHost() {
    }

    public static void reset() {
        synchronized (LOCK) {
            closeLocked();
        }
    }

    /** 音质偏好：auto/128k/320k/flac/flac24bit，默认 auto（按内置顺序尝试）。 */
    public static String qualityPreference() {
        return Prefers.getString("music_quality", "auto");
    }

    public static void setQualityPreference(String quality) {
        Prefers.put("music_quality", TextUtils.isEmpty(quality) ? "auto" : quality);
    }

    /** 一次洛雪解析命中：直链 + 尝试键（源+音质），播放器报错时靠尝试键排除这一路再换。 */
    public static final class Attempt {
        public final String url;
        public final String key;

        Attempt(String url, String key) {
            this.url = url;
            this.key = key;
        }
    }

    /** 洛雪总解析预算：多源多音质逐个试也不能把一首歌拖到分钟级无声等待。 */
    private static final long RESOLVE_BUDGET_MS = 40_000;

    /**
     * 解析播放地址：按顺序尝试全部已导入音源（当前激活源优先，其余按列表顺序）。
     * 某个源加载失败、未声明该平台或解析失败（包括后端域名失效这类网络错误）
     * 就自动换下一个源；全部失败才抛错，并汇总每个源的失败原因。
     * 成功解析的源设为激活源，后续歌曲直接用能用的源。
     */
    public static String resolve(MusicTrack track) throws IOException {
        return resolveAttempt(track, Collections.emptySet()).url;
    }

    /**
     * 带排除集的解析（播放器 Source error 后自动换源/换音质用）：
     * excludedAttempts 里的「源+音质」组合不再重试，其余源/音质照常逐个试。
     * 解析返回空/无效地址同样视为该路失败，继续换下一路，不直接报错停住。
     */
    public static Attempt resolveAttempt(MusicTrack track, Set<String> excludedAttempts) throws IOException {
        if (track == null || TextUtils.isEmpty(track.id)) throw new IOException("歌曲信息无效");
        if (!MusicSourceManager.hasSources()) throw new IOException("未导入音源，请先导入洛雪音源脚本");
        // 只用启用列表容灾（激活源在前）；全部停用时明确提示，不悄悄用停用的源。
        List<MusicSource> ordered = MusicSourceManager.enabledSources();
        if (ordered.isEmpty()) throw new IOException("洛雪音源已全部停用，请先在音源管理中启用");
        Set<String> excluded = excludedAttempts == null ? Collections.emptySet() : excludedAttempts;
        MusicSource active = MusicSourceManager.getActive();
        String platform = platformOf(track);
        // 单次分发超时：多源 18 秒、单源 25 秒；再叠加总预算封顶（见 RESOLVE_BUDGET_MS），
        // 避免死源×多音质把整首歌拖太久（旧值 40/60 秒且无总预算，最坏数分钟）。
        long dispatchTimeoutSeconds = ordered.size() > 1 ? 18 : 25;
        long deadline = System.currentTimeMillis() + RESOLVE_BUDGET_MS;
        List<String> failures = new ArrayList<>();
        for (MusicSource source : ordered) {
            if (System.currentTimeMillis() > deadline) {
                failures.add("解析超时，已停止继续尝试其它音源");
                break;
            }
            try {
                Attempt attempt = resolveWithSource(source, track, platform, dispatchTimeoutSeconds, excluded, deadline);
                if (active == null || !source.id.equals(active.id)) {
                    // 设为激活源：数据源弹窗能看到变化，后续歌曲优先用这个能用的源。
                    // setActive 会 reset 已加载上下文，下一首歌会重载一次该源，之后走缓存。
                    MusicSourceManager.setActive(source.id);
                }
                return attempt;
            } catch (IOException e) {
                Log.w(TAG, "音源解析失败，尝试下一个：" + source.displayName() + "：" + e.getMessage());
                failures.add(source.displayName() + "：" + e.getMessage());
            }
        }
        if (failures.size() == 1) throw new IOException("音源解析失败：" + failures.get(0));
        throw new IOException("全部音源解析失败（" + String.join("；", failures) + "），请导入其它音源");
    }

    /** 尝试键口径：lx|平台|歌曲id|音源id|音质，MusicService 排除集与此一致。 */
    static String attemptKey(MusicTrack track, String sourceId, String quality) {
        return "lx|" + platformOf(track) + "|" + track.id + "|" + sourceId + "|" + quality;
    }

    /** 用单个音源解析；失败抛 IOException，原因不带源名前缀，由调用方汇总。 */
    private static Attempt resolveWithSource(MusicSource source, MusicTrack track, String platform,
                                             long dispatchTimeoutSeconds, Set<String> excluded,
                                             long deadline) throws IOException {
        ensureLoaded(source);
        synchronized (LOCK) {
            JsonObject sources = object(inited, "sources");
            if (sources == null || !sources.has(platform)) {
                throw new IOException("不支持" + platformName(platform));
            }
        }
        List<String> qualities = qualities(platform);
        if (qualities.isEmpty()) throw new IOException("不支持" + platformName(platform) + "或未声明可用音质");
        IOException last = null;
        boolean anyTried = false;
        for (String quality : qualities) {
            String key = attemptKey(track, source.id, quality);
            if (excluded.contains(key)) continue;
            if (System.currentTimeMillis() > deadline) {
                last = new IOException("解析超时");
                break;
            }
            anyTried = true;
            try {
                String url = normalizeUrl(dispatch(track, quality, dispatchTimeoutSeconds));
                if (url != null) return new Attempt(url, key);
                last = new IOException("返回了无效的播放地址");
            } catch (IOException e) {
                last = e;
                // 后端连不上（域名失效/超时/连接失败）时换音质也没用，直接换下一个源，
                // 不要在死源上把每个音质都等一遍。
                if (isBackendUnreachable(e)) break;
            }
        }
        if (!anyTried && last == null) throw new IOException("该音源的音质已全部尝试过");
        throw last == null ? new IOException("解析失败") : last;
    }

    /** 地址归一化：去首尾空白、协议相对地址补 https、空格编码；非 http(s)/data-m3u8 或含控制符/尖括号视为无效返回 null。 */
    static String normalizeUrl(String url) {
        if (url == null) return null;
        String trimmed = url.trim();
        if (trimmed.startsWith("//")) trimmed = "https:" + trimmed;
        boolean playable = trimmed.startsWith("http://") || trimmed.startsWith("https://")
                || trimmed.startsWith("data:application/vnd.apple.mpegurl")
                || trimmed.startsWith("data:application/x-mpegurl");
        if (!playable) return null;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < ' ' || c == '<' || c == '>' || c == '"') return null;
        }
        return trimmed.replace(" ", "%20");
    }

    /** 是否后端不可达类错误：这类错误与音质无关，继续尝试其它音质只会白等。 */
    private static boolean isBackendUnreachable(IOException e) {
        String text = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return text.contains("unable to resolve host")
                || text.contains("no address associated")
                || text.contains("failed to connect")
                || text.contains("connection refused")
                || text.contains("timed out")
                || text.contains("timeout");
    }

    private static void ensureLoaded(MusicSource source) throws IOException {
        CountDownLatch latch;
        String script;
        synchronized (LOCK) {
            if (context != null && source.id.equals(loadedSourceId) && inited != null) return;
            closeLocked();
            script = MusicSourceManager.readScript(source);
            initedLatch = new CountDownLatch(1);
            latch = initedLatch;
        }
        try {
            // 上下文创建 + 全部 evaluate 必须在 JS 专用线程（见 JS 注释）。
            callJs(() -> {
                Object ctx = createContext();
                context = ctx;
                bindHostFunctions(ctx);
                evaluate(ctx, readPreload(), "lx-preload.js");
                // 洛雪脚本初始化时会读 lx.currentScriptInfo.version 等元数据，必须在运行用户脚本前注入，
                // 否则混淆脚本会因 currentScriptInfo 为 undefined 直接抛错。
                evaluate(ctx, "globalThis.lx.currentScriptInfo = " + currentScriptInfoJson(source, script) + ";", "lx-script-info.js");
                evaluate(ctx, script, source.fileName);
                return null;
            });
        } catch (IOException e) {
            synchronized (LOCK) {
                closeLocked();
            }
            throw e;
        } catch (Throwable e) {
            synchronized (LOCK) {
                closeLocked();
            }
            throw new IOException("加载失败：" + message(e), e);
        }
        // 多数音源是异步初始化（先联网拉配置再 send inited）。等待时必须释放 LOCK，
        // 否则网络/定时器回调拿不到锁、无法把结果送回 JS，inited 永远不会到。
        boolean ready;
        try {
            ready = latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ready = false;
        }
        synchronized (LOCK) {
            if (!ready || inited == null) {
                closeLocked();
                throw new IOException("未完成初始化，可能已失效");
            }
            JsonObject sources = object(inited, "sources");
            if (sources == null || sources.size() == 0) {
                closeLocked();
                throw new IOException("未声明任何平台");
            }
            loadedSourceId = source.id;
        }
    }

    private static String currentScriptInfoJson(MusicSource source, String script) {
        JsonObject info = new JsonObject();
        info.addProperty("name", source.name == null ? "" : source.name);
        info.addProperty("description", source.description == null ? "" : source.description);
        info.addProperty("version", source.version == null || source.version.isEmpty() ? "1" : source.version);
        info.addProperty("author", source.author == null ? "" : source.author);
        info.addProperty("homepage", source.homepage == null ? "" : source.homepage);
        info.addProperty("rawScript", script == null ? "" : script);
        return info.toString();
    }

    private static String dispatch(MusicTrack track, String quality, long timeoutSeconds) throws IOException {
        int id;
        CompletableFuture<String> future = new CompletableFuture<>();
        Object ctx;
        String payloadJson;
        synchronized (LOCK) {
            ctx = context;
            if (ctx == null) throw new IOException("音源未加载");
            id = ++nextDispatchId;
            pending.put(id, future);
            JsonObject payload = new JsonObject();
            payload.addProperty("source", platformOf(track));
            payload.addProperty("action", "musicUrl");
            JsonObject info = new JsonObject();
            info.addProperty("type", quality);
            info.add("musicInfo", musicInfo(track));
            payload.add("info", info);
            payloadJson = payload.toString();
        }
        // evaluate 必须在 JS 专用线程；失败直接异常完成 future，不要让调用方等满超时。
        JS.execute(() -> {
            if (context != ctx) {
                future.completeExceptionally(new IOException("音源已切换"));
                return;
            }
            try {
                evaluate(ctx, "__lxDispatch(" + id + "," + quote(payloadJson) + ")", "lx-dispatch.js");
            } catch (Throwable e) {
                future.completeExceptionally(e instanceof Exception ? (Exception) e : new IOException(message(e), e));
            }
        });
        try {
            String result = future.get(timeoutSeconds, TimeUnit.SECONDS);
            JsonElement element = JsonParser.parseString(result);
            if (element.isJsonPrimitive()) return element.getAsString();
            if (element.isJsonObject()) {
                JsonObject object = element.getAsJsonObject();
                String url = string(object, "url");
                if (!url.isEmpty()) return url;
            }
            throw new IOException("音源没有返回播放地址");
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(message(e), e);
        } finally {
            pending.remove(id);
        }
    }

    private static JsonObject musicInfo(MusicTrack track) {
        JsonObject info = new JsonObject();
        info.addProperty("name", track.name);
        info.addProperty("singer", track.singer);
        info.addProperty("source", platformOf(track));
        info.addProperty("songmid", track.id);
        info.addProperty("id", track.id);
        // 酷狗脚本取 hash、咪咕脚本取 copyrightId；元数据层没给时用 id 兜底，避免脚本读到空值。
        info.addProperty("hash", TextUtils.isEmpty(track.hash) ? track.id : track.hash);
        info.addProperty("copyrightId", TextUtils.isEmpty(track.copyrightId) ? track.id : track.copyrightId);
        info.addProperty("img", track.cover);
        info.addProperty("albumName", track.album);
        info.addProperty("albumId", track.albumId);
        info.addProperty("interval", formatDuration(track.durationMs));
        JsonArray types = new JsonArray();
        JsonObject typeMap = new JsonObject();
        for (String quality : Arrays.asList("128k", "320k", "flac", "flac24bit")) {
            JsonObject item = new JsonObject();
            item.addProperty("type", quality);
            item.addProperty("size", "");
            types.add(item);
            typeMap.add(quality, item.deepCopy());
        }
        info.add("types", types);
        info.add("_types", typeMap);
        info.add("typeUrl", new JsonObject());
        return info;
    }

    private static List<String> qualities(String platform) {
        List<String> declared = new ArrayList<>();
        synchronized (LOCK) {
            JsonObject sources = object(inited, "sources");
            JsonObject declaredSource = object(sources, platform);
            JsonArray array = declaredSource == null ? null : array(declaredSource, "qualitys");
            if (array == null && declaredSource != null) array = array(declaredSource, "qualities");
            if (array != null) for (JsonElement element : array) declared.add(element.getAsString());
        }
        List<String> preferred = Arrays.asList("320k", "flac", "128k", "flac24bit");
        List<String> result = new ArrayList<>();
        for (String quality : preferred) if (declared.contains(quality)) result.add(quality);
        for (String quality : declared) if (!result.contains(quality)) result.add(quality);
        // 用户选了具体音质且音源声明了它：排到第一位先试，其余顺序不变作兜底。
        String chosen = qualityPreference();
        if (!"auto".equals(chosen) && result.remove(chosen)) result.add(0, chosen);
        return result;
    }

    /** 歌曲所属平台（洛雪 source id）；旧数据没写 source 时按网易云处理。 */
    private static String platformOf(MusicTrack track) {
        return track == null || TextUtils.isEmpty(track.source) ? "wy" : track.source;
    }

    private static String platformName(String platform) {
        if (platform == null) return "";
        return switch (platform) {
            case "wy" -> "网易云";
            case "tx" -> "QQ音乐";
            case "kw" -> "酷我";
            case "kg" -> "酷狗";
            case "mg" -> "咪咕";
            default -> platform;
        };
    }

    private static Object createContext() throws Exception {
        initNative();
        Class<?> contextClass = findClass("com.whl.quickjs.wrapper.QuickJSContext", "com.fongmi.quickjs.QuickJSContext");
        Method create = contextClass.getMethod("create");
        return create.invoke(null);
    }

    private static void initNative() {
        for (String name : Arrays.asList("com.whl.quickjs.android.QuickJSLoader", "com.fongmi.quickjs.QuickJSLoader")) {
            try {
                Class.forName(name).getMethod("init").invoke(null);
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    private static Class<?> findClass(String... names) throws ClassNotFoundException {
        for (String name : names) {
            try {
                return Class.forName(name);
            } catch (ClassNotFoundException ignored) {
            }
        }
        throw new ClassNotFoundException("QuickJS 上下文不可用");
    }

    private static void bindHostFunctions(Object ctx) throws Exception {
        Object global = invoke(ctx, "getGlobalObject");
        Class<?> functionClass = findClass("com.whl.quickjs.wrapper.JSCallFunction", "com.fongmi.quickjs.JSCallFunction");
        bind(global, functionClass, "__lxSend", args -> {
            onSend(stringArg(args, 0), stringArg(args, 1));
            return null;
        });
        bind(global, functionClass, "__lxRequest", args -> {
            request(intArg(args, 0), stringArg(args, 1), stringArg(args, 2));
            return null;
        });
        bind(global, functionClass, "__lxCancelRequest", args -> {
            Call call = calls.remove(intArg(args, 0));
            if (call != null) call.cancel();
            return null;
        });
        bind(global, functionClass, "__lxResolve", args -> {
            CompletableFuture<String> future = pending.remove(intArg(args, 0));
            if (future != null) future.complete(stringArg(args, 1));
            return null;
        });
        bind(global, functionClass, "__lxReject", args -> {
            CompletableFuture<String> future = pending.remove(intArg(args, 0));
            if (future != null) future.completeExceptionally(new IOException(stringArg(args, 1)));
            return null;
        });
        bind(global, functionClass, "__lxLog", args -> {
            Log.i(TAG, stringArg(args, 0) + ": " + stringArg(args, 1));
            return null;
        });
        bind(global, functionClass, "__lxSetTimeout", args -> {
            setTimer(intArg(args, 0), longArg(args, 1), booleanArg(args, 2));
            return null;
        });
        bind(global, functionClass, "__lxClearTimeout", args -> {
            ScheduledFuture<?> future = timers.remove(intArg(args, 0));
            if (future != null) future.cancel(false);
            return null;
        });
        bind(global, functionClass, "__lxMd5", args -> md5(stringArg(args, 0)));
        bind(global, functionClass, "__lxAes", args -> aes(booleanArg(args, 0), stringArg(args, 1), stringArg(args, 2), stringArg(args, 3), stringArg(args, 4)));
        bind(global, functionClass, "__lxRandomBytes", args -> {
            byte[] bytes = new byte[Math.max(0, Math.min(4096, intArg(args, 0)))];
            new SecureRandom().nextBytes(bytes);
            return Base64.encodeToString(bytes, Base64.NO_WRAP);
        });
    }

    private interface HostFunction {
        Object call(Object[] args) throws Exception;
    }

    private static void bind(Object global, Class<?> functionClass, String name, HostFunction function) throws Exception {
        InvocationHandler handler = (proxy, method, args) -> {
            if ("call".equals(method.getName())) {
                Object[] values = args != null && args.length == 1 && args[0] instanceof Object[] ? (Object[]) args[0] : args;
                return function.call(values == null ? new Object[0] : values);
            }
            if ("toString".equals(method.getName())) return name;
            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
            if ("equals".equals(method.getName())) return proxy == (args == null ? null : args[0]);
            return null;
        };
        Object callback = Proxy.newProxyInstance(functionClass.getClassLoader(), new Class<?>[]{functionClass}, handler);
        Method setter = null;
        for (Method method : global.getClass().getMethods()) {
            if ("setProperty".equals(method.getName()) && method.getParameterCount() == 2 && method.getParameterTypes()[1].isAssignableFrom(functionClass)) {
                setter = method;
                break;
            }
        }
        if (setter == null) throw new NoSuchMethodException("QuickJS 全局函数绑定不可用");
        setter.invoke(global, name, callback);
    }

    private static void onSend(String event, String json) {
        if (!"inited".equals(event)) return;
        try {
            inited = JsonParser.parseString(json).getAsJsonObject();
        } catch (Exception e) {
            inited = null;
        }
        CountDownLatch latch = initedLatch;
        if (latch != null) latch.countDown();
    }

    private static void request(int id, String url, String optionsJson) {
        try {
            JsonObject options = TextUtils.isEmpty(optionsJson) ? new JsonObject() : JsonParser.parseString(optionsJson).getAsJsonObject();
            String method = string(options, "method");
            if (method.isEmpty()) method = "GET";
            Request.Builder builder = new Request.Builder().url(url);
            JsonObject headers = object(options, "headers");
            if (headers != null) {
                for (Map.Entry<String, JsonElement> entry : headers.entrySet()) {
                    if (!entry.getValue().isJsonNull()) builder.header(entry.getKey(), entry.getValue().getAsString());
                }
            }
            RequestBody body = requestBody(options);
            if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method)) {
                builder.method(method.toUpperCase(Locale.ROOT), body == null ? RequestBody.create(new byte[0]) : body);
            } else if (!"GET".equalsIgnoreCase(method)) {
                builder.method(method.toUpperCase(Locale.ROOT), body);
            }
            long timeout = longValue(options, "timeout");
            Call call = OkHttp.client(timeout > 0 ? timeout : 60000).newCall(builder.build());
            calls.put(id, call);
            call.enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    calls.remove(id);
                    requestDone(id, e.getMessage(), null);
                }

                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    calls.remove(id);
                    String text = response.body() == null ? "" : response.body().string();
                    JsonObject result = new JsonObject();
                    result.addProperty("statusCode", response.code());
                    result.addProperty("statusMessage", response.message());
                    JsonObject responseHeaders = new JsonObject();
                    Headers headers = response.headers();
                    for (int i = 0; i < headers.size(); i++) responseHeaders.addProperty(headers.name(i).toLowerCase(Locale.ROOT), headers.value(i));
                    result.add("headers", responseHeaders);
                    try {
                        result.add("body", JsonParser.parseString(text));
                    } catch (Exception e) {
                        result.addProperty("body", text);
                    }
                    requestDone(id, null, result.toString());
                }
            });
        } catch (Exception e) {
            requestDone(id, e.getMessage(), null);
        }
    }

    private static RequestBody requestBody(JsonObject options) {
        JsonElement form = options.get("form");
        if (form != null && form.isJsonObject()) {
            FormBody.Builder builder = new FormBody.Builder();
            for (Map.Entry<String, JsonElement> entry : form.getAsJsonObject().entrySet()) builder.add(entry.getKey(), entry.getValue().getAsString());
            return builder.build();
        }
        JsonElement body = options.get("body");
        if (body == null || body.isJsonNull()) return null;
        String contentType = "application/json; charset=utf-8";
        JsonObject headers = object(options, "headers");
        if (headers != null) {
            for (Map.Entry<String, JsonElement> entry : headers.entrySet()) {
                if ("content-type".equalsIgnoreCase(entry.getKey())) contentType = entry.getValue().getAsString();
            }
        }
        String text = body.isJsonPrimitive() ? body.getAsString() : body.toString();
        return RequestBody.create(text, MediaType.parse(contentType));
    }

    private static void requestDone(int id, String error, String responseJson) {
        // OkHttp 回调在网络线程，必须转到 JS 专用线程再 evaluate。
        postEvaluate(context, "__lxRequestDone(" + id + "," + quote(error == null ? "" : error) + "," + quote(responseJson == null ? "null" : responseJson) + ")", "lx-request.js", "音源网络回调失败");
    }

    private static void setTimer(int id, long delay, boolean repeat) {
        ScheduledFuture<?> old = timers.remove(id);
        if (old != null) old.cancel(false);
        Runnable task = () -> {
            postEvaluate(context, "__lxFireTimer(" + id + ")", "lx-timer.js", "音源定时器失败");
            if (!repeat) timers.remove(id);
        };
        ScheduledFuture<?> future = repeat ? TIMERS.scheduleAtFixedRate(task, delay, Math.max(1, delay), TimeUnit.MILLISECONDS) : TIMERS.schedule(task, delay, TimeUnit.MILLISECONDS);
        timers.put(id, future);
    }

    private static Object evaluate(Object ctx, String script, String name) throws Exception {
        try {
            Method method = ctx.getClass().getMethod("evaluate", String.class, String.class);
            return method.invoke(ctx, script, name);
        } catch (NoSuchMethodException e) {
            Method method = ctx.getClass().getMethod("evaluate", String.class);
            return method.invoke(ctx, script);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException(cause.getMessage(), cause);
        }
    }

    private static Object invoke(Object target, String name) throws Exception {
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException(cause.getMessage(), cause);
        }
    }

    /** 调用方须持有 LOCK。上下文销毁转到 JS 专用线程（跨线程 destroy 同样会抛线程错误）。 */
    private static void closeLocked() {
        for (Call call : calls.values()) call.cancel();
        calls.clear();
        for (ScheduledFuture<?> future : timers.values()) future.cancel(false);
        timers.clear();
        for (CompletableFuture<String> future : pending.values()) future.completeExceptionally(new IOException("音源已切换"));
        pending.clear();
        Object ctx = context;
        context = null;
        loadedSourceId = null;
        inited = null;
        if (ctx != null) {
            JS.execute(() -> {
                try {
                    invoke(ctx, "destroy");
                } catch (Throwable ignored) {
                    try {
                        invoke(ctx, "close");
                    } catch (Throwable ignoredAgain) {
                    }
                }
            });
        }
    }

    /** 在 JS 专用线程执行并等待结果，异常原样抛回调用方。 */
    private static <T> T callJs(Callable<T> task) throws Exception {
        try {
            return JS.submit(task).get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException(cause.getMessage(), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("音源加载被中断", e);
        }
    }

    /** 把一段 JS 投递到专用线程执行；上下文已切换 / 已销毁时直接跳过。 */
    private static void postEvaluate(Object ctx, String script, String name, String failLog) {
        if (ctx == null) return;
        JS.execute(() -> {
            if (context != ctx) return;
            try {
                evaluate(ctx, script, name);
            } catch (Throwable e) {
                Log.w(TAG, failLog, e);
            }
        });
    }

    private static String readPreload() throws IOException {
        try (InputStream input = App.get().getAssets().open("music/lx-preload.js")) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String md5(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder builder = new StringBuilder();
        for (byte value : digest) builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return builder.toString();
    }

    private static String aes(boolean encrypt, String dataBase64, String mode, String keyBase64, String ivBase64) throws Exception {
        byte[] data = Base64.decode(dataBase64, Base64.DEFAULT);
        byte[] key = Base64.decode(keyBase64, Base64.DEFAULT);
        byte[] iv = TextUtils.isEmpty(ivBase64) ? new byte[0] : Base64.decode(ivBase64, Base64.DEFAULT);
        boolean cbc = mode != null && mode.toLowerCase(Locale.ROOT).contains("cbc");
        Cipher cipher = Cipher.getInstance(cbc ? "AES/CBC/PKCS5Padding" : "AES/ECB/PKCS5Padding");
        SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
        if (cbc) cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, keySpec, new IvParameterSpec(iv));
        else cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, keySpec);
        return Base64.encodeToString(cipher.doFinal(data), Base64.NO_WRAP);
    }

    private static String quote(String text) {
        return "'" + text.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r") + "'";
    }

    private static String formatDuration(long durationMs) {
        long seconds = Math.max(0, durationMs / 1000);
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private static JsonObject object(JsonObject parent, String key) {
        if (parent == null) return null;
        JsonElement element = parent.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static JsonArray array(JsonObject parent, String key) {
        if (parent == null) return null;
        JsonElement element = parent.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : null;
    }

    private static String string(JsonObject object, String key) {
        if (object == null) return "";
        JsonElement element = object.get(key);
        return element == null || element.isJsonNull() ? "" : element.getAsString();
    }

    private static long longValue(JsonObject object, String key) {
        try {
            JsonElement element = object == null ? null : object.get(key);
            return element == null || element.isJsonNull() ? 0 : element.getAsLong();
        } catch (Exception e) {
            return 0;
        }
    }

    private static String stringArg(Object[] args, int index) {
        return index < args.length && args[index] != null ? String.valueOf(args[index]) : "";
    }

    private static int intArg(Object[] args, int index) {
        return index < args.length && args[index] instanceof Number ? ((Number) args[index]).intValue() : 0;
    }

    private static long longArg(Object[] args, int index) {
        return index < args.length && args[index] instanceof Number ? ((Number) args[index]).longValue() : 0;
    }

    private static boolean booleanArg(Object[] args, int index) {
        return index < args.length && args[index] instanceof Boolean && (Boolean) args[index];
    }

    private static String message(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return TextUtils.isEmpty(cause.getMessage()) ? cause.getClass().getSimpleName() : cause.getMessage();
    }
}
