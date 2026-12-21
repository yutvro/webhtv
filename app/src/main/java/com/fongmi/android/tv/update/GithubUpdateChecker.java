package com.fongmi.android.tv.update;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.widget.Button;

import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.FragmentActivity;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.BuildConfig;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.utils.Util;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 检查 yutvro/webhtv 的在线更新：最新成功 Actions 构建与最新 Release 都查，取较新者。
 * 仓库目前只有 Actions artifact（下载需登录 GitHub），弹窗给 run 页面链接 + artifact 名；
 * 若以后发 Release 且有对应 flavor 的 apk asset，则给 asset 直链。
 * 国内直连 GitHub 失败时，自动用 https://gh-proxy.org/ 前缀重试（API 与下载链接都一样）。
 */
public final class GithubUpdateChecker {

    private static final String REPO = "yutvro/webhtv";
    private static final String API_BASE = "https://api.github.com/repos/" + REPO;
    private static final String RUNS_API = API_BASE + "/actions/runs?status=success&branch=main&per_page=10";
    private static final String LATEST_RELEASE_API = API_BASE + "/releases/latest";
    private static final String PROXY_PREFIX = "https://gh-proxy.org/";
    private static final String WORKFLOW_NAME = "Android Debug";
    private static final long DIRECT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(8);
    private static final long PROXY_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(12);
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    // versionName 里的构建时间戳：1.0.0-yyyyMMddHHmm
    private static final Pattern STAMP_PATTERN = Pattern.compile("(20\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])(?:[01]\\d|2[0-3])[0-5]\\d)");
    private static final AtomicBoolean CHECKING = new AtomicBoolean(false);

    private GithubUpdateChecker() {
    }

    private static final class Candidate {
        long stamp;
        int runNumber;
        String tag;
        String fileName;
        String url;
        boolean directAsset;
    }

    private static final class Fetch {
        int code;
        String body;
        boolean rateLimited;

        boolean ok() {
            return code >= 200 && code < 300 && !TextUtils.isEmpty(body);
        }

        boolean notFound() {
            return code == 404;
        }
    }

    public static void check(FragmentActivity activity) {
        if (activity == null) return;
        if (!CHECKING.compareAndSet(false, true)) {
            Notify.show(R.string.update_check);
            return;
        }
        Notify.show(R.string.update_check);
        Task.execute(() -> {
            Candidate newest = null;
            boolean runsOk = false;
            boolean rateLimited = false;
            try {
                Fetch runs = fetch(RUNS_API);
                rateLimited |= runs.rateLimited;
                if (runs.ok()) {
                    runsOk = true;
                    newest = newer(newest, parseRuns(runs.body));
                }
                Fetch release = fetch(LATEST_RELEASE_API);
                rateLimited |= release.rateLimited;
                if (release.ok()) newest = newer(newest, parseRelease(release.body));
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                CHECKING.set(false);
            }
            Candidate result = newest;
            boolean ok = runsOk;
            boolean limited = rateLimited;
            App.post(() -> showResult(activity, result, ok, limited));
        });
    }

    private static Candidate newer(Candidate a, Candidate b) {
        if (a == null) return b;
        if (b == null) return a;
        if (b.stamp != a.stamp) return b.stamp > a.stamp ? b : a;
        // 时间相同优先 Release 直链，省去登录下 artifact
        return b.directAsset && !a.directAsset ? b : a;
    }

