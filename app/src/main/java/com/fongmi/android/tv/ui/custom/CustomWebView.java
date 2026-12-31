package com.fongmi.android.tv.ui.custom;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.DialogInterface;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Looper;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.NonNull;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.api.config.RuleConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.ui.dialog.WebDialog;
import com.fongmi.android.tv.utils.WebSniffHeaders;
import com.fongmi.android.tv.utils.WebViewUtil;
import com.fongmi.android.tv.utils.Sniffer;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Util;
import com.google.common.net.HttpHeaders;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

public class CustomWebView extends WebView implements DialogInterface.OnDismissListener {

    private static final String TAG = CustomWebView.class.getSimpleName();

    private static final Pattern PLAYER = Pattern.compile("player.*https?://");
    private static final String BLANK = "about:blank";
    private static final int MAX_URLS = 5;

    private final AtomicReference<ParseCallback> callbackRef = new AtomicReference<>();
    private final LinkedHashSet<String> urls = new LinkedHashSet<>();
    private WebDialog dialog;
    private Runnable timer;
    private volatile boolean stopped;
    // 以下字段主线程写、shouldInterceptRequest 后台线程读，必须 volatile。
    private volatile boolean detect;
    private volatile String click;
    private volatile String from;
    private volatile String key;
    private volatile String url;
    private volatile Map<String, String> pageHeaders;
    // WebView 方法只能主线程调（后台调 getUrl/getSettings 直接 RuntimeException 崩进程，
    // 2026-12-31 音乐解析实崩）。UA 与当前页 URL 在主线程缓存，后台 mergeHeaders 只读缓存。
    private volatile String cachedUserAgent;
    private volatile String cachedPageUrl;

    public static CustomWebView create(@NonNull Context context) {
        return new CustomWebView(context);
    }

    private CustomWebView(@NonNull Context context) {
        super(context);
        initSettings();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void initSettings() {
        timer = () -> stop(true);
        WebViewUtil.configureBase(this, "parse");
        WebSettings setting = getSettings();
        setting.setSupportZoom(true);
        setting.setUseWideViewPort(true);
        setting.setDatabaseEnabled(true);
        setting.setDomStorageEnabled(true);
        setting.setJavaScriptEnabled(true);
        setting.setBuiltInZoomControls(true);
        setting.setDisplayZoomControls(false);
        setting.setLoadWithOverviewMode(true);
        setting.setUserAgentString(Setting.getUa());
        cachedUserAgent = Setting.getUa();
        setting.setMediaPlaybackRequiresUserGesture(false);
        setting.setJavaScriptCanOpenWindowsAutomatically(false);
        setting.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        setWebChromeClient(webChromeClient());
        setWebViewClient(webViewClient());
    }

    public CustomWebView start(String key, String from, Map<String, String> headers, String url, String click, ParseCallback callback, boolean detect) {
        // loadUrl/getSettings 等只能主线程：后台调用先派发回主线程再真正开始。
        if (Looper.myLooper() != Looper.getMainLooper()) {
            App.post(() -> start(key, from, headers, url, click, callback, detect));
            return this;
        }
        SpiderDebug.log(TAG, "key=%s, from=%s, click=%s, url=%s, headers=%s", key, from, click, url, headers);
        App.post(timer, Constant.TIMEOUT_PARSE_WEB);
        callbackRef.set(callback);
        this.detect = detect;
        this.click = click;
        this.from = from;
        this.key = key;
        this.url = url;
        cachedPageUrl = url;
        start(headers);
        return this;
    }

    private void start(Map<String, String> headers) {
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true);
        cachedUserAgent = getSettings().getUserAgentString();
        pageHeaders = WebSniffHeaders.forPage(headers, cachedUserAgent);
        checkHeader(url, pageHeaders);
        SpiderDebug.log("webview-parse", "page headers input=%s applied=%s ua=%s", headers == null ? "[]" : headers.keySet(), pageHeaders.keySet(), cachedUserAgent);
        loadUrl(url, pageHeaders);
    }

    private void checkHeader(String url, Map<String, String> headers) {
        for (String key : headers.keySet()) {
            if (HttpHeaders.USER_AGENT.equalsIgnoreCase(key)) {
                getSettings().setUserAgentString(headers.get(key));
                cachedUserAgent = headers.get(key);
            }
            else if (HttpHeaders.COOKIE.equalsIgnoreCase(key)) CookieManager.getInstance().setCookie(url, headers.get(key));
        }
    }

