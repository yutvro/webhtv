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
        parse.setHeader(result.getHeader());
        parse.setClick(getClick(result));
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
        Map<String, String> header = new HashMap<>(item.getHeader());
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
        checkResult(object == null ? header : getHeader(object), url, item.getName(), fatal);
    }

    private String request(String url, Map<String, String> header) throws Exception {
        try (Response res = OkHttp.newCall(url, header).execute()) {
            return res.body() == null ? "" : res.body().string();
        }
    }

    /** 解析返回形状不一：url/playUrl/m3u8/data.url/data 字符串/data[0].url 都认。 */
    private String extractUrl(String body) {
        try {
            JsonObject object = Json.parse(body).getAsJsonObject();
            for (String key : new String[]{"url", "playUrl", "m3u8", "play_url"}) {
                String value = Json.safeString(object, key);
                if (!value.isEmpty()) return value;
            }
            JsonElement data = object.get("data");
            if (data != null && data.isJsonPrimitive()) return data.getAsString();
            if (data != null && data.isJsonObject()) {
                for (String key : new String[]{"url", "playUrl", "m3u8"}) {
                    String value = Json.safeString(data.getAsJsonObject(), key);
                    if (!value.isEmpty()) return value;
                }
            }
            if (data != null && data.isJsonArray() && !data.getAsJsonArray().isEmpty()
                    && data.getAsJsonArray().get(0).isJsonObject()) {
                return Json.safeString(data.getAsJsonArray().get(0).getAsJsonObject(), "url");
            }
        } catch (Throwable ignored) {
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
        if (url.length() > 40) onParseSuccess(headers, url, from);
        else if (fatal) onParseError();
    }

    private void checkResult(Result result) {
        result.setHeader(parse.getHeader());
        if (result.getUrl().isEmpty()) onParseError();
        else if (result.needParse()) startWeb(result.getHeader(), UrlUtil.convert(result.getUrl().v()));
        else onParseSuccess(result.getHeader(), result.getUrl().v(), result.getJxFrom());
    }

    private void startWeb(List<Parse> items, String webUrl) {
        StringBuilder sb = new StringBuilder();
        for (Parse item : items) sb.append(item.getUrl()).append(";");
        startWeb(new HashMap<>(), Server.get().getAddress("/parse?jxs=" + Util.substring(sb.toString()) + "&url=" + webUrl));
    }

    private void startWeb(String key, Parse item, String webUrl) {
        startWeb(key, item.getName(), item.getHeader(), item.getUrl() + webUrl, item.getClick());
    }

    private void startWeb(Map<String, String> headers, String url) {
        startWeb("", "", headers, url, "");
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

    private Map<String, String> getHeader(JsonObject object) {
        Map<String, String> headers = new HashMap<>();
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) if (!entry.getValue().isJsonNull() && (entry.getKey().equalsIgnoreCase(HttpHeaders.USER_AGENT) || entry.getKey().equalsIgnoreCase(HttpHeaders.REFERER) || entry.getKey().equalsIgnoreCase(HttpHeaders.COOKIE) || entry.getKey().equalsIgnoreCase("ua"))) headers.put(UrlUtil.fixHeader(entry.getKey()), entry.getValue().getAsString());
        return headers.isEmpty() ? parse.getHeader() : headers;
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