    private static void showResult(FragmentActivity activity, Candidate candidate, boolean runsOk, boolean rateLimited) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (candidate != null && candidate.stamp > currentStamp()) {
            showNewVersion(activity, candidate);
        } else if (runsOk && candidate != null) {
            // 只有主来源（Actions 构建）查到了，才敢说已是最新；Release 旧包不能证明没有更新的构建
            Notify.show(R.string.update_latest);
        } else if (runsOk) {
            Notify.show(R.string.update_no_build);
        } else {
            Notify.show(rateLimited ? R.string.update_rate_limited : R.string.update_failed);
        }
    }

    private static void showNewVersion(FragmentActivity activity, Candidate candidate) {
        String proxyUrl = PROXY_PREFIX + candidate.url;
        StringBuilder message = new StringBuilder();
        message.append(activity.getString(R.string.update_current_version, BuildConfig.VERSION_NAME)).append("\n");
        if (candidate.directAsset) {
            message.append(activity.getString(R.string.update_latest_release, candidate.tag, formatStamp(candidate.stamp))).append("\n\n");
            message.append(activity.getString(R.string.update_asset_hint, candidate.fileName, candidate.url));
        } else {
            message.append(activity.getString(R.string.update_latest_build, candidate.runNumber, formatStamp(candidate.stamp))).append("\n\n");
            message.append(activity.getString(R.string.update_artifact_hint, candidate.fileName, candidate.url));
        }
        message.append("\n\n").append(activity.getString(R.string.update_proxy_link, proxyUrl));
        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.update_new_found)
                .setMessage(message.toString())
                .setPositiveButton(R.string.update_open_download, null)
                .setNeutralButton(R.string.update_open_proxy, null)
                .setNegativeButton(R.string.dialog_close, null)
                .create();
        dialog.show();
        // 打开链接失败（如电视无浏览器）时不关弹窗，链接还留在屏幕上可照着输入
        Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        positive.setOnClickListener(v -> openUrl(activity, dialog, candidate.url));
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> openUrl(activity, dialog, proxyUrl));
        positive.requestFocus();
    }

    private static void openUrl(FragmentActivity activity, AlertDialog dialog, String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            dialog.dismiss();
        } catch (ActivityNotFoundException e) {
            Notify.show(R.string.update_open_failed);
        }
    }

    /** 先直连，失败（网络错误/非 2xx，404 除外）再走 gh-proxy 前缀重试；限流时代理出口 IP 不同，也值得重试。 */
    private static Fetch fetch(String url) {
        Fetch direct = fetchOnce(url, DIRECT_TIMEOUT_MS);
        if (direct.ok() || direct.notFound()) return direct;
        Fetch proxy = fetchOnce(PROXY_PREFIX + url, PROXY_TIMEOUT_MS);
        if (proxy.ok() || proxy.notFound()) return proxy;
        proxy.rateLimited |= direct.rateLimited;
        return proxy;
    }

    private static Fetch fetchOnce(String url, long timeoutMs) {
        Fetch fetch = new Fetch();
        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "yingshi-android")
                .build();
        OkHttpClient client = UpdateHttp.client().newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build();
        try (Response response = client.newCall(request).execute()) {
            fetch.code = response.code();
            ResponseBody body = response.body();
            if (body != null && body.contentLength() <= MAX_BODY_BYTES) fetch.body = body.string();
            if (fetch.body != null && fetch.body.length() > MAX_BODY_BYTES) fetch.body = null;
            fetch.rateLimited = (fetch.code == 403 || fetch.code == 429)
                    && ("0".equals(response.header("X-RateLimit-Remaining"))
                    || (fetch.body != null && fetch.body.contains("rate limit")));
        } catch (IOException e) {
            e.printStackTrace();
        }
        return fetch;
    }

    private static Candidate parseRuns(String body) {
        try {
            JSONArray runs = new JSONObject(body).optJSONArray("workflow_runs");
            if (runs == null) return null;
            // 只认 Android Debug 构建，免得清理等其它 workflow 的成功记录冒充新版
            return pickRun(runs);
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    private static Candidate pickRun(JSONArray runs) {
        for (int i = 0; i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run == null) continue;
            if (!"success".equals(run.optString("conclusion"))) continue;
            if (!WORKFLOW_NAME.equals(run.optString("name"))) continue;
            // 与当前安装包同一提交的构建不是新版
            if (!TextUtils.isEmpty(BuildConfig.GIT_REVISION) && BuildConfig.GIT_REVISION.equals(run.optString("head_sha"))) continue;
            long stamp = isoToStamp(run.optString("created_at"));
            if (stamp <= 0) continue;
            Candidate candidate = new Candidate();
            candidate.stamp = stamp;
            candidate.runNumber = run.optInt("run_number");
            candidate.fileName = artifactName();
            candidate.url = run.optString("html_url");
            if (TextUtils.isEmpty(candidate.url)) candidate.url = "https://github.com/" + REPO + "/actions/runs/" + run.optLong("id");
            candidate.directAsset = false;
            return candidate;
        }
        return null;
    }

    private static Candidate parseRelease(String body) {
        try {
            JSONObject release = new JSONObject(body);
            JSONArray assets = release.optJSONArray("assets");
            if (assets == null) return null;
            String flavor = Util.isLeanback() ? "leanback" : "mobile";
            String abi = Util.isLeanback() ? "armeabi" : "arm64";
            JSONObject best = null;
            int bestScore = -1;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = asset.optString("name").toLowerCase(Locale.ROOT);
                if (!name.endsWith(".apk") || !name.contains(flavor)) continue;
                if (TextUtils.isEmpty(asset.optString("browser_download_url"))) continue;
                int score = name.contains(abi) ? 1 : 0;
                if (score > bestScore) {
                    bestScore = score;
                    best = asset;
                }
            }
            if (best == null) return null;
            Candidate candidate = new Candidate();
            candidate.fileName = best.optString("name");
            candidate.tag = release.optString("tag_name");
            if (TextUtils.isEmpty(candidate.tag)) candidate.tag = candidate.fileName;
            candidate.url = best.optString("browser_download_url");
            candidate.directAsset = true;
            candidate.stamp = extractStamp(candidate.tag);
            if (candidate.stamp <= 0) candidate.stamp = extractStamp(candidate.fileName);
            if (candidate.stamp <= 0) candidate.stamp = isoToStamp(release.optString("published_at"));
            return candidate.stamp > 0 ? candidate : null;
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    private static String artifactName() {
        return Util.isLeanback() ? "tv-leanback-debug-apk" : "tv-mobile-debug-apk";
    }

    private static long currentStamp() {
        long stamp = extractStamp(BuildConfig.VERSION_NAME);
        return stamp > 0 ? stamp : extractStamp(BuildConfig.BUILD_TIME);
    }

    static long extractStamp(String text) {
        if (TextUtils.isEmpty(text)) return 0;
        Matcher matcher = STAMP_PATTERN.matcher(text);
        if (!matcher.find()) return 0;
        try {
            return Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** GitHub 时间为 UTC ISO8601，转成与 versionName 相同的 Asia/Shanghai yyyyMMddHHmm 数值再比较。 */
    static long isoToStamp(String iso) {
        if (TextUtils.isEmpty(iso)) return 0;
        try {
            SimpleDateFormat parser = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
            parser.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date date = parser.parse(iso);
            if (date == null) return 0;
            SimpleDateFormat formatter = new SimpleDateFormat("yyyyMMddHHmm", Locale.ROOT);
            formatter.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
            return Long.parseLong(formatter.format(date));
        } catch (Exception e) {
            return 0;
        }
    }

    private static String formatStamp(long stamp) {
        String text = String.valueOf(stamp);
        if (text.length() != 12) return text;
        return text.substring(0, 4) + "-" + text.substring(4, 6) + "-" + text.substring(6, 8)
                + " " + text.substring(8, 10) + ":" + text.substring(10, 12);
    }
}
