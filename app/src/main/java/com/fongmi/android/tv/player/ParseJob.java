package com.fongmi.android.tv.player;

import android.os.Looper;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.ui.custom.CustomWebView;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.utils.UrlUtil;
import com.fongmi.android.tv.utils.WebViewUtil;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Util;
import com.google.common.net.HttpHeaders;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Response;

public class ParseJob implements ParseCallback {

    private final AtomicBoolean done = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final List<CustomWebView> webViews;
    private volatile ExecutorService executor;
    private volatile ExecutorService infinite;
    private volatile ParseCallback callback;
    private Parse parse;
    /** 本次播放结果自带的请求头（拷贝），不写回共享的解析配置对象。 */
    private Map<String, String> resultHeader = new HashMap<>();
    private String click = "";

    private ParseJob(ParseCallback callback) {
        this.executor = Executors.newSingleThreadExecutor();
        this.infinite = Executors.newCachedThreadPool();
        this.webViews = new ArrayList<>();
        this.callback = callback;
    }

    public static ParseJob create(ParseCallback callback) {
        return new ParseJob(callback);
    }

    public ParseJob start(Result result, boolean useParse) {
        return start(result, useParse, null);
    }

    /** forced 非空时用指定解析服务（解析自动切换逐个尝试用）；站点显式 json:/parse: 仍优先。 */
    public ParseJob start(Result result, boolean useParse, Parse forced) {
        setParse(result, useParse, forced);
        execute(result);
        return this;
    }

    private void setParse(Result result, boolean useParse, Parse forced) {
        if (forced != null) parse = forced;
        else if (useParse) parse = VodConfig.get().getParse();
        if (result.getPlayUrl().startsWith("json:")) parse = Parse.get(1, result.getPlayUrl().substring(5));
        if (result.getPlayUrl().startsWith("parse:")) parse = VodConfig.get().getParse(result.getPlayUrl().substring(6));
        if (parse == null || parse.isEmpty()) parse = Parse.get(0, result.getPlayUrl());
        // 不要 parse.setHeader/setClick：配置里的 Parse 是全局共享对象，
        // setHeader 只在为空时写入，第一次播放的 Referer/Cookie 会粘在
        // 解析配置上，后面换集/换源一直带错请求头；click 同理会串源。
        resultHeader = new HashMap<>(result.getHeader());
        click = getClick(result);
    }

    /** 某解析服务的有效请求头：结果自带头打底，解析 ext 头覆盖同名键。 */
    private Map<String, String> effectiveHeader(Parse item) {
        Map<String, String> header = new HashMap<>();
        for (Map.Entry<String, String> entry : resultHeader.entrySet())
            if (entry.getKey() != null && entry.getValue() != null) header.put(UrlUtil.fixHeader(entry.getKey()), entry.getValue());
        if (item != null) for (Map.Entry<String, String> entry : item.getHeader().entrySet())
            if (entry.getKey() != null && entry.getValue() != null) header.put(UrlUtil.fixHeader(entry.getKey()), entry.getValue());
        return header;
    }

    private String getClick(Result result) {
        String click = VodConfig.get().getSite(result.getKey()).getClick();
        if (!TextUtils.isEmpty(click)) return click;
        return result.getClick();
    }

    private void execute(Result result) {
        ExecutorService service = executor;
        if (service == null || stopped.get()) return;
        Future<?> task = service.submit(getTask(result));
        Task.schedule(() -> {
            if (task.cancel(true)) onParseError();
        }, Constant.TIMEOUT_PARSE_DEF, TimeUnit.MILLISECONDS);
    }

    private Runnable getTask(Result result) {
        return () -> {
            try {
                doInBackground(result.getKey(), result.getUrl().v(), result.getFlag());
            } catch (Throwable e) {
                onParseError();
            }
        };
    }

    private void doInBackground(String key, String webUrl, String flag) throws Throwable {
        switch (parse.getType()) {
            case 0:
                startWeb(key, parse, webUrl);
                break;
            case 1:
                jsonParse(parse, webUrl, true);
                break;
            case 2:
                jsonExtend(webUrl);
                break;
            case 3:
                jsonMix(webUrl, flag);
                break;
            case 4:
                superParse(webUrl, flag);
                break;
        }
    }

