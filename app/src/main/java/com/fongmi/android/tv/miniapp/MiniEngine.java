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
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
import okhttp3.Headers;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 海阔规则引擎：js: 型与选择器分号型 find/search/detail 规则均可执行。
 * JS 宿主提供 fetch/fetchPC/fetchCookie/batchFetch/request、setResult/setPreResult、
 * parseDom/parseDomForArray/parseDomForHtml/pdfa/pdfh/pd/xpath、$().lazyRule/confirm/select/toast、
 * MY_* 全套变量、getVar/putVar、base64/md5/log/require；preRule 在每次执行前注入同一上下文。
 * 选择器型规则走 MiniDom（工程无 jsoup 依赖，自写轻量 DOM）。
 *
 * QuickJS 上下文只能在创建它的线程使用（见 music/LxHost 同款约束），
 * 故每次执行在专用线程上新建上下文、跑完销毁，规则之间互不污染；
 * lazyRule 的函数源码与参数存令牌表，播放时在新上下文重跑该函数取直链。
 * 单次执行 20 秒熔断（纯 JS 死循环时线程可能滞留，见 execute 注释）。
 * 引擎层不做成人过滤（UI 层已有），不绕过。
 */
public final class MiniEngine {

    private static final String TAG = "MiniEngine";
    public static final String LAZY_PREFIX = "lazy://";
    private static final long RUN_TIMEOUT_SECONDS = 20;
    public static final String MOBILE_UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    public static final String PC_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final String DEFAULT_UA = MOBILE_UA;

