package com.fongmi.android.tv.music;

import android.text.TextUtils;
import android.util.Base64;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.player.ParseJob;
import com.fongmi.android.tv.setting.AdultFilter;
import com.github.catvod.utils.Prefers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 点播音乐站点汇入层：配置源与脚本源里检测到的全部音乐/音频站点
 * （TVBox type=4 远程站点，也兼容 type=3 脚本站，含 KTV/电台/舞曲/戏曲/听书等
 * 非正规音乐站）统一汇入设置-点播多选列表（{@link #allMusicSites()}），
 * 用户逐站启用/停用并持久化；首页/搜索只用已启用站（{@link #audioSites()}），
 * 不再受当前配置源/脚本源切换影响。分类=歌单/榜单，详情集=歌曲，
 * 播放时走 {@link SiteApi#playerContent} 解析音频直链。
 * 正规音乐站默认启用，非正规站默认停用但可手动启用。
 */
public final class MusicT4 {

    private static final String KEY_MODE = "music_mode";
    private static final String KEY_SITE_KEY = "music_t4_site_key";
    private static final String KEY_SITE_NAME = "music_t4_site_name";
    private static final String KEY_QUALITY_INDEX = "music_t4_quality_index";
    /** 逐站启停持久化 key 前缀，后接站点 key 的 Base64Url 编码（key 可含任意字符）。 */
    private static final String KEY_SITE_ENABLED_PREFIX = "music_site_enabled_";
    private static final String MODE_T4 = "t4";
    private static final String MODE_LX = "lx";
    /** ParseJob 自带 15 秒超时，这里兜底等待上限 25 秒，避免解析卡死播放（旧值 120 秒过长）。 */
    private static final long PARSE_WAIT_SECONDS = 25;
    /**
     * 音乐站检测站名标志（放宽版）：正规音乐与非正规音频站都算检测到，
     * 是否默认启用由 {@link #EXCLUDED_KEYWORDS} 区分。裸「听」不算（好听影视）。
     * 英文词按小写子串匹配（ktv/music/audio/radio）。
     */
    private static final String[] AUDIO_KEYWORDS = {
            "音乐", "音频", "电台", "舞曲", "戏曲", "听书", "有声", "歌曲",
            "跳舞", "舞蹈", "广场舞", "相声", "评书", "脱口秀", "广播", "唱歌",
            "ktv", "music", "audio", "radio"
    };
    /**
     * 非正规音乐站标志：带视频/非歌曲类站点（如 KTV┃音乐、跳舞┃教学、戏曲┃秒播、
     * 蜻蜓┃电台、轮回┃舞曲、听书/有声）。这类站仍汇入设置列表供手动启用，
     * 但默认停用，不进首页/搜索；匹配站名（英文不分大小写）。
     * 分类名也共用此名单（见 MusicUnified：正规站的非正规分类仍隐藏，
     * 已手动启用的非正规站分类照常展示）。
     * 注意「视频/影视/直播/秒播」只作非正规标志、不作检测标志，
     * 避免纯影视站仅凭这些词被误检为音乐站。
     */
    private static final String[] EXCLUDED_KEYWORDS = {
            "跳舞", "舞蹈", "广场舞", "戏曲", "电台", "舞曲", "ktv", "听书", "有声",
            "相声", "评书", "脱口秀", "唱歌", "视频", "影视", "电影", "电视剧", "直播", "秒播"
    };
    /** 成人站英文整词标志（name/key 用）：sex/adult 等不能靠子串，防 essex/available 误杀。 */
    private static final Pattern ADULT_TOKEN = Pattern.compile(
            "(?i)(?<![a-z0-9])(sex|adult|nsfw|r18|r-18|18\\+|porn|hentai|xxx|jav|erotic|uncensored)(?![a-z0-9])");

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

    /** 旧单站模式选中站点：同时把它设为已启用，保证 currentSite()/audioSites() 口径一致。 */
    public static void setT4Site(Site site) {
        if (site == null) return;
        Prefers.put(KEY_MODE, MODE_T4);
        Prefers.put(KEY_SITE_KEY, site.getKey());
        Prefers.put(KEY_SITE_NAME, site.getName());
        setSiteEnabled(site, true);
    }

    public static String siteKey() {
        return Prefers.getString(KEY_SITE_KEY, "");
    }

    public static String siteName() {
        return Prefers.getString(KEY_SITE_NAME, "");
    }

    /**
     * 当前选中的 T4 站点（旧单站页用）：选中站仍在汇入列表且已启用时返回它，
     * 否则回退第一个已启用站；没有已启用站返回空 Site。
     * 非正规站手动启用后同样可作当前站；成人站（过滤开时）永不返回。
     */
    public static Site currentSite() {
        List<Site> enabled = audioSites();
        for (Site site : enabled) if (site.getKey().equals(siteKey())) return site;
        return enabled.isEmpty() ? VodConfig.get().getSite("") : enabled.get(0);
    }

    /**
     * 全部检测到的音乐站（设置-点播多选列表用）：配置源（getConfigSites）+
     * 脚本源（getPySites）合并，按站点 key 去重（配置源优先），
     * 不受当前配置源/脚本源切换影响。含 KTV/电台/舞曲/戏曲/听书等非正规站，
     * 也含 hide 的音乐站（配置常把音频站设 hide，只在音乐区展示）；
     * 成人过滤开启时成人站整站隐藏（不出现在列表、也无法手动启用）。
     * 顺序：配置源原序在前，脚本源原序在后。
     */
    public static List<Site> allMusicSites() {
        List<Site> matched = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        collectMusicSites(VodConfig.get().getConfigSites(), matched, seen);
        collectMusicSites(VodConfig.get().getPySites(), matched, seen);
        return matched;
    }

    private static void collectMusicSites(List<Site> sites, List<Site> matched, Set<String> seen) {
        if (sites == null) return;
        for (Site site : sites) {
            if (site == null || site.isEmpty() || TextUtils.isEmpty(site.getKey())) continue;
            if (!isAudioSite(site)) continue;
            if (isAdultMusicSite(site)) continue;
            if (seen.add(site.getKey())) matched.add(site);
        }
    }

    /**
     * 已启用音乐站（首页混排/统一搜索用）：{@link #allMusicSites()} 里
     * {@link #isSiteEnabled(Site)} 为真的站，多源同时参与，
     * 不再受当前脚本源/配置源切换影响。没有已启用站就返回空，UI 提示无源，
     * 不兜底列全部站点，避免影视/视频站混进音乐首页。
     */
    public static List<Site> audioSites() {
        List<Site> enabled = new ArrayList<>();
        for (Site site : allMusicSites()) if (isSiteEnabled(site)) enabled.add(site);
        return enabled;
    }

    /**
     * 该站是否已启用（设置多选状态）：用户手动设置过则以持久化值为准；
     * 从未设置过则正规音乐站默认启用、非正规站（KTV/电台/舞曲/戏曲/听书等）默认停用。
     * 成人站（过滤开时）恒为停用。null/空站返回 false。
     */
    public static boolean isSiteEnabled(Site site) {
        if (site == null || site.isEmpty() || TextUtils.isEmpty(site.getKey())) return false;
        if (isAdultMusicSite(site)) return false;
        return Prefers.getBoolean(enabledKey(site.getKey()), isRegularSite(site));
    }

    /** 启用/停用一个音乐站并持久化（多选，逐站独立）；成人站过滤开时不接受启用。 */
    public static void setSiteEnabled(Site site, boolean enabled) {
        if (site == null || TextUtils.isEmpty(site.getKey())) return;
        if (enabled && isAdultMusicSite(site)) return;
        Prefers.put(enabledKey(site.getKey()), enabled);
    }

    private static String enabledKey(String siteKey) {
        // android.util.Base64（URL_SAFE|NO_WRAP|NO_PADDING）：老电视 API 也可用。
        return KEY_SITE_ENABLED_PREFIX + Base64.encodeToString(
                siteKey.getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    /** 站名是否命中非正规站标志（跳舞/戏曲/电台/舞曲/KTV/听书等，英文不分大小写）。 */
    public static boolean isExcludedName(String name) {
        if (TextUtils.isEmpty(name)) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String keyword : EXCLUDED_KEYWORDS) if (lower.contains(keyword)) return true;
        return false;
    }

    /**
     * 是否检测为音乐/音频站（含非正规站）：key 含 Music/Audio（不分大小写），
     * 或站名含音乐/音频/电台/舞曲/戏曲/KTV/听书/有声等标志。
     * 注意 KTV┃音乐、跳舞┃教学这类非正规站也返回 true——是否进首页/搜索
     * 由 {@link #isSiteEnabled(Site)} 决定，不再靠检测排除。
     */
    public static boolean isAudioSite(Site site) {
        if (site == null) return false;
        String key = site.getKey() == null ? "" : site.getKey().toLowerCase(Locale.ROOT);
        if (key.contains("music") || key.contains("audio")) return true;
        String name = site.getName();
        if (TextUtils.isEmpty(name)) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String keyword : AUDIO_KEYWORDS) if (lower.contains(keyword)) return true;
        return false;
    }

    /** 是否正规音乐站（检测到且站名不命中非正规标志）：默认启用口径，设置列表分组/标注用。 */
    public static boolean isRegularSite(Site site) {
        return isAudioSite(site) && !isExcludedName(site.getName());
    }

    /**
     * 成人音乐站判定（成人过滤开启时才为真）：站名/key/api/homePage 明确成人词、
     * 英文成人整词、或 api/ext/homePage 成人域名。只用音乐口径（明确词+域名），
     * 不套视频最严泛词子串，避免听书/戏曲站因 api 路径含 hot 等子串被整站误杀；
     * 真成人站（成人音乐/色情电台/porn 域名等）仍整站隐藏。
     */
    public static boolean isAdultMusicSite(Site site) {
        if (site == null || !AdultFilter.isEnabled()) return false;
        if (AdultFilter.matchesExplicit(site.getName(), site.getKey(), site.getApi(), site.getHomePage())) return true;
        if (ADULT_TOKEN.matcher(site.getName() == null ? "" : site.getName()).find()) return true;
        if (ADULT_TOKEN.matcher(site.getKey() == null ? "" : site.getKey()).find()) return true;
        return AdultFilter.isAdultUrl(site.getApi())
                || AdultFilter.isAdultUrl(site.getExt())
                || AdultFilter.isAdultUrl(site.getHomePage());
    }

    /**
     * 来源短名（徽标用）：🎼易听┃音乐🎼 → 易听，小酷┃音乐 → 小酷，酷听音乐 → 酷听，
     * 蜻蜓┃电台 → 蜻蜓，KTV┃音乐 → KTV。
     * 取 displayName 的竖线前段，再剥掉尾部音乐类后缀；剥完为空则回退 displayName。
     */
    public static String shortName(Site site) {
        String display = displayName(site);
        if (TextUtils.isEmpty(display)) return "";
        String head = display.split("\\|")[0].trim();
        for (String suffix : new String[]{"音乐", "音频", "电台", "舞曲", "戏曲", "听书", "有声", "广播"}) {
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
        return resolve(track, true, -1);
    }

    /**
     * 指定音质下标解析（播放器报错后换音质用）：最高音质地址播不了时，
     * 按下标逐个试其余音质，而不是整首歌直接失败。下标越界时钳制到可用范围。
     */
    public static Resolved resolveQuality(MusicTrack track, int qualityIndex) throws IOException {
        return resolve(track, false, qualityIndex);
    }

    private static Resolved resolve(MusicTrack track, boolean preferHighest) throws IOException {
        return resolve(track, preferHighest, -1);
    }

    private static Resolved resolve(MusicTrack track, boolean preferHighest, int forcedQualityIndex) throws IOException {
        if (track == null || !track.isT4()) throw new IOException("不是 T4 歌曲");
        // 成人过滤开时成人站歌曲不解析（旧收藏/队列里的成人站歌曲同样拦）。
        Site owner = VodConfig.get().getSite(track.t4SiteKey);
        if (owner != null && !owner.isEmpty() && isAdultMusicSite(owner)) throw new IOException("该来源已被成人过滤屏蔽");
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
        int qualityIndex = forcedQualityIndex >= 0 ? forcedQualityIndex
                : preferHighest ? highestQualityIndex(qualityNames, result.getUrl().getPosition())
                : track.t4QualityIndex >= 0 ? track.t4QualityIndex
                : Prefers.getInt(KEY_QUALITY_INDEX, result.getUrl().getPosition());
        if (qualityIndex < 0 || qualityIndex >= Math.max(valueCount, 1)) qualityIndex = Math.min(result.getUrl().getPosition(), Math.max(valueCount - 1, 0));
        if (valueCount > 0) result.getUrl().set(qualityIndex);
        track.t4QualityNames = new ArrayList<>(qualityNames);
        track.t4QualityIndex = qualityIndex;
        if (result.needParse() || result.shouldUseParse()) {
            Resolved parsed = parseWithJob(result);
            String parsedUrl = parsed == null ? null : LxHost.normalizeUrl(parsed.url);
            if (parsedUrl != null) return new Resolved(parsedUrl, parsed.headers, qualityNames, qualityIndex);
            // 解析失败兜底：站点给的本身是 http 直链就直接用。
            String realUrl = LxHost.normalizeUrl(result.getRealUrl());
            if (realUrl != null) {
                return new Resolved(realUrl, result.getHeader(), qualityNames, qualityIndex);
            }
            throw new IOException("播放地址解析失败，请换一首或换线路");
        }
        String url = LxHost.normalizeUrl(result.getUrl().v());
        if (url == null) url = LxHost.normalizeUrl(result.getRealUrl());
        // 空/无效地址（提示文字、相对路径、非 http 协议）不丢给播放器报 Source error，
        // 在这里抛错，统一层据此自动换线路/换音质/换源。
        if (url == null) throw new IOException("站点解析失败：返回了无效的播放地址");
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