    private void jsonParse(Parse item, String webUrl, boolean fatal) throws Exception {
        // 解析服务多按 UA 放行（OK影视用 Dalvik UA），没给 UA 时补上；
        // 目标地址带 & 参数时必须编码，否则解析服务只收到截断的地址。
        Map<String, String> header = effectiveHeader(item);
        boolean hasUa = false;
        for (String key : header.keySet()) if (key.equalsIgnoreCase(HttpHeaders.USER_AGENT)) hasUa = true;
        if (!hasUa) header.put(HttpHeaders.USER_AGENT, "Dalvik/2.1.0 (Linux; U; Android 11; Pixel 4)");
        String encoded = java.net.URLEncoder.encode(webUrl, "UTF-8");
        String body = request(item.getUrl() + encoded, header);
        String url = extractUrl(body);
        if (url.isEmpty() && !encoded.equals(webUrl)) {
            // 个别解析不认编码地址，再用原始地址试一次。
            body = request(item.getUrl() + webUrl, header);
            url = extractUrl(body);
        }
        if (com.github.catvod.crawler.SpiderDebug.isEnabled())
            com.github.catvod.crawler.SpiderDebug.log("parse", "json parse=%s urlLen=%d body=%s", item.getName(), url.length(), body.length() > 200 ? body.substring(0, 200) : body);
        JsonObject object = null;
        try {
            object = Json.parse(body).getAsJsonObject();
        } catch (Throwable ignored) {
        }
        checkResult(object == null ? header : getHeader(object, header), url, item.getName(), fatal);
    }

    private String request(String url, Map<String, String> header) throws Exception {
        try (Response res = OkHttp.newCall(url, header).execute()) {
            return res.body() == null ? "" : res.body().string();
        }
    }

