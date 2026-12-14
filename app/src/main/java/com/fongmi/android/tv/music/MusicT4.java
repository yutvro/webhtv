package com.fongmi.android.tv.music;

import android.text.TextUtils;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.player.ParseJob;
import com.github.catvod.utils.Prefers;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 羊壳式 T4 音乐模式：音乐来自订阅配置里的音频站点（TVBox type=4 远程站点，
 * 也兼容 type=3 脚本站），分类=歌单/榜单，详情集=歌曲，
 * 播放时走 {@link SiteApi#playerContent} 解析音频直链。
 * 与洛雪音源模式互斥切换，选择持久化在 Prefers。
 */
public final class MusicT4 {

    private static final String KEY_MODE = "music_mode";
    private static final String KEY_SITE_KEY = "music_t4_site_key";
    private static final String KEY_SITE_NAME = "music_t4_site_name";
    private static final String KEY_QUALITY_INDEX = "music_t4_quality_index";
    private static final String MODE_T4 = "t4";
    private static final String MODE_LX = "lx";
    /** ParseJob 自带超时，这里再兜底一个等待上限，避免解析卡死播放。 */
    private static final long PARSE_WAIT_SECONDS = 120;
    private static final String[] AUDIO_KEYWORDS = {"音乐", "电台", "舞曲", "听", "音频"};

    private MusicT4() {
    }

    /** 一次解析结果：音频直链 + 请求头。 */
    public static final class Resolved {
        public final String url;
        public final Map<String, String> headers;
        /** playerContent 多音质名（Url values 的 n），单音质时为空。 */
        public final List<String> qualityNames;
        public final int qualityIndex;

        public Resolved(String url, Map<String, String> headers) {
            this(url, headers, new ArrayList<>(), 0);
        }

        public Resolved(String url, Map<String, String> headers, List<String> qualityNames, int qualityIndex) {
            this.url = url;
            this.headers = headers == null ? new HashMap<>() : headers;
            this.qualityNames = qualityNames == null ? new ArrayList<>() : qualityNames;
            this.qualityIndex = qualityIndex;
        }
    }

    public static boolean isT4Mode() {
        return MODE_T4.equals(Prefers.getString(KEY_MODE, MODE_LX));
    }

    public static void setLxMode() {
        Prefers.put(KEY_MODE, MODE_LX);
    }

    public static void setT4Site(Site site) {
        if (site == null) return;
        Prefers.put(KEY_MODE, MODE_T4);
        Prefers.put(KEY_SITE_KEY, site.getKey());
        Prefers.put(KEY_SITE_NAME, site.getName());
    }

    public static String siteKey() {
        return Prefers.getString(KEY_SITE_KEY, "");
    }

    public static String siteName() {
        return Prefers.getString(KEY_SITE_NAME, "");
    }

    /** 当前选中的 T4 站点（配置里已删则返回空 Site）。 */
    public static Site currentSite() {
        return VodConfig.get().getSite(siteKey());
    }

    /**
     * 数据源弹窗里展示的站点：音频站优先（含 hide 的音频站——配置常把音频站设 hide，
     * 只在音乐区展示；非音频隐藏站仍排除），没有匹配时列全部非隐藏站点兜底。
     * VodConfig.getSites() 本身不按 hide/indexs 过滤，之前列不出是这里把 hide 全滤了。
     */
    public static List<Site> audioSites() {
        List<Site> all = new ArrayList<>();
        List<Site> matched = new ArrayList<>();
        for (Site site : VodConfig.get().getSites()) {
            if (site == null || site.isEmpty()) continue;
            if (isAudioSite(site)) matched.add(site);
            else if (!site.isHide()) all.add(site);
        }
        return matched.isEmpty() ? all : matched;
    }

    public static boolean isAudioSite(Site site) {
        if (site == null) return false;
        String name = site.getName();
        // 听书是有声书不是音乐，名字带听书的排除（哪怕 key 以 Music 开头）。
        if (!TextUtils.isEmpty(name) && name.contains("听书")) return false;
        String key = site.getKey();
        if (!TextUtils.isEmpty(key) && key.regionMatches(true, 0, "Music", 0, 5)) return true;
        if (TextUtils.isEmpty(name)) return false;
        for (String keyword : AUDIO_KEYWORDS) if (name.contains(keyword)) return true;
        return false;
    }

    /**
     * 音乐区展示名：去掉 emoji 与装饰符，全角竖线换半角。
     * 例：🎼易听┃音乐🎼 → 易听|音乐。清理后为空则回退原名。
     */
    public static String displayName(Site site) {
        String name = site == null ? "" : site.getName();
        if (TextUtils.isEmpty(name)) return "";
        String cleaned = name.replace('┃', '|').replace('│', '|').replace('｜', '|');
        StringBuilder sb = new StringBuilder();
        cleaned.codePoints().forEach(cp -> {
            // 保留中日韩文字、字母数字、| 与常见标点，其余（emoji/符号/装饰）丢弃。
            if (Character.isLetterOrDigit(cp) || cp == '|' || cp == ' ' || cp == '-' || cp == '·') sb.appendCodePoint(cp);
        });
        String result = sb.toString().replaceAll("\\s+", " ").trim();
        result = result.replaceAll("^[|\\s-]+", "").replaceAll("[|\\s-]+$", "").trim();
        return result.isEmpty() ? name : result;
    }

    /** 站点类型标注：T4 / 脚本站 / T1 等。 */
    public static String typeLabel(Site site) {
        int type = site == null || site.getType() == null ? 0 : site.getType();
        if (type == 4) return "T4 站点";
        if (type == 3) return "脚本站";
        return "T" + type + " 站点";
    }

    /**
     * 解析 T4 歌曲播放地址。必须在后台线程调用：
     * playerContent 是网络请求，parse=1/jx 时还要等主线程 ParseJob 回调。
     */
    public static Resolved resolve(MusicTrack track) throws IOException {
        if (track == null || !track.isT4()) throw new IOException("不是 T4 歌曲");
        Result result;
        try {
            result = SiteApi.playerContent(track.t4SiteKey, track.t4Flag == null ? "" : track.t4Flag, track.t4EpisodeUrl);
        } catch (Exception e) {
            throw new IOException("站点解析失败：" + messageOf(e));
        }
        if (result == null || TextUtils.isEmpty(result.getRealUrl())) {
            throw new IOException("站点解析失败：没有返回播放地址");
        }
        if (result.getDrm() != null) throw new IOException("该歌曲带 DRM，无法播放");
        // 音质不在详情线路里：playerContent 的 url 是多值数组（名称/地址对，
        // 与视频清晰度同机制），之前只取 v() 第一个，羊壳能选我们选不了就是这里丢的。
        List<String> qualityNames = new ArrayList<>();
        int valueCount = result.getUrl().getValues().size();
        for (int i = 0; i < valueCount; i++) {
            String name = result.getUrl().n(i);
            qualityNames.add(TextUtils.isEmpty(name) ? "音质" + (i + 1) : name.trim());
        }
        int qualityIndex = track.t4QualityIndex >= 0 ? track.t4QualityIndex
                : Prefers.getInt(KEY_QUALITY_INDEX, result.getUrl().getPosition());
        if (qualityIndex < 0 || qualityIndex >= Math.max(valueCount, 1)) qualityIndex = Math.min(result.getUrl().getPosition(), Math.max(valueCount - 1, 0));
        if (valueCount > 0) result.getUrl().set(qualityIndex);
        track.t4QualityNames = new ArrayList<>(qualityNames);
        track.t4QualityIndex = qualityIndex;
        if (result.needParse() || result.shouldUseParse()) {
            Resolved parsed = parseWithJob(result);
            if (parsed != null && !TextUtils.isEmpty(parsed.url)) return new Resolved(parsed.url, parsed.headers, qualityNames, qualityIndex);
            // 解析失败兜底：站点给的本身是 http 直链就直接用。
            String realUrl = result.getRealUrl();
            if (realUrl.startsWith("http://") || realUrl.startsWith("https://")) {
                return new Resolved(realUrl, result.getHeader(), qualityNames, qualityIndex);
            }
            throw new IOException("播放地址解析失败，请换一首或换线路");
        }
        String url = result.getUrl().v();
        if (TextUtils.isEmpty(url)) url = result.getRealUrl();
        if (TextUtils.isEmpty(url)) throw new IOException("站点解析失败：没有返回播放地址");
        return new Resolved(url, result.getHeader(), qualityNames, qualityIndex);
    }

    /** 记住用户选的音质下标，下一首同源歌曲默认用它（超出范围时 resolve 里钳制）。 */
    public static void setQualityIndex(int index) {
        Prefers.put(KEY_QUALITY_INDEX, index);
    }

    /** 与 BatchDownloadResolver 同款：后台线程等 ParseJob 在主线程回调。 */
    private static Resolved parseWithJob(Result result) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Resolved> resolved = new AtomicReference<>();
        ParseJob job = ParseJob.create(new ParseCallback() {
            @Override
            public void onParseSuccess(Map<String, String> headers, String url, String from) {
                if (!TextUtils.isEmpty(url)) resolved.set(new Resolved(url, headers));
                latch.countDown();
            }

            @Override
            public void onParseError() {
                latch.countDown();
            }
        });
        job.start(result, result.shouldUseParse());
        try {
            latch.await(PARSE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            job.stop();
        }
        return resolved.get();
    }

    private static String messageOf(Exception e) {
        String message = e == null ? "" : e.getMessage();
        return TextUtils.isEmpty(message) ? "网络异常" : message;
    }
}