    private WebViewClient webViewClient() {
        return new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                // 本回调在后台线程：禁止调任何 WebView 方法（getUrl/getSettings/loadUrl…），
                // 需要的页面状态一律读主线程维护的 volatile 缓存。
                String url = request.getUrl().toString();
                String host = request.getUrl().getHost();
                // 空响应每次新建：复用同一 WebResourceResponse 的 InputStream 会被并发/二次消费。
                if (TextUtils.isEmpty(host) || isAd(host)) return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream("".getBytes()));
                Map<String, String> headers = request.getRequestHeaders();
                // App.post 走主线程 Handler；View.post 在未 attach 时只入队不执行（嗅探 WebView 常未 attach）。
                if (url.contains("/cdn-cgi/challenge-platform/")) App.post(() -> showDialog());
                try {
                    if (detect && PLAYER.matcher(url).find() && addUrl(url)) onParseAdd(headers, url);
                    else if (isVideoFormat(url)) onParseSuccess(headers, url);
                } catch (Throwable e) {
                    // 后台回调抛错会直接崩进程；嗅探失败只放弃本次命中，不连累播放/音乐。
                    SpiderDebug.log("webview-parse", "intercept dispatch failed: %s", e);
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (url != null && !BLANK.equals(url)) cachedPageUrl = url;
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                if (url != null && !BLANK.equals(url)) cachedPageUrl = url;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url == null || BLANK.equals(url)) return;
                cachedPageUrl = url;
                SpiderDebug.log("webview-parse", "page finished key=%s from=%s url=%s title=%s", key, from, url, view.getTitle());
                evaluate(getScript(url), 0);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
                super.onReceivedError(view, request, error);
                SpiderDebug.log("webview-parse", "resource error main=%s code=%s desc=%s url=%s", request.isForMainFrame(), error.getErrorCode(), error.getDescription(), request.getUrl());
            }

            @Override
            @SuppressLint("WebViewClientOnReceivedSslError")
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.proceed();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) cachedPageUrl = request.getUrl().toString();
                return false;
            }
        };
    }

    private WebChromeClient webChromeClient() {
        return new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if (message != null) SpiderDebug.log("webview-console", "%s %s:%s %s", message.messageLevel(), message.sourceId(), message.lineNumber(), message.message());
                return super.onConsoleMessage(message);
            }
        };
    }

    private boolean addUrl(String url) {
        // 多个后台拦截线程并发调用，集合访问必须同步。
        synchronized (urls) {
            if (urls.size() > MAX_URLS) urls.clear();
            return urls.add(url);
        }
    }

    private void showDialog() {
        if (dialog != null || App.activity() == null) return;
        if (getParent() != null) ((ViewGroup) getParent()).removeView(this);
        dialog = WebDialog.create(this).show();
        App.removeCallbacks(timer);
    }

    private void hideDialog() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    @Override
    public void onDismiss(DialogInterface dialog) {
        stop(true);
    }

    private List<String> getScript(String url) {
        List<String> script = new ArrayList<>(Sniffer.getScript(Uri.parse(url)));
        if (TextUtils.isEmpty(click) || script.contains(click)) return script;
        script.add(0, click);
        return script;
    }

    private void evaluate(List<String> script, int index) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            App.post(() -> evaluate(script, index));
            return;
        }
        if (index >= script.size()) return;
        String js = script.get(index);
        if (TextUtils.isEmpty(js)) {
            evaluate(script, index + 1);
        } else {
            evaluateJavascript(js, value -> evaluate(script, index + 1));
        }
    }

    private boolean isAd(String host) {
        for (String ad : RuleConfig.get().getAds()) if (Util.containOrMatch(host, ad)) return true;
        return false;
    }

    private boolean isVideoFormat(String url) {
        try {
            if (!detect && url.equals(this.url)) return false;
            Spider spider = VodConfig.get().getSite(key).spider();
            if (spider.manualVideoCheck()) return spider.isVideoFormat(url);
            return Sniffer.isVideoFormat(url);
        } catch (Throwable ignored) {
            // 规则正则非法等异常不能从 shouldInterceptRequest 抛出去，
            // 否则整页嗅探中断；退回内置嗅探，仍失败就当不是视频。
            try {
                return Sniffer.isVideoFormat(url);
            } catch (Throwable ignoredAgain) {
                return false;
            }
        }
    }

    private void onParseAdd(Map<String, String> headers, String url) {
        ParseCallback cb = callbackRef.get();
        if (cb == null) return;
        // 子播放页接力嗅探：父页计时不能再把整条解析判失败（子页刚开始
        // 加载父页就超时，子页嗅到的直链会被 done 守卫丢弃）。停父页
        // 但不报错，子页自带计时。
        Map<String, String> merged = mergeHeaders(headers);
        App.removeCallbacks(timer);
        App.post(() -> CustomWebView.create(App.get()).start(key, from, merged, url, click, cb, false));
    }

    /** 嗅探成功头：页面头打底，实际媒体请求头覆盖；缺 UA/Referer 时补齐。 */
    private Map<String, String> mergeHeaders(Map<String, String> requestHeaders) {
        Map<String, String> merged = new java.util.HashMap<>();
        if (pageHeaders != null) merged.putAll(pageHeaders);
        if (requestHeaders != null) merged.putAll(requestHeaders);
        boolean hasUa = merged.keySet().stream().anyMatch(HttpHeaders.USER_AGENT::equalsIgnoreCase);
        String ua = cachedUserAgent;
        if (!hasUa && ua != null) merged.put(HttpHeaders.USER_AGENT, ua);
        boolean hasReferer = merged.keySet().stream().anyMatch(HttpHeaders.REFERER::equalsIgnoreCase);
        // 原 getUrl() 在后台线程直接崩进程；改读主线程缓存的当前页 URL。
        String current = cachedPageUrl;
        if (!hasReferer && current != null && current.startsWith("http")) merged.put(HttpHeaders.REFERER, current);
        return merged;
    }

    private void onParseSuccess(Map<String, String> headers, String url) {
        ParseCallback cb = callbackRef.getAndSet(null);
        if (cb != null) cb.onParseSuccess(mergeHeaders(headers), url, from);
        App.post(() -> stop(false));
    }

    private void onParseError() {
        ParseCallback cb = callbackRef.getAndSet(null);
        if (cb != null) cb.onParseError();
    }

    public void stop(boolean error) {
        // stopLoading/loadUrl/hideDialog 只能主线程：后台调用派发回主线程。
        if (Looper.myLooper() != Looper.getMainLooper()) {
            App.post(() -> stop(error));
            return;
        }
        if (stopped) return;
        stopped = true;
        hideDialog();
        stopLoading();
        loadUrl(BLANK);
        App.removeCallbacks(timer);
        if (error) onParseError();
        else callbackRef.set(null);
    }
}
