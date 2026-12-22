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
    /** 真正音乐站的站名标志：小酷┃音乐 / 易听┃音乐 / 酷听┃音乐 等。裸「听」不再算（听书/好听影视）。 */
    private static final String[] AUDIO_KEYWORDS = {"音乐", "音频"};
    /**
     * 非正规音乐源排除名单（Lin 2026-12-22 效果图确认）：带视频/非歌曲类站点一律不进音乐区，
     * 哪怕站名带「音乐」或 key 以 Music 开头（如 KTV┃音乐、跳舞┃教学、戏曲┃秒播、
     * 蜻蜓┃电台、轮回┃舞曲）。匹配站名（英文不分大小写）；分类名也共用此名单（见 MusicUnified）。
     */
    private static final String[] EXCLUDED_KEYWORDS = {
            "跳舞", "舞蹈", "广场舞", "戏曲", "电台", "舞曲", "ktv", "听书", "有声",
            "相声", "评书", "脱口秀", "视频", "影视", "电影", "电视剧", "直播", "秒播"
    };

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

    /**
     * 当前选中的 T4 站点（配置里已删则返回空 Site）。
     * 旧版本选中的若是现已排除的非正规源（跳舞/戏曲/KTV 等），同样视为未选中，
     * UI 的 ensure 逻辑会改选 audioSites() 第一个真音乐站，不会继续加载被排除的源。
     */
    public static Site currentSite() {
        Site site = VodConfig.get().getSite(siteKey());
        if (site != null && !site.isEmpty() && !isAudioSite(site)) return VodConfig.get().getSite("");
        return site;
    }

    /**
     * 统一音乐区的 T4 站点：只留真正音乐站（含 hide 的音乐站——配置常把音频站设 hide，
     * 只在音乐区展示）。不再兜底列全部非隐藏站点：没有音乐站就返回空，UI 提示无源，
     * 避免影视/视频站混进音乐首页。顺序保持配置顺序，混排/徽标都以此为准。
     */
    public static List<Site> audioSites() {
        List<Site> matched = new ArrayList<>();
        for (Site site : VodConfig.get().getSites()) {
            if (site == null || site.isEmpty()) continue;
            if (isAudioSite(site)) matched.add(site);
        }
        return matched;
    }

    /** 站名是否命中非正规源排除名单（跳舞/戏曲/电台/舞曲/KTV/听书等，英文不分大小写）。 */
    public static boolean isExcludedName(String name) {
        if (TextUtils.isEmpty(name)) return false;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        for (String keyword : EXCLUDED_KEYWORDS) if (lower.contains(keyword)) return true;
        return false;
    }

    public static boolean isAudioSite(Site site) {
        if (site == null) return false;
        String name = site.getName();
        // 排除名单优先于一切：KTV┃音乐 / 跳舞┃教学 这类哪怕 key 以 Music 开头也不进音乐区。
        if (isExcludedName(name)) return false;
        String key = site.getKey();
        if (!TextUtils.isEmpty(key) && key.regionMatches(true, 0, "Music", 0, 5)) return true;
        if (TextUtils.isEmpty(name)) return false;
        for (String keyword : AUDIO_KEYWORDS) if (name.contains(keyword)) return true;
        return false;
    }

    /**
     * 来源短名（徽标用）：🎼易听┃音乐🎼 → 易听，小酷┃音乐 → 小酷，酷听音乐 → 酷听。
     * 取 displayName 的竖线前段，再剥掉尾部「音乐/音频」；剥完为空则回退 displayName。
     */
    public static String shortName(Site site) {
        String display = displayName(site);
        if (TextUtils.isEmpty(display)) return "";
        String head = display.split("\\|")[0].trim();
        for (String suffix : new String[]{"音乐", "音频"}) {
            if (head.length() > suffix.length() && head.endsWith(suffix)) {
                head = head.substring(0, head.length() - suffix.length()).trim();
                break;
            }
        }
        return head.isEmpty() ? display : head;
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
        return resolve(track, false);
    }

    /**
     * 自动选可用高音质解析（统一搜索点歌用）：忽略上次音质下标偏好，
     * 在 playerContent 返回的多音质里按名称等级挑最高（无损FLAC &gt; 高品质320K &gt; 标准128K，
     * 名称看不懂时保持站点默认序）。后台线程调用，同 {@link #resolve(MusicTrack)}。
     */
    public static Resolved resolvePreferHighest(MusicTrack track) throws IOException {
        return resolve(track, true);
    }

    private static Resolved resolve(MusicTrack track, boolean preferHighest) throws IOException {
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
        int qualityIndex = preferHighest ? highestQualityIndex(qualityNames, result.getUrl().getPosition())
                : track.t4QualityIndex >= 0 ? track.t4QualityIndex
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

    /**
     * 音质名称等级（越大越好，统一层候选排序共用）：无损/FLAC=100、FLAC 24bit=110、
     * 320K/高品质/高音质=80、192K=65、128K/标准=50、未知=60（排在标准之上、320 之下，
     * 不因名字看不懂就被当最低）。null/空=60。
     */
    public static int qualityRank(String qualityName) {
        if (TextUtils.isEmpty(qualityName)) return 60;
        String name = qualityName.toLowerCase(java.util.Locale.ROOT);
        if (name.contains("24bit") || name.contains("24-bit") || name.contains("母带") || name.contains("hires") || name.contains("hi-res")) return 110;
        if (name.contains("无损") || name.contains("flac") || name.contains("ape") || name.contains("wav")) return 100;
        if (name.contains("320") || name.contains("高品质") || name.contains("高音质") || name.contains("极高")) return 80;
        if (name.contains("192")) return 65;
        if (name.contains("128") || name.contains("标准") || name.contains("普通") || name.contains("低")) return 50;
        return 60;
    }

    private static int highestQualityIndex(List<String> qualityNames, int fallback) {
        int best = fallback;
        int bestRank = -1;
        for (int i = 0; i < qualityNames.size(); i++) {
            int rank = qualityRank(qualityNames.get(i));
            if (rank > bestRank) {
                bestRank = rank;
                best = i;
            }
        }
        return best;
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
