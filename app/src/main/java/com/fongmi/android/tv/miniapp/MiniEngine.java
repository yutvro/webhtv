package com.fongmi.android.tv.miniapp;

import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import com.github.catvod.net.OkHttp;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import okhttp3.FormBody;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 海阔规则引擎（第一版）：只执行 js: 型 find_rule / searchFind / detail_find_rule，
 * 提供 fetch / request / setResult / $().lazyRule / MY_URL / MY_PAGE / MY_KEYWORD / input。
 * parseDom / pdfa / pdfh / pd 等选择器解析第一版不做，遇到抛明确提示，不崩溃。
 *
 * QuickJS 上下文只能在创建它的线程使用（见 music/LxHost 同款约束），
 * 故每次执行在专用线程上新建上下文、跑完销毁，规则之间互不污染；
 * lazyRule 的函数源码与参数存令牌表，播放时在新上下文重跑该函数取直链。
 */
public final class MiniEngine {

    private static final String TAG = "MiniEngine";
    public static final String LAZY_PREFIX = "lazy://";
    private static final long RUN_TIMEOUT_SECONDS = 45;
    private static final String DEFAULT_UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final ExecutorService JS = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "mini-js");
        thread.setDaemon(true);
        return thread;
    });

    /** lazy 令牌 -> 待解析函数（进程内有效，播放页解析时取用）。 */
    private static final Map<String, LazyCall> LAZY = new ConcurrentHashMap<>();
    /** getVar/putVar 的进程内存储（按规则 id 隔离）。 */
    private static final Map<String, String> VARS = new ConcurrentHashMap<>();

    private MiniEngine() {
    }

    public static class MiniException extends IOException {
        public MiniException(String message) {
            super(message);
        }
    }

    /** lazyRule 解析结果：直链 + 播放 headers。 */
    public record PlayResult(String url, Map<String, String> headers) {
    }

    private record LazyCall(String ruleId, String fnSource, String argJson, String ua) {
    }

    // ---------- 对外入口（均须在后台线程调用） ----------

    /** 首页/分类：classValue 为空表示规则首页。 */
    public static List<MiniItem> find(MiniRule rule, String classValue, int page) throws IOException {
        String code = requireJs(rule.findRule, "find_rule");
        String myUrl = buildFindUrl(rule, classValue, page);
        return run(rule, code, myUrl, page, "");
    }

    public static List<MiniItem> search(MiniRule rule, String keyword, int page) throws IOException {
        String code = requireJs(rule.searchFind, "searchFind");
        String myUrl = "";
        if (!TextUtils.isEmpty(rule.searchUrl)) {
            myUrl = rule.searchUrl.contains("**")
                    ? rule.searchUrl.replace("**", encode(keyword))
                    : rule.searchUrl;
        }
        return run(rule, code, myUrl, page, keyword == null ? "" : keyword);
    }

    public static List<MiniItem> detail(MiniRule rule, String itemUrl) throws IOException {
        String code = requireJs(rule.detailFindRule, "detail_find_rule");
        return run(rule, code, itemUrl == null ? "" : itemUrl, 1, "");
    }

    /**
     * 解析 lazy:// 令牌为直链。函数返回字符串直链、toast:// 提示，
     * 或 {url, headers} / {urls:[...]} 对象均可。
     */
    public static PlayResult resolveLazy(String lazyUrl) throws IOException {
        String token = lazyUrl == null ? "" : lazyUrl.substring(Math.min(lazyUrl.length(), LAZY_PREFIX.length()));
        LazyCall call = LAZY.get(token);
        if (call == null) throw new MiniException("播放解析已过期，请返回重新打开");
        MiniRule rule = MiniStore.find(call.ruleId());
        String ua = rule != null && !TextUtils.isEmpty(rule.ua) ? rule.ua : call.ua();
        Session session = new Session(call.ruleId(), ua, rule == null ? "" : rule.title);
        String script = prelude(session, "", 1, "")
                + "var __fn = (" + call.fnSource() + ");\n"
                + "var __out = __fn(" + call.argJson() + ");\n"
                + "__miniPlay(JSON.stringify(__out === undefined ? null : __out));\n";
        execute(session, script);
        if (!TextUtils.isEmpty(session.unsupported) && TextUtils.isEmpty(session.playJson)) {
            throw new MiniException(unsupportedMessage(session.unsupported));
        }
        return parsePlay(session, ua);
    }

    // ---------- 执行 ----------

    private static List<MiniItem> run(MiniRule rule, String code, String myUrl, int page, String keyword) throws IOException {
        Session session = new Session(rule.id, rule.ua, rule.title);
        // 包一层函数：允许规则顶层 return，且返回值可作 setResult 的兜底。
        String script = prelude(session, myUrl, page, keyword)
                + "var __ret = (function(){\n" + code + "\n})();\n"
                + "if (__ret !== undefined && __ret !== null) __miniReturn(JSON.stringify(__ret));\n";
        execute(session, script);
        List<MiniItem> items = parseItems(session.resultJson);
        if (items.isEmpty()) items = parseItems(session.returnJson);
        if (items.isEmpty() && !TextUtils.isEmpty(session.unsupported)) {
            throw new MiniException(unsupportedMessage(session.unsupported));
        }
        return items;
    }

    private static void execute(Session session, String script) throws IOException {
        Callable<Void> task = () -> {
            Object ctx = createContext();
            try {
                bindHostFunctions(ctx, session);
                evaluate(ctx, script, "mini-rule.js");
            } finally {
                destroy(ctx);
            }
            return null;
        };
        Future<Void> future = JS.submit(task);
        try {
            future.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new MiniException("规则执行超时，请稍后重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MiniException("规则执行被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (!TextUtils.isEmpty(session.unsupported)) throw new MiniException(unsupportedMessage(session.unsupported));
            String message = rootMessage(cause);
            Log.w(TAG, "规则执行失败: " + message);
            throw new MiniException("规则执行失败：" + message);
        }
    }

    private static List<MiniItem> parseItems(String json) {
        List<MiniItem> items = new ArrayList<>();
        if (TextUtils.isEmpty(json)) return items;
        try {
            JsonElement root = JsonParser.parseString(json);
            JsonArray array = null;
            if (root.isJsonArray()) array = root.getAsJsonArray();
            else if (root.isJsonObject()) {
                JsonElement child = root.getAsJsonObject().get("data");
                if (child != null && child.isJsonArray()) array = child.getAsJsonArray();
            }
            if (array == null) return items;
            for (JsonElement element : array) {
                if (element != null && element.isJsonObject()) {
                    MiniItem item = MiniItem.fromJson(element.getAsJsonObject());
                    if (item != null) items.add(item);
                }
            }
        } catch (Exception ignored) {
        }
        return items;
    }

    private static PlayResult parsePlay(Session session, String ua) throws IOException {
        String json = session.playJson;
        if (TextUtils.isEmpty(json) || "null".equals(json)) throw new MiniException("解析失败");
        JsonElement root;
        try {
            root = JsonParser.parseString(json);
        } catch (Exception e) {
            throw new MiniException("解析失败");
        }
        Map<String, String> headers = new HashMap<>();
        // 播放默认带规则 UA 与解析过程中最后一次 fetch 的 Referer/Cookie（同站直链常靠它放行）。
        if (!TextUtils.isEmpty(ua)) headers.put("User-Agent", ua);
        headers.putAll(session.fetchHeaders);
        String url = "";
        if (root.isJsonPrimitive()) {
            url = root.getAsString().trim();
        } else if (root.isJsonObject()) {
            JsonObject object = root.getAsJsonObject();
            url = string(object, "url");
            if (TextUtils.isEmpty(url)) {
                JsonElement urls = object.get("urls");
                if (urls != null && urls.isJsonArray() && urls.getAsJsonArray().size() > 0) {
                    JsonElement first = urls.getAsJsonArray().get(0);
                    url = first.isJsonPrimitive() ? first.getAsString().trim() : string(first.getAsJsonObject(), "url");
                }
            }
            JsonElement headerElement = object.get("headers");
            if (headerElement != null && headerElement.isJsonObject()) {
                for (Map.Entry<String, JsonElement> entry : headerElement.getAsJsonObject().entrySet()) {
                    if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                        headers.put(entry.getKey(), entry.getValue().getAsString());
                    }
                }
            }
        }
        if (url.startsWith("toast://")) throw new MiniException(url.substring("toast://".length()));
        // 海阔直链可带 #isVideo=true# 之类后缀标记，播放前剥掉。
        int mark = url.indexOf("#isVideo");
        if (mark > 0) url = url.substring(0, mark);
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw new MiniException("解析失败");
        return new PlayResult(url, headers);
    }

    // ---------- 规则代码与 MY_URL ----------

    private static String requireJs(String ruleText, String field) throws IOException {
        String text = ruleText == null ? "" : ruleText.trim();
        if (text.isEmpty() || "*".equals(text)) {
            throw new MiniException("该规则没有 " + field + "，第一版无法打开");
        }
        if (text.startsWith("js:")) return text.substring(3);
        if (text.startsWith("@js:")) return text.substring(4);
        throw new MiniException("第一版只支持 js: 型规则，该规则的 " + field
                + " 是选择器/parseDom 型，后续版本再支持");
    }

    private static String buildFindUrl(MiniRule rule, String classValue, int page) {
        String base = TextUtils.isEmpty(rule.url) ? "hiker://empty##fyclass##fypage" : rule.url;
        String cls = TextUtils.isEmpty(classValue) ? "fyclass" : classValue;
        return base.replace("fyclass", cls).replace("fypage", String.valueOf(Math.max(1, page)));
    }

    private static String unsupportedMessage(String api) {
        return "第一版暂不支持 " + api + " 解析型规则（只支持 js:+fetch+setResult），后续版本再补";
    }

    private static String encode(String text) {
        try {
            return java.net.URLEncoder.encode(text == null ? "" : text, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return text == null ? "" : text;
        }
    }

    // ---------- JS 宿主环境 ----------

    /** 一次执行的会话状态：宿主函数回调写入，执行线程与调用线程经 Future 同步。 */
    private static final class Session {
        final String ruleId;
        final String ua;
        final String title;
        volatile String resultJson = "";
        volatile String returnJson = "";
        volatile String playJson = "";
        volatile String unsupported = "";
        final Map<String, String> fetchHeaders = new ConcurrentHashMap<>();

        Session(String ruleId, String ua, String title) {
            this.ruleId = ruleId == null ? "" : ruleId;
            this.ua = ua == null ? "" : ua;
            this.title = title == null ? "" : title;
        }
    }

    private static String prelude(Session session, String myUrl, int page, String keyword) {
        StringBuilder js = new StringBuilder();
        js.append("var MY_URL = ").append(quote(myUrl)).append(";\n");
        js.append("var MY_PAGE = ").append(Math.max(1, page)).append(";\n");
        js.append("var MY_KEYWORD = ").append(quote(keyword)).append(";\n");
        js.append("var input = MY_URL;\n");
        js.append("var MY_RULE = {title: ").append(quote(session.title)).append(", ua: ").append(quote(session.ua)).append("};\n");
        js.append("function fetch(url, options) {\n");
        js.append("  var r = __miniFetch(String(url), JSON.stringify(options || {}));\n");
        js.append("  if (r && r.indexOf('\\u0001ERR:') === 0) throw new Error(r.substring(5));\n");
        js.append("  return r;\n}\n");
        js.append("var request = fetch;\n");
        js.append("function setResult(items) { __miniResult(JSON.stringify(items || [])); }\n");
        js.append("function $(x) { return { lazyRule: function(fn, arg) {\n");
        js.append("  return '").append(LAZY_PREFIX).append("' + __miniLazy(fn.toString(), JSON.stringify(arg === undefined ? null : arg));\n");
        js.append("} }; }\n");
        js.append("function lazyRule(fn, arg) { return $().lazyRule(fn, arg); }\n");
        // 选择器解析第一版不做：记录后抛错，引擎转成明确提示（规则若自行 catch 并返回结果则不打扰）。
        for (String api : new String[]{"parseDom", "parseDomForHtml", "pdfa", "pdfh", "pd", "require"}) {
            js.append("function ").append(api).append("() { __miniUnsupported('").append(api)
                    .append("'); throw new Error('").append(api).append(" not supported'); }\n");
        }
        js.append("var console = { log: function() { __miniLog(Array.prototype.join.call(arguments, ' ')); },"
                + " warn: function() {}, error: function() {} };\n");
        js.append("function log(msg) { __miniLog(String(msg)); }\n");
        js.append("function getVar(key, def) { var v = __miniGetVar(String(key)); return v === '' ? (def || '') : v; }\n");
        js.append("function putVar(key, value) { __miniPutVar(String(key), String(value)); }\n");
        js.append("function base64Encode(s) { return __miniBase64(true, String(s)); }\n");
        js.append("function base64Decode(s) { return __miniBase64(false, String(s)); }\n");
        js.append("function md5(s) { return __miniMd5(String(s)); }\n");
        return js.toString();
    }

    private interface HostFunction {
        Object call(Object[] args) throws Exception;
    }

    private static void bindHostFunctions(Object ctx, Session session) throws Exception {
        Object global = invoke(ctx, "getGlobalObject");
        Class<?> functionClass = findClass("com.whl.quickjs.wrapper.JSCallFunction", "com.fongmi.quickjs.JSCallFunction");
        bind(global, functionClass, "__miniFetch", args -> {
            try {
                return fetch(session, stringArg(args, 0), stringArg(args, 1));
            } catch (Exception e) {
                // 抛回 JS 让规则自己的 try/catch 兜底（如样本 fetch 失败换镜像）。
                return "\u0001ERR:" + rootMessage(e);
            }
        });
        bind(global, functionClass, "__miniResult", args -> {
            session.resultJson = stringArg(args, 0);
            return null;
        });
        bind(global, functionClass, "__miniReturn", args -> {
            session.returnJson = stringArg(args, 0);
            return null;
        });
        bind(global, functionClass, "__miniPlay", args -> {
            session.playJson = stringArg(args, 0);
            return null;
        });
        bind(global, functionClass, "__miniLazy", args -> {
            String token = UUID.randomUUID().toString().replace("-", "");
            LAZY.put(token, new LazyCall(session.ruleId, stringArg(args, 0), stringArg(args, 1), session.ua));
            return token;
        });
        bind(global, functionClass, "__miniUnsupported", args -> {
            if (TextUtils.isEmpty(session.unsupported)) session.unsupported = stringArg(args, 0);
            return null;
        });
        bind(global, functionClass, "__miniLog", args -> {
            Log.i(TAG, stringArg(args, 0));
            return null;
        });
        bind(global, functionClass, "__miniGetVar", args -> VARS.getOrDefault(session.ruleId + "|" + stringArg(args, 0), ""));
        bind(global, functionClass, "__miniPutVar", args -> {
            VARS.put(session.ruleId + "|" + stringArg(args, 0), stringArg(args, 1));
            return null;
        });
        bind(global, functionClass, "__miniBase64", args -> {
            boolean encode = args.length > 0 && Boolean.TRUE.equals(args[0]);
            String text = stringArg(args, 1);
            return encode
                    ? Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP)
                    : new String(Base64.decode(text, Base64.DEFAULT), StandardCharsets.UTF_8);
        });
        bind(global, functionClass, "__miniMd5", args -> md5(stringArg(args, 0)));
    }

    /** fetch(url, {headers, method, body/data, timeout})：同步返回响应文本。 */
    private static String fetch(Session session, String url, String optionsJson) throws IOException {
        if (TextUtils.isEmpty(url)) throw new IOException("fetch 地址为空");
        JsonObject options = new JsonObject();
        if (!TextUtils.isEmpty(optionsJson)) {
            try {
                JsonElement parsed = JsonParser.parseString(optionsJson);
                if (parsed.isJsonObject()) options = parsed.getAsJsonObject();
            } catch (Exception ignored) {
            }
        }
        Request.Builder builder = new Request.Builder().url(url);
        Map<String, String> headers = new HashMap<>();
        JsonElement headerElement = options.get("headers");
        if (headerElement != null && headerElement.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : headerElement.getAsJsonObject().entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                    headers.put(entry.getKey(), entry.getValue().getAsString());
                }
            }
        }
        if (!hasHeader(headers, "User-Agent")) {
            headers.put("User-Agent", TextUtils.isEmpty(session.ua) ? DEFAULT_UA : session.ua);
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            try {
                builder.header(entry.getKey(), entry.getValue());
            } catch (IllegalArgumentException ignored) {
            }
        }
        // 记住 Referer/Cookie/User-Agent，lazy 解析出直链后带给播放器。
        for (String name : new String[]{"Referer", "Cookie", "User-Agent"}) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (name.equalsIgnoreCase(entry.getKey())) session.fetchHeaders.put(name, entry.getValue());
            }
        }
        String method = string(options, "method");
        if (method.isEmpty()) method = "GET";
        RequestBody body = requestBody(options, headers);
        if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method)) {
            builder.method(method.toUpperCase(Locale.ROOT), body == null ? RequestBody.create(new byte[0]) : body);
        } else if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            builder.method(method.toUpperCase(Locale.ROOT), body);
        }
        long timeout = 15000;
        try {
            JsonElement timeoutElement = options.get("timeout");
            if (timeoutElement != null && timeoutElement.isJsonPrimitive()) {
                long value = timeoutElement.getAsLong();
                if (value > 0) timeout = Math.min(value, 30000);
            }
        } catch (Exception ignored) {
        }
        try (Response response = OkHttp.client(timeout).newCall(builder.build()).execute()) {
            return response.body() == null ? "" : response.body().string();
        }
    }

    private static RequestBody requestBody(JsonObject options, Map<String, String> headers) {
        JsonElement body = options.get("body");
        if (body == null || body.isJsonNull()) body = options.get("data");
        if (body == null || body.isJsonNull()) return null;
        if (body.isJsonObject()) {
            // 对象体：带 JSON Content-Type 时发 JSON，否则按表单发（海阔 fetch 常见写法）。
            String contentType = "";
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if ("Content-Type".equalsIgnoreCase(entry.getKey())) contentType = entry.getValue();
            }
            if (contentType.toLowerCase(Locale.ROOT).contains("json")) {
                return RequestBody.create(body.toString(), MediaType.parse("application/json; charset=utf-8"));
            }
            FormBody.Builder form = new FormBody.Builder();
            for (Map.Entry<String, JsonElement> entry : body.getAsJsonObject().entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                    form.add(entry.getKey(), entry.getValue().getAsString());
                }
            }
            return form.build();
        }
        String text = body.isJsonPrimitive() ? body.getAsString() : body.toString();
        String contentType = "application/x-www-form-urlencoded; charset=utf-8";
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if ("Content-Type".equalsIgnoreCase(entry.getKey())) contentType = entry.getValue();
        }
        MediaType mediaType = MediaType.parse(contentType);
        return RequestBody.create(text, mediaType == null ? MediaType.parse("text/plain; charset=utf-8") : mediaType);
    }

    private static boolean hasHeader(Map<String, String> headers, String name) {
        for (String key : headers.keySet()) if (name.equalsIgnoreCase(key)) return true;
        return false;
    }

    // ---------- QuickJS 反射适配（与 LxHost 同款，避免直接依赖封装类名） ----------

    private static Object createContext() throws Exception {
        initNative();
        Class<?> contextClass = findClass("com.whl.quickjs.wrapper.QuickJSContext", "com.fongmi.quickjs.QuickJSContext");
        return contextClass.getMethod("create").invoke(null);
    }

    private static void initNative() {
        for (String name : new String[]{"com.whl.quickjs.android.QuickJSLoader", "com.fongmi.quickjs.QuickJSLoader"}) {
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
            if ("setProperty".equals(method.getName()) && method.getParameterCount() == 2
                    && method.getParameterTypes()[1].isAssignableFrom(functionClass)) {
                setter = method;
                break;
            }
        }
        if (setter == null) throw new NoSuchMethodException("QuickJS 全局函数绑定不可用");
        setter.invoke(global, name, callback);
    }

    private static Object evaluate(Object ctx, String script, String name) throws Exception {
        try {
            return ctx.getClass().getMethod("evaluate", String.class, String.class).invoke(ctx, script, name);
        } catch (NoSuchMethodException e) {
            return ctx.getClass().getMethod("evaluate", String.class).invoke(ctx, script);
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

    private static void destroy(Object ctx) {
        try {
            invoke(ctx, "destroy");
        } catch (Throwable ignored) {
            try {
                invoke(ctx, "close");
            } catch (Throwable ignoredAgain) {
            }
        }
    }

    // ---------- 小工具 ----------

    private static String quote(String text) {
        String value = text == null ? "" : text;
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'")
                .replace("\n", "\\n").replace("\r", "\\r") + "'";
    }

    private static String string(JsonObject object, String key) {
        if (object == null) return "";
        JsonElement element = object.get(key);
        return element == null || element.isJsonNull() || !element.isJsonPrimitive() ? "" : element.getAsString();
    }

    private static String stringArg(Object[] args, int index) {
        return index < args.length && args[index] != null ? String.valueOf(args[index]) : "";
    }

    private static String md5(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder builder = new StringBuilder();
        for (byte value : digest) builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return builder.toString();
    }

    private static String rootMessage(Throwable error) {
        Throwable cause = error;
        while (cause != null && cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        if (cause == null) return "未知错误";
        return TextUtils.isEmpty(cause.getMessage()) ? cause.getClass().getSimpleName() : cause.getMessage();
    }
}