    /** 解析返回形状不一：url/playUrl/m3u8/data.url/data 字符串/data[0].url 都认。 */
    private String extractUrl(String body) {
        if (body == null) return "";
        String trimmed = body.trim();
        // 个别解析直接返回纯文本直链，不是 JSON。
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed.split("\\s+")[0];
        try {
            JsonObject object = Json.parse(body).getAsJsonObject();
            String value = extractUrl(object);
            if (!value.isEmpty()) return value;
            JsonElement data = object.get("data");
            if (data != null && data.isJsonPrimitive() && data.getAsJsonPrimitive().isString()) return data.getAsString();
            if (data != null && data.isJsonObject()) return extractUrl(data.getAsJsonObject());
            if (data != null && data.isJsonArray() && !data.getAsJsonArray().isEmpty()
                    && data.getAsJsonArray().get(0).isJsonObject()) {
                return extractUrl(data.getAsJsonArray().get(0).getAsJsonObject());
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private String extractUrl(JsonObject object) {
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            String key = entry.getKey().toLowerCase(java.util.Locale.ROOT);
            if (!key.equals("url") && !key.equals("playurl") && !key.equals("play_url")
                    && !key.equals("m3u8") && !key.equals("video_url") && !key.equals("videourl")) continue;
            JsonElement value = entry.getValue();
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    && !value.getAsString().isEmpty()) return value.getAsString();
        }
        return "";
    }

    private void jsonExtend(String webUrl) throws Throwable {
        LinkedHashMap<String, String> jxs = new LinkedHashMap<>();
        for (Parse item : VodConfig.get().getParses()) if (item.getType() == 1) jxs.put(item.getName(), item.extUrl());
        checkResult(Result.fromObject(BaseLoader.get().jsonExt(parse.getUrl(), jxs, webUrl)));
    }

    private void jsonMix(String webUrl, String flag) throws Throwable {
        LinkedHashMap<String, HashMap<String, String>> jxs = new LinkedHashMap<>();
        for (Parse item : VodConfig.get().getParses()) jxs.put(item.getName(), item.mixMap());
        checkResult(Result.fromObject(BaseLoader.get().jsonExtMix(flag, parse.getUrl(), parse.getName(), jxs, webUrl)));
    }

    private void superParse(String webUrl, String flag) throws Exception {
        List<Parse> json = VodConfig.get().getParses(1, flag);
        List<Parse> webs = VodConfig.get().getParses(0, flag);
        int count = json.size() + (webs.isEmpty() ? 0 : 1);
        CountDownLatch latch = new CountDownLatch(count);
        ExecutorService service = infinite;
        if (service == null) {
            onParseError();
            return;
        }
        for (Parse item : json) service.execute(() -> jsonParse(latch, item, webUrl));
        if (!webs.isEmpty()) startWeb(webs, webUrl);
        latch.await();
        onParseError();
    }

    private void jsonParse(CountDownLatch latch, Parse item, String webUrl) {
        try {
            jsonParse(item, webUrl, false);
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            latch.countDown();
        }
    }

    private void checkResult(Map<String, String> headers, String url, String from, boolean fatal) {
        // 旧逻辑要求长度 >40，短域名直链（如 http://a.cn/1.m3u8）会被误杀；
        // 改按 scheme 判断，错误文案/空串仍不算成功。
        if (isPlayableUrl(url)) onParseSuccess(headers, url.trim(), from);
        else if (fatal) onParseError();
    }

    static boolean isPlayableUrl(String url) {
        if (url == null) return false;
        String value = url.trim().toLowerCase(java.util.Locale.ROOT);
        return value.startsWith("http://") || value.startsWith("https://")
                || value.startsWith("rtmp://") || value.startsWith("rtsp://")
                || value.startsWith("data:application/vnd.apple.mpegurl")
                || value.startsWith("data:application/x-mpegurl")
                || value.startsWith("data:application/dash+xml");
    }

    private void checkResult(Result result) {
        result.setHeader(effectiveHeader(parse));
        if (result.getUrl().isEmpty()) onParseError();
        else if (result.needParse()) startWeb(result.getHeader(), UrlUtil.convert(result.getUrl().v()));
        else onParseSuccess(result.getHeader(), result.getUrl().v(), result.getJxFrom());
    }

    private void startWeb(List<Parse> items, String webUrl) {
        StringBuilder sb = new StringBuilder();
        for (Parse item : items) sb.append(item.getUrl()).append(";");
        // Super 模式的网页嗅探也要带结果请求头/click，旧逻辑传空头，
        // 需要 Referer/Cookie 的解析页直接被拦。
        startWeb("", "", new HashMap<>(resultHeader),
                Server.get().getAddress("/parse?jxs=" + Util.substring(sb.toString()) + "&url=" + webUrl), click);
    }

    private void startWeb(String key, Parse item, String webUrl) {
        startWeb(key, item.getName(), effectiveHeader(item), item.getUrl() + webUrl, click);
    }

    private void startWeb(Map<String, String> headers, String url) {
        startWeb("", "", headers, url, click);
    }

    private void startWeb(String key, String from, Map<String, String> headers, String url, String click) {
        if (!WebViewUtil.support()) {
            onParseError();
        } else {
            App.post(() -> {
                if (stopped.get()) return;
                CustomWebView webView = CustomWebView.create(App.get()).start(key, from, headers, url, click, this, !url.contains("player/?url="));
                synchronized (webViews) {
                    if (!stopped.get()) {
                        webViews.add(webView);
                        return;
                    }
                }
                // stop 已先跑完：刚创建的 WebView 没人收尾，就地销毁（这里是主线程）。
                try { webView.stop(false); } catch (Throwable ignored) {}
                try { webView.destroy(); } catch (Throwable ignored) {}
            });
        }
    }

    private Map<String, String> getHeader(JsonObject object, Map<String, String> fallback) {
        // 以有效请求头打底，解析返回的头覆盖同名键。旧逻辑只要返回里有
        // 任意一个 UA/Referer 就把其余头全丢了；且只认顶层字段，
        // {"header":{...}} / {"data":{"header":{...}}} 形状直接漏掉，
        // 非字符串值还会 getAsString 抛错把已解析出的直链判失败。
        Map<String, String> headers = new HashMap<>(fallback);
        collectHeader(object, headers);
        JsonElement data = object.get("data");
        if (data != null && data.isJsonObject()) collectHeader(data.getAsJsonObject(), headers);
        return headers;
    }

    private void collectHeader(JsonObject object, Map<String, String> headers) {
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            JsonElement value = entry.getValue();
            if (value == null || value.isJsonNull()) continue;
            String key = entry.getKey();
            if ((key.equalsIgnoreCase("header") || key.equalsIgnoreCase("headers")) && value.isJsonObject()) {
                collectHeader(value.getAsJsonObject(), headers);
            } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    && (key.equalsIgnoreCase(HttpHeaders.USER_AGENT) || key.equalsIgnoreCase(HttpHeaders.REFERER)
                    || key.equalsIgnoreCase(HttpHeaders.COOKIE) || key.equalsIgnoreCase(HttpHeaders.ORIGIN)
                    || key.equalsIgnoreCase("ua"))) {
                headers.put(UrlUtil.fixHeader(key), value.getAsString());
            }
        }
    }

    @Override
    public void onParseSuccess(Map<String, String> headers, String url, String from) {
        if (!done.compareAndSet(false, true)) return;
        App.post(() -> {
            ParseCallback cb = callback;
            if (cb != null) cb.onParseSuccess(headers, url, from);
            stop();
        });
    }

    @Override
    public void onParseError() {
        if (!done.compareAndSet(false, true)) return;
        App.post(() -> {
            ParseCallback cb = callback;
            if (cb != null) cb.onParseError();
            stop();
        });
    }

    /** WebView 只能在创建它的主线程操作：不在主线程就 post 回主线程，重复调用靠快照清空幂等。 */
    private void stopWeb() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            App.post(this::stopWeb);
            return;
        }
        List<CustomWebView> snapshot;
        synchronized (webViews) {
            snapshot = new ArrayList<>(webViews);
            webViews.clear();
        }
        for (CustomWebView webView : snapshot) {
            try { webView.stop(false); } catch (Throwable ignored) {}
        }
        for (CustomWebView webView : snapshot) {
            try { webView.destroy(); } catch (Throwable ignored) {}
        }
    }

    /** 幂等且任意线程可调：批量下载/音乐在后台线程 finally 里 stop 也不会崩。 */
    public void stop() {
        if (!stopped.compareAndSet(false, true)) return;
        done.set(true);
        ExecutorService service = executor;
        ExecutorService pool = infinite;
        executor = null;
        infinite = null;
        callback = null;
        if (service != null) service.shutdownNow();
        if (pool != null) pool.shutdownNow();
        stopWeb();
    }
}