    private static final ExecutorService JS = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "mini-js");
        thread.setDaemon(true);
        return thread;
    });

    /** lazy 令牌 -> 待解析函数（进程内有效，播放页解析时取用）。 */
    private static final Map<String, LazyCall> LAZY = new ConcurrentHashMap<>();
    /** getVar/putVar 的进程内存储（按规则 id 隔离）。 */
    private static final Map<String, String> VARS = new ConcurrentHashMap<>();
    /** Cookie 自动存带：ruleId|host -> name=value 表。 */
    private static final Map<String, Map<String, String>> COOKIES = new ConcurrentHashMap<>();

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

    /** kind: lazy/confirm/select/rule；baseUrl 为 $(url) 的入参（fn 内 input/MY_URL）。 */
    private record LazyCall(String ruleId, String kind, String baseUrl, String fnSource, String argJson, String ua) {
    }

    /** 一次执行的上下文变量（MY_* 来源）。 */
    private static final class Ctx {
        String myUrl = "";
        int page = 1;
        String keyword = "";
        String classValue = "";
        String className = "";
        String sortValue = "";
        String areaValue = "";
        String yearValue = "";
        String itemTitle = "";
        String defaultColType = "";
    }

    // ---------- 对外入口（均须在后台线程调用） ----------

    /** 首页/分类：classValue 为空表示规则首页。 */
    public static List<MiniItem> find(MiniRule rule, String classValue, int page) throws IOException {
        return find(rule, classValue, page, "", "", "");
    }

    /** 首页/分类 + 排序/地区/年份筛选值（sort_url/area_url/year_url 的值，空=首项）。 */
    public static List<MiniItem> find(MiniRule rule, String classValue, int page,
                                      String sortValue, String areaValue, String yearValue) throws IOException {
        Ctx ctx = new Ctx();
        ctx.page = Math.max(1, page);
        ctx.classValue = classValue == null ? "" : classValue;
        ctx.className = nameOf(rule.categories(), ctx.classValue);
        ctx.sortValue = resolveFilter(rule.sorts(), sortValue);
        ctx.areaValue = resolveFilter(rule.areas(), areaValue);
        ctx.yearValue = resolveFilter(rule.years(), yearValue);
        ctx.myUrl = buildFindUrl(rule, ctx);
        ctx.defaultColType = rule.colType;
        return runRule(rule, rule.findRule, "find_rule", ctx);
    }

    public static List<MiniItem> search(MiniRule rule, String keyword, int page) throws IOException {
        Ctx ctx = new Ctx();
        ctx.page = Math.max(1, page);
        ctx.keyword = keyword == null ? "" : keyword;
        ctx.myUrl = buildSearchUrl(rule, ctx.keyword, ctx.page);
        ctx.defaultColType = rule.colType;
        return runRule(rule, rule.searchFind, "searchFind", ctx);
    }

    public static List<MiniItem> detail(MiniRule rule, String itemUrl) throws IOException {
        return detail(rule, itemUrl, "");
    }

    public static List<MiniItem> detail(MiniRule rule, String itemUrl, String itemTitle) throws IOException {
        // $().rule(fn) 子页面令牌：重跑 fn 取条目列表。
        if (itemUrl != null && itemUrl.startsWith(LAZY_PREFIX)) return resolveRuleItems(itemUrl);
        String ruleText = !isBlankRule(rule.detailFindRule) ? rule.detailFindRule : rule.sdetailFindRule;
        String colType = !TextUtils.isEmpty(rule.detailColType) ? rule.detailColType : rule.sdetailColType;
        return runDetail(rule, ruleText, "detail_find_rule", itemUrl, itemTitle, colType);
    }

    /** 二级详情（sdetail_find_rule），无则回退 detail_find_rule。 */
    public static List<MiniItem> sdetail(MiniRule rule, String itemUrl, String itemTitle) throws IOException {
        if (itemUrl != null && itemUrl.startsWith(LAZY_PREFIX)) return resolveRuleItems(itemUrl);
        String ruleText = !isBlankRule(rule.sdetailFindRule) ? rule.sdetailFindRule : rule.detailFindRule;
        String colType = !TextUtils.isEmpty(rule.sdetailColType) ? rule.sdetailColType : rule.detailColType;
        return runDetail(rule, ruleText, "sdetail_find_rule", itemUrl, itemTitle, colType);
    }

    private static List<MiniItem> runDetail(MiniRule rule, String ruleText, String field,
                                            String itemUrl, String itemTitle, String colType) throws IOException {
        Ctx ctx = new Ctx();
        ctx.myUrl = itemUrl == null ? "" : itemUrl;
        ctx.itemTitle = itemTitle == null ? "" : itemTitle;
        ctx.defaultColType = colType;
        return runRule(rule, ruleText, field, ctx);
    }

    /**
     * 解析 lazy:// 令牌为直链。函数返回字符串直链、toast:// 提示、另一个 lazy:// 令牌，
     * 或 {url, headers} / {urls:[...]} 对象均可；#isVideo# 标记与 video:// 前缀在此剥离。
     */
    public static PlayResult resolveLazy(String lazyUrl) throws IOException {
        LazyCall call = lazyCall(lazyUrl);
        MiniRule rule = MiniStore.find(call.ruleId());
        String ua = rule != null && !TextUtils.isEmpty(rule.ua) ? rule.ua : call.ua();
        Session session = new Session(rule, call.ruleId(), ua);
        Ctx ctx = new Ctx();
        ctx.myUrl = !TextUtils.isEmpty(call.baseUrl()) ? call.baseUrl()
                : rule == null ? "" : buildFindUrl(rule, new Ctx());
        ctx.defaultColType = rule == null ? "" : rule.detailColType;
        String script = prelude(session, ctx)
                + preRuleCode(rule)
                + "var __fn = (" + call.fnSource() + ");\n"
                + "var __out = __fn(" + call.argJson() + ");\n"
                + "__miniPlay(JSON.stringify(__out === undefined ? null : __out));\n";
        execute(session, script);
        if (!TextUtils.isEmpty(session.unsupported) && TextUtils.isEmpty(session.playJson)) {
            throw new MiniException(unsupportedMessage(session.unsupported));
        }
        return parsePlay(session, ua);
    }

    /** $().rule(fn) 子页面：fn 返回条目数组（或 setResult）。 */
    private static List<MiniItem> resolveRuleItems(String lazyUrl) throws IOException {
        LazyCall call = lazyCall(lazyUrl);
        MiniRule rule = MiniStore.find(call.ruleId());
        String ua = rule != null && !TextUtils.isEmpty(rule.ua) ? rule.ua : call.ua();
        Session session = new Session(rule, call.ruleId(), ua);
        Ctx ctx = new Ctx();
        ctx.myUrl = call.baseUrl();
        ctx.defaultColType = rule == null ? "" : rule.colType;
        String script = prelude(session, ctx)
                + preRuleCode(rule)
                + "var __fn = (" + call.fnSource() + ");\n"
                + "var __ret = __fn(" + call.argJson() + ");\n"
                + "if (__ret !== undefined && __ret !== null) __miniReturn(JSON.stringify(__ret));\n";
        execute(session, script);
        List<MiniItem> items = parseItems(session.resultJson, ctx);
        if (items.isEmpty()) items = parseItems(session.returnJson, ctx);
        return items;
    }

    private static LazyCall lazyCall(String lazyUrl) throws IOException {
        String token = lazyUrl == null ? "" : lazyUrl.substring(Math.min(lazyUrl.length(), LAZY_PREFIX.length()));
        LazyCall call = LAZY.get(token);
        if (call == null) throw new MiniException("播放解析已过期，请返回重新打开");
        return call;
    }

    // ---------- 规则分发 ----------

    private static boolean isBlankRule(String ruleText) {
        String text = ruleText == null ? "" : ruleText.trim();
        return text.isEmpty() || text.equals("*");
    }

    private static boolean isJsRule(String ruleText) {
        String text = ruleText == null ? "" : ruleText.trim();
        return text.startsWith("js:") || text.startsWith("@js:");
    }

    private static String jsCode(String ruleText) {
        String text = ruleText.trim();
        return text.startsWith("@js:") ? text.substring(4) : text.substring(3);
    }

    private static List<MiniItem> runRule(MiniRule rule, String ruleText, String field, Ctx ctx) throws IOException {
        if (isBlankRule(ruleText)) throw new MiniException("该规则没有 " + field + "，无法打开");
        if (isJsRule(ruleText)) return runJs(rule, jsCode(ruleText), ctx);
        return runSelector(rule, ruleText.trim(), ctx);
    }

    private static List<MiniItem> runJs(MiniRule rule, String code, Ctx ctx) throws IOException {
        Session session = new Session(rule, rule.id, rule.ua);
        // 包一层函数：允许规则顶层 return，且返回值可作 setResult 的兜底。
        String script = prelude(session, ctx)
                + preRuleCode(rule)
                + "var __ret = (function(){\n" + code + "\n})();\n"
                + "if (__ret !== undefined && __ret !== null) __miniReturn(JSON.stringify(__ret));\n";
        execute(session, script);
        List<MiniItem> items = parseItems(session.resultJson, ctx);
        if (items.isEmpty()) items = parseItems(session.returnJson, ctx);
        if (items.isEmpty() && !TextUtils.isEmpty(session.unsupported)) {
            throw new MiniException(unsupportedMessage(session.unsupported));
        }
        return items;
    }

    /** preRule：js: 前缀可省，注入同一上下文顶层（其函数/变量供主规则用）；setPreResult 跨次保留。 */
    private static String preRuleCode(MiniRule rule) {
        if (rule == null || isBlankRule(rule.preRule)) return "";
        String code = isJsRule(rule.preRule) ? jsCode(rule.preRule) : rule.preRule.trim();
        return "\n// preRule\n" + code + "\n";
    }

    /**
     * 选择器分号规则：列表;标题;图片;描述;链接[;col_type]，每段为海阔表达式
     * （&&/--/索引/|| 后备/xpath）。段数不足时标题/图片/链接用 a/img 默认提取。
     */
    private static List<MiniItem> runSelector(MiniRule rule, String spec, Ctx ctx) throws IOException {
        Session session = new Session(rule, rule.id, rule.ua);
        // preRule 先跑（登录/取 cookie 等副作用），其 fetch 的 cookie 会带进下面的抓取。
        if (!isBlankRule(rule.preRule)) {
            execute(session, prelude(session, ctx) + preRuleCode(rule));
        }
        if (TextUtils.isEmpty(ctx.myUrl) || ctx.myUrl.startsWith("hiker://")) {
            throw new MiniException("选择器规则缺少可抓取的地址");
        }
        String html = fetch(session, ctx.myUrl, "{}");
        MiniDom.Node root = MiniDom.parse(html);
        String[] segments = spec.split(";", -1);
        String listExpr = segments[0].trim();
        String titleExpr = segments.length > 1 ? segments[1].trim() : "a&&Text";
        String imgExpr = segments.length > 2 ? segments[2].trim() : "img&&src";
        String descExpr = segments.length > 3 ? segments[3].trim() : "";
        String urlExpr = segments.length > 4 ? segments[4].trim() : "a&&href";
        String colType = segments.length > 5 && !segments[5].trim().isEmpty()
                ? segments[5].trim() : ctx.defaultColType;
        List<MiniItem> items = new ArrayList<>();
        for (MiniDom.Node node : MiniDom.evalNodes(root, listExpr)) {
            MiniItem item = new MiniItem();
            item.title = cleanText(evalField(node, titleExpr, ctx.myUrl, "Text"));
            item.img = evalField(node, imgExpr, ctx.myUrl, "src");
            item.desc = cleanText(evalField(node, descExpr, ctx.myUrl, "Text"));
            item.url = evalField(node, urlExpr, ctx.myUrl, "href");
            item.colType = colType == null ? "" : colType;
            item.normalizeUrl();
            if (!item.title.isEmpty() || !item.url.isEmpty()) items.add(item);
        }
        return items;
    }

    /** 字段段求值：段本身可为完整表达式；裸选择器（无 &&）按默认提取补齐。 */
    private static String evalField(MiniDom.Node node, String expr, String baseUrl, String defaultExtract) {
        if (expr == null || expr.trim().isEmpty() || expr.trim().equals("*")) return "";
        String trimmed = expr.trim();
        if (!trimmed.contains("&&") && !trimmed.startsWith("//") && !trimmed.startsWith("xpath:")) {
            // 裸属性名（href/src/title）直接取节点自身属性；裸选择器补默认提取。
            if (trimmed.matches("[a-zA-Z][a-zA-Z0-9_-]*") && node.hasAttr(trimmed)) {
                return MiniDom.absUrl(baseUrl, node.attr(trimmed));
            }
            trimmed = trimmed + "&&" + defaultExtract;
        }
        String value = MiniDom.eval(node, trimmed, baseUrl);
        if (value.isEmpty() && !node.children.isEmpty()) {
            // 列表节点自身即目标（如 li>a 时标题段写 a&&Text 已命中；写 Text 时取自身文本）。
            if (trimmed.equalsIgnoreCase("Text")) value = node.text();
        }
        return value;
    }

    private static String cleanText(String value) {
        return value == null ? "" : value.trim();
    }

    // ---------- 执行 ----------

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
            // QuickJS 反射封装无中断钩子：纯 JS 死循环线程可能滞留（守护线程，不阻塞退出），
            // 调用方按超时熔断返回；fetch 等 IO 阻塞会在其自身超时后释放。
            future.cancel(true);
            throw new MiniException("规则执行超时（" + RUN_TIMEOUT_SECONDS + "s），请稍后重试");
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

    private static List<MiniItem> parseItems(String json, Ctx ctx) {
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
                    if (item == null) continue;
                    if (TextUtils.isEmpty(item.colType) && !TextUtils.isEmpty(ctx.defaultColType)) {
                        item.colType = ctx.defaultColType;
                    }
                    item.img = MiniDom.absUrl(ctx.myUrl, item.img);
                    if (!item.isLazy() && !item.isToast() && !item.url.startsWith("hiker://")) {
                        item.url = MiniDom.absUrl(ctx.myUrl, item.url);
                        item.normalizeUrl();
                    }
                    items.add(item);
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
                    url = first.isJsonPrimitive() ? first.getAsString().trim()
                            : first.isJsonObject() ? string(first.getAsJsonObject(), "url") : "";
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
        if (url.startsWith(LAZY_PREFIX)) return resolveLazy(url);
        // 海阔直链可带 #isVideo=true# 标记或 video:// 前缀，播放前剥掉。
        if (url.toLowerCase(Locale.ROOT).startsWith("video://")) url = url.substring("video://".length());
        int mark = url.indexOf("#isVideo");
        if (mark > 0) url = url.substring(0, mark);
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw new MiniException("解析失败");
        return new PlayResult(url, headers);
    }

    // ---------- MY_URL 构建 ----------

    private static String nameOf(List<MiniRule.Category> categories, String value) {
        for (MiniRule.Category category : categories) {
            if (category.value().equals(value)) return category.name();
        }
        return value == null ? "" : value;
    }

    /**
     * 筛选值解析：UI 传显示名时映射为 sort_url/area_url/year_url 的值，
     * 传值本身或规则无候选时原样使用；空（全部）取首项（海阔默认项）。
     */
    private static String resolveFilter(List<MiniRule.Category> categories, String value) {
        if (TextUtils.isEmpty(value)) return categories.isEmpty() ? "" : categories.get(0).value();
        for (MiniRule.Category category : categories) {
            if (category.name().equals(value)) return category.value();
        }
        return value;
    }

    private static String buildFindUrl(MiniRule rule, Ctx ctx) {
        String base = TextUtils.isEmpty(rule.url) ? "hiker://empty##fyclass##fypage" : rule.url;
        base = applyFirstPage(base, ctx.page);
        // 首页（classValue 空）保留 fyclass 字面量，与第一版行为一致（样本规则据此判首页）。
        String cls = TextUtils.isEmpty(ctx.classValue) ? "fyclass" : ctx.classValue;
        return base.replace("fyclass", cls)
                .replace("fysort", ctx.sortValue)
                .replace("fyarea", ctx.areaValue)
                .replace("fyyear", ctx.yearValue)
                .replace("fypage", String.valueOf(ctx.page));
    }

    private static String buildSearchUrl(MiniRule rule, String keyword, int page) {
        if (TextUtils.isEmpty(rule.searchUrl)) return "";
        String base = applyFirstPage(rule.searchUrl, page);
        return base.replace("**", encode(keyword))
                .replace("fykeyword", encode(keyword))
                .replace("fypage", String.valueOf(page));
    }

    /** 海阔 [firstPage=...] 语法：第一页用括号内地址，其余页用主地址。 */
    private static String applyFirstPage(String url, int page) {
        int start = url.indexOf("[firstPage=");
        if (start < 0) return url;
        int end = url.indexOf(']', start);
        if (end < 0) return url;
        String first = url.substring(start + "[firstPage=".length(), end);
        String main = url.substring(0, start) + url.substring(end + 1);
        return page <= 1 && !first.isEmpty() ? first : main;
    }

    private static String unsupportedMessage(String api) {
        return "暂不支持 " + api + "（小程序引擎未实现该宿主函数）";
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
        final MiniRule rule;
        final String ruleId;
        final String ua;
        volatile String resultJson = "";
        volatile String returnJson = "";
        volatile String playJson = "";
        volatile String unsupported = "";
        final Map<String, String> fetchHeaders = new ConcurrentHashMap<>();

        Session(MiniRule rule, String ruleId, String ua) {
            this.rule = rule;
            this.ruleId = ruleId == null ? "" : ruleId;
            this.ua = ua == null ? "" : ua;
        }

        String effectiveUa() {
            return TextUtils.isEmpty(ua) ? DEFAULT_UA : ua;
        }
    }

    private static String ruleJson(MiniRule rule, Session session) {
        JsonObject object = new JsonObject();
        if (rule != null) {
            object.addProperty("title", rule.title);
            object.addProperty("author", rule.author);
            object.addProperty("version", rule.version);
            object.addProperty("type", rule.type);
            object.addProperty("group", rule.group);
            object.addProperty("icon", rule.icon);
            object.addProperty("url", rule.url);
            object.addProperty("col_type", rule.colType);
            object.addProperty("class_name", rule.className);
            object.addProperty("class_url", rule.classUrl);
            object.addProperty("sort_name", rule.sortName);
            object.addProperty("sort_url", rule.sortUrl);
            object.addProperty("area_name", rule.areaName);
            object.addProperty("area_url", rule.areaUrl);
            object.addProperty("year_name", rule.yearName);
            object.addProperty("year_url", rule.yearUrl);
            object.addProperty("search_url", rule.searchUrl);
            object.addProperty("detail_col_type", rule.detailColType);
            object.addProperty("sdetail_col_type", rule.sdetailColType);
            object.addProperty("ua", rule.ua);
            object.addProperty("updateUrl", rule.updateUrl);
        } else {
            object.addProperty("title", "");
            object.addProperty("ua", session.ua);
        }
        return object.toString();
    }

    private static String homeUrl(MiniRule rule, Ctx ctx) {
        if (rule == null || TextUtils.isEmpty(rule.url)) return "";
        Ctx home = new Ctx();
        home.classValue = rule.categories().isEmpty() ? "" : rule.categories().get(0).value();
        home.sortValue = ctx.sortValue;
        home.areaValue = ctx.areaValue;
        home.yearValue = ctx.yearValue;
        return buildFindUrl(rule, home);
    }

    private static String[] pathAndDir(String url) {
        try {
            URI uri = new URI(url);
            String path = uri.getPath() == null ? "" : uri.getPath();
            String dir = path;
            int slash = path.lastIndexOf('/');
            if (slash >= 0) dir = path.substring(0, slash + 1);
            String origin = uri.getScheme() == null ? "" : uri.getScheme() + "://" + uri.getRawAuthority();
            return new String[]{path, origin + dir};
        } catch (Exception e) {
            return new String[]{"", ""};
        }
    }

    private static String prelude(Session session, Ctx ctx) {
        MiniRule rule = session.rule;
        String ua = session.effectiveUa();
        String[] pathDir = pathAndDir(ctx.myUrl);
        String preResult = VARS.getOrDefault(session.ruleId + "|__preResult", "null");
        JsonObject params = new JsonObject();
        params.addProperty("class", ctx.classValue);
        params.addProperty("sort", ctx.sortValue);
        params.addProperty("area", ctx.areaValue);
        params.addProperty("year", ctx.yearValue);
        params.addProperty("page", ctx.page);
        params.addProperty("keyword", ctx.keyword);
        JsonObject headers = new JsonObject();
        headers.addProperty("User-Agent", ua);

        StringBuilder js = new StringBuilder();
        js.append("var MY_URL = ").append(quote(ctx.myUrl)).append(";\n");
        js.append("var MY_HOME = ").append(quote(homeUrl(rule, ctx))).append(";\n");
        js.append("var MY_RULE = ").append(ruleJson(rule, session)).append(";\n");
        js.append("var MY_PAGE = ").append(ctx.page).append(";\n");
        js.append("var MY_KEYWORD = ").append(quote(ctx.keyword)).append(";\n");
        js.append("var MY_TYPE = ").append(quote(ctx.classValue)).append(";\n");
        js.append("var MY_CLASS = ").append(quote(ctx.className)).append(";\n");
        js.append("var MY_SORT = ").append(quote(ctx.sortValue)).append(";\n");
        js.append("var MY_AREA = ").append(quote(ctx.areaValue)).append(";\n");
        js.append("var MY_YEAR = ").append(quote(ctx.yearValue)).append(";\n");
        js.append("var MY_PARAMS = ").append(params).append(";\n");
        js.append("var MY_INDEX = 0;\n");
        js.append("var MY_NAME = ").append(quote(!TextUtils.isEmpty(ctx.itemTitle)
                ? ctx.itemTitle : rule == null ? "" : rule.title)).append(";\n");
        js.append("var MY_TITLE = MY_NAME;\n");
        js.append("var MY_PATH = ").append(quote(pathDir[0])).append(";\n");
        js.append("var MY_DIR = ").append(quote(pathDir[1])).append(";\n");
        js.append("var MY_HEADERS = ").append(headers).append(";\n");
        js.append("var MOBILE_UA = ").append(quote(MOBILE_UA)).append(";\n");
        js.append("var PC_UA = ").append(quote(PC_UA)).append(";\n");
        js.append("var UA = ").append(quote(ua)).append(";\n");
        js.append("var input = MY_URL;\n");
        js.append("var preResult = ").append(preResult).append(";\n");
        js.append("function getPreResult() { return preResult; }\n");
        js.append("function setPreResult(v) { preResult = v; __miniSetPreResult(JSON.stringify(v === undefined ? null : v)); }\n");
        // fetch 系列：宿主以 \u0001ERR:/\u0001JSON: 前缀回传错误/结构化结果，包装层还原。
        js.append("function __miniUnwrap(r) {\n");
        js.append("  if (typeof r === 'string' && r.indexOf('\\u0001ERR:') === 0) throw new Error(r.substring(5));\n");
        js.append("  if (typeof r === 'string' && r.indexOf('\\u0001JSON:') === 0) return JSON.parse(r.substring(6));\n");
        js.append("  return r;\n}\n");
        js.append("function fetch(url, options) { return __miniUnwrap(__miniFetch(String(url), JSON.stringify(options || {}))); }\n");
        js.append("var request = fetch;\n");
        js.append("function fetchPC(url, options) { options = options || {}; options.headers = options.headers || {};\n");
        js.append("  if (!options.headers['User-Agent'] && !options.headers['user-agent']) options.headers['User-Agent'] = PC_UA;\n");
        js.append("  return fetch(url, options); }\n");
        js.append("function fetchCookie(url, options) { return __miniUnwrap(__miniFetchCookie(String(url), JSON.stringify(options || {}))); }\n");
        js.append("function getCookie(url) { return __miniCookie(String(url)); }\n");
        js.append("function batchFetch(list) { return __miniUnwrap(__miniBatch(JSON.stringify(list || []))); }\n");
        js.append("function setResult(items) { __miniResult(JSON.stringify(items || [])); }\n");
        js.append("function toast(msg) { return 'toast://' + String(msg === undefined ? '' : msg); }\n");
        js.append("function $(x, idx) { return {\n");
        js.append("  lazyRule: function(fn, arg) { return '").append(LAZY_PREFIX)
                .append("' + __miniLazy('lazy', String(x === undefined || x === null ? '' : x), fn.toString(), JSON.stringify(arg === undefined ? null : arg)); },\n");
        js.append("  rule: function(fn, arg) { return '").append(LAZY_PREFIX)
                .append("' + __miniLazy('rule', String(x === undefined || x === null ? '' : x), fn.toString(), JSON.stringify(arg === undefined ? null : arg)); },\n");
        // confirm/select 无 UI 对话框可接（本批不改 Fragment）：令牌点击后直接执行 fn，
        // select 取 $(options, idx) 指定的下标（缺省 0）。对话框待 UI 层补。
        js.append("  confirm: function(fn) { return '").append(LAZY_PREFIX)
                .append("' + __miniLazy('confirm', String(x === undefined || x === null ? '' : x), fn.toString(), JSON.stringify(String(x === undefined || x === null ? '' : x))); },\n");
        js.append("  select: function(fn) { var opts = Array.isArray(x) ? x : [x]; var sel = opts[idx || 0]; return '")
                .append(LAZY_PREFIX)
                .append("' + __miniLazy('select', '', fn.toString(), JSON.stringify(sel === undefined ? null : sel)); },\n");
        js.append("  toast: function() { return 'toast://' + String(x === undefined || x === null ? '' : x); }\n");
        js.append("}; }\n");
        js.append("function lazyRule(fn, arg) { return $().lazyRule(fn, arg); }\n");
        // 选择器解析（MiniDom）：parseDom/pdfh 取字符串，pdfa/parseDomForArray 取数组，
        // parseDomForHtml 默认取 Html，pd 取绝对地址，xpath 取文本/属性。
        js.append("function parseDom(html, rule) { return __miniDom('dom', String(html || ''), String(rule || ''), MY_URL); }\n");
        js.append("function pdfh(html, rule) { return parseDom(html, rule); }\n");
        js.append("function parseDomForHtml(html, rule) { return __miniDom('html', String(html || ''), String(rule || ''), MY_URL); }\n");
        js.append("function parseDomForArray(html, rule) { return JSON.parse(__miniDom('array', String(html || ''), String(rule || ''), MY_URL)); }\n");
        js.append("function pdfa(html, rule) { return parseDomForArray(html, rule); }\n");
        js.append("function pd(html, rule, base) { return __miniDom('url', String(html || ''), String(rule || ''), String(base || MY_URL)); }\n");
        js.append("function xpath(html, rule) { return __miniDom('xpath', String(html || ''), String(rule || ''), MY_URL); }\n");
        js.append("function require(url) { var code = __miniUnwrap(__miniRequire(String(url))); return (1, eval)(code); }\n");
        for (String api : new String[]{"parseDomForJson", "getHtml", "webView", "showLoading", "hideLoading"}) {
            js.append("function ").append(api).append("() { __miniUnsupported('").append(api)
                    .append("'); throw new Error('").append(api).append(" not supported'); }\n");
        }
        js.append("var console = { log: function() { __miniLog(Array.prototype.join.call(arguments, ' ')); },"
                + " warn: function() {}, error: function() {} };\n");
        js.append("function log(msg) { __miniLog(String(msg)); }\n");
        js.append("function getVar(key, def) { var v = __miniGetVar(String(key)); return v === '' ? (def || '') : v; }\n");
        js.append("function putVar(key, value) { __miniPutVar(String(key), String(value)); }\n");
        js.append("function clearVar(key) { __miniPutVar(String(key), ''); }\n");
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
        bind(global, functionClass, "__miniBatch", args -> {
            try {
                return "\u0001JSON:" + batchFetch(session, stringArg(args, 0));
            } catch (Exception e) {
                return "\u0001ERR:" + rootMessage(e);
            }
        });
        bind(global, functionClass, "__miniFetchCookie", args -> {
            try {
                String url = stringArg(args, 0);
                fetch(session, url, stringArg(args, 1));
                return cookieHeader(session.ruleId, url);
            } catch (Exception e) {
                return "\u0001ERR:" + rootMessage(e);
            }
        });
        bind(global, functionClass, "__miniCookie", args -> cookieHeader(session.ruleId, stringArg(args, 0)));
        bind(global, functionClass, "__miniDom", args -> dom(stringArg(args, 0), stringArg(args, 1),
                stringArg(args, 2), stringArg(args, 3)));
        bind(global, functionClass, "__miniRequire", args -> {
            try {
                return fetch(session, stringArg(args, 0), "{}");
            } catch (Exception e) {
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
        bind(global, functionClass, "__miniSetPreResult", args -> {
            VARS.put(session.ruleId + "|__preResult", stringArg(args, 0));
            return null;
        });
        bind(global, functionClass, "__miniLazy", args -> {
            String token = UUID.randomUUID().toString().replace("-", "");
            LAZY.put(token, new LazyCall(session.ruleId, stringArg(args, 0), stringArg(args, 1),
                    stringArg(args, 2), stringArg(args, 3), session.ua));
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

    /** 宿主 DOM 求值：mode=dom/html/array/url/xpath。 */
    private static String dom(String mode, String html, String rule, String baseUrl) {
        MiniDom.Node root = MiniDom.parse(html);
        switch (mode) {
            case "array" -> {
                JsonArray array = new JsonArray();
                for (String value : MiniDom.evalArray(root, rule, baseUrl)) array.add(value);
                return array.toString();
            }
            case "html" -> {
                String expr = rule.trim();
                if (!expr.contains("&&")) expr = expr + "&&Html";
                return MiniDom.eval(root, expr, baseUrl);
            }
            case "url" -> {
                return MiniDom.absUrl(baseUrl, MiniDom.eval(root, rule, baseUrl));
            }
            case "xpath" -> {
                String expr = rule.trim();
                if (!expr.startsWith("xpath:") && !expr.startsWith("/")) expr = "xpath:" + expr;
                return MiniDom.eval(root, expr, baseUrl);
            }
            default -> {
                return MiniDom.eval(root, rule, baseUrl);
            }
        }
    }

    // ---------- fetch ----------

    /**
     * fetch(url, options)：options 支持 method/headers/body|data/encoding(GBK 等)/
     * withHeaders/withStatusCode/onlyHeaders/toHex/redirect/timeout/ua。
     * 结构化返回以 \u0001JSON: 前缀回传，prelude 包装层还原为对象；Cookie 自动存带。
     */
    private static String fetch(Session session, String url, String optionsJson) throws IOException {
        if (TextUtils.isEmpty(url)) throw new IOException("fetch 地址为空");
        JsonObject options = parseOptions(optionsJson);
        Map<String, String> headers = new LinkedHashMap<>();
        JsonElement headerElement = options.get("headers");
        if (headerElement != null && headerElement.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : headerElement.getAsJsonObject().entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                    headers.put(entry.getKey(), entry.getValue().getAsString());
                }
            }
        }
        String uaOption = string(options, "ua");
        if (!hasHeader(headers, "User-Agent")) {
            headers.put("User-Agent", !uaOption.isEmpty() ? uaOption : session.effectiveUa());
        }
        if (!hasHeader(headers, "Cookie")) {
            String cookie = cookieHeader(session.ruleId, url);
            if (!cookie.isEmpty()) headers.put("Cookie", cookie);
        }
        Request.Builder builder = new Request.Builder().url(url);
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
        String encoding = string(options, "encoding");
        if (encoding.isEmpty()) encoding = string(options, "charset");
        String method = string(options, "method");
        if (method.isEmpty()) method = "GET";
        RequestBody body = requestBody(options, headers, encoding);
        String upperMethod = method.toUpperCase(Locale.ROOT);
        if (upperMethod.equals("POST") || upperMethod.equals("PUT") || upperMethod.equals("PATCH")) {
            builder.method(upperMethod, body == null ? RequestBody.create(new byte[0]) : body);
        } else if (!upperMethod.equals("GET") && !upperMethod.equals("HEAD")) {
            builder.method(upperMethod, body);
        }
        long timeout = 15000;
        try {
            JsonElement timeoutElement = options.get("timeout");
            if (timeoutElement != null && timeoutElement.isJsonPrimitive()) {
                long value = timeoutElement.getAsLong();
                if (value > 0) timeout = Math.min(value, 20000);
            }
        } catch (Exception ignored) {
        }
        boolean redirect = !options.has("redirect") || bool(options, "redirect", true);
        try (Response response = OkHttp.client(redirect, timeout).newCall(builder.build()).execute()) {
            storeCookies(session.ruleId, url, response.headers());
            byte[] bytes = response.body() == null ? new byte[0] : response.body().bytes();
            boolean withHeaders = bool(options, "withHeaders", false);
            boolean withStatusCode = bool(options, "withStatusCode", false);
            boolean onlyHeaders = bool(options, "onlyHeaders", false);
            if (onlyHeaders) {
                return "\u0001JSON:" + headersJson(response.headers());
            }
            String text;
            if (bool(options, "toHex", false)) {
                text = toHex(bytes);
            } else {
                text = new String(bytes, charsetOf(encoding, response.header("Content-Type")));
            }
            if (withHeaders || withStatusCode) {
                JsonObject object = new JsonObject();
                object.addProperty("body", text);
                if (withHeaders) object.add("headers", headersJson(response.headers()));
                if (withStatusCode) object.addProperty("statusCode", response.code());
                return "\u0001JSON:" + object;
            }
            return text;
        }
    }

    /** batchFetch([{url, options}|url, ...])：并行抓取（上限 8），顺序与入参一致，失败项为空串。 */
    private static String batchFetch(Session session, String listJson) {
        JsonArray results = new JsonArray();
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(listJson);
        } catch (Exception e) {
            return results.toString();
        }
        if (!parsed.isJsonArray()) return results.toString();
        JsonArray list = parsed.getAsJsonArray();
        int size = Math.min(list.size(), 64);
        String[] values = new String[size];
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(8, size)));
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                int index = i;
                JsonElement element = list.get(i);
                futures.add(pool.submit(() -> {
                    try {
                        if (element.isJsonPrimitive()) {
                            values[index] = unwrapFetch(fetch(session, element.getAsString(), "{}"));
                        } else if (element.isJsonObject()) {
                            JsonObject object = element.getAsJsonObject();
                            JsonElement options = object.get("options");
                            String optionsJson = options != null && options.isJsonObject()
                                    ? options.toString() : object.toString();
                            values[index] = unwrapFetch(fetch(session, string(object, "url"), optionsJson));
                        } else {
                            values[index] = "";
                        }
                    } catch (Exception e) {
                        values[index] = "";
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                try {
                    future.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
        } finally {
            pool.shutdownNow();
        }
        for (String value : values) results.add(value == null ? "" : value);
        return results.toString();
    }

    /** batchFetch 项若带 withHeaders 等结构化返回，保留其 JSON 文本。 */
    private static String unwrapFetch(String value) {
        if (value != null && value.startsWith("\u0001JSON:")) return value.substring(6);
        return value == null ? "" : value;
    }

    private static JsonObject parseOptions(String optionsJson) {
        if (!TextUtils.isEmpty(optionsJson)) {
            try {
                JsonElement parsed = JsonParser.parseString(optionsJson);
                if (parsed.isJsonObject()) return parsed.getAsJsonObject();
            } catch (Exception ignored) {
            }
        }
        return new JsonObject();
    }

    private static boolean bool(JsonObject options, String key, boolean fallback) {
        JsonElement element = options.get(key);
        if (element == null || !element.isJsonPrimitive()) return fallback;
        try {
            if (element.getAsJsonPrimitive().isBoolean()) return element.getAsBoolean();
            String text = element.getAsString();
            return text.equalsIgnoreCase("true") || text.equals("1");
        } catch (Exception e) {
            return fallback;
        }
    }

    private static Charset charsetOf(String encoding, String contentType) {
        String name = encoding;
        if (TextUtils.isEmpty(name) && contentType != null) {
            int at = contentType.toLowerCase(Locale.ROOT).indexOf("charset=");
            if (at >= 0) name = contentType.substring(at + 8).split(";")[0].trim().replace("\"", "");
        }
        if (!TextUtils.isEmpty(name)) {
            try {
                return Charset.forName(name);
            } catch (Exception ignored) {
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return builder.toString();
    }

    private static JsonObject headersJson(Headers headers) {
        JsonObject object = new JsonObject();
        for (String name : headers.names()) {
            List<String> values = headers.values(name);
            object.addProperty(name.toLowerCase(Locale.ROOT), String.join("; ", values));
        }
        return object;
    }

    // ---------- Cookie 自动存带 ----------

    private static String hostOf(String url) {
        try {
            String host = new URI(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    private static void storeCookies(String ruleId, String url, Headers headers) {
        String host = hostOf(url);
        if (host.isEmpty()) return;
        List<String> setCookies = headers.values("Set-Cookie");
        if (setCookies.isEmpty()) return;
        Map<String, String> jar = COOKIES.computeIfAbsent(ruleId + "|" + host, key -> new ConcurrentHashMap<>());
        for (String setCookie : setCookies) {
            String pair = setCookie.split(";", 2)[0].trim();
            int equals = pair.indexOf('=');
            if (equals > 0) jar.put(pair.substring(0, equals).trim(), pair.substring(equals + 1).trim());
        }
    }

    private static String cookieHeader(String ruleId, String url) {
        Map<String, String> jar = COOKIES.get(ruleId + "|" + hostOf(url));
        if (jar == null || jar.isEmpty()) return "";
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, String> entry : jar.entrySet()) {
            if (builder.length() > 0) builder.append("; ");
            builder.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return builder.toString();
    }

    private static RequestBody requestBody(JsonObject options, Map<String, String> headers, String encoding) {
        JsonElement body = options.get("body");
        if (body == null || body.isJsonNull()) body = options.get("data");
        if (body == null || body.isJsonNull()) return null;
        String contentType = "";
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if ("Content-Type".equalsIgnoreCase(entry.getKey())) contentType = entry.getValue();
        }
        if (body.isJsonObject()) {
            // 对象体：带 JSON Content-Type 时发 JSON，否则按表单发（海阔 fetch 常见写法）。
            if (contentType.toLowerCase(Locale.ROOT).contains("json")) {
                return RequestBody.create(body.toString(), MediaType.parse("application/json; charset=utf-8"));
            }
            FormBody.Builder form = new FormBody.Builder(charsetOf(encoding, null));
            for (Map.Entry<String, JsonElement> entry : body.getAsJsonObject().entrySet()) {
                if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                    form.add(entry.getKey(), entry.getValue().getAsString());
                }
            }
            return form.build();
        }
        String text = body.isJsonPrimitive() ? body.getAsString() : body.toString();
        if (contentType.isEmpty()) contentType = "application/x-www-form-urlencoded; charset=utf-8";
        MediaType mediaType = MediaType.parse(contentType);
        if (!TextUtils.isEmpty(encoding)) {
            // 指定编码（如 GBK）时按该编码发字节，站点才认表单字段。
            return RequestBody.create(text.getBytes(charsetOf(encoding, null)),
                    mediaType == null ? MediaType.parse("text/plain") : mediaType);
        }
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
