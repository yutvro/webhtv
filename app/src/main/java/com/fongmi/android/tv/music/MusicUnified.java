package com.fongmi.android.tv.music;

import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.music.api.AppleMusicApi;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicAlbum;
import com.fongmi.android.tv.music.bean.MusicArtist;
import com.fongmi.android.tv.music.bean.MusicChart;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.setting.AdultFilter;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 音乐统一逻辑层（手机 + TV 共用，UI 只负责展示与颜色）：
 * 首页不用切换数据源——全部已启用音乐站（配置源+脚本源汇入后多选启用，
 * 见 {@link MusicT4#audioSites()}，含手动启用的 KTV/电台/舞曲/戏曲等）
 * 与洛雪五平台（仅有已启用洛雪源时）的分类、歌单/榜单并行拉取、混排展示，
 * 每项带来源徽标（sourceLabel），并汇总热歌榜歌曲（{@link Home#hotTracks}）；
 * 只有洛雪、没有 T4 站时首页/分类/热歌榜照常工作，不报无源。
 * 统一搜索只搜已启用 T4 站 + 洛雪五平台元数据，同名同歌手合并去重、
 * 保留多源候选与音质信息；点歌播放解析按音质排序逐个候选容灾
 * （T4 站内先试高音质线路，失败换源；洛雪候选内部再走 {@link LxHost} 多音源容灾）。
 *
 * <p>线程约定：所有异步方法的回调都在主线程（App.post 投递），callback 不可为 null；
 * *Sync 方法必须在后台线程调用。
 * 每个异步方法返回 {@link Token}，页面切换/新请求时调用 token.cancel()，
 * 迟到结果不会再回调（网络请求本身不中断，只是结果被丢弃，防串页）。
 * 单源失败不拖垮整体：失败源记入快照的 failedSources，其余源照常陆续回调 onUpdate，
 * 全部源结束时再回调一次 complete=true 的 onUpdate。
 *
 * <p>成人过滤不绕过：T4 数据全部经 SiteApi（内部 AdultFilter + 黑名单，音乐口径不变），
 * 洛雪平台歌单/榜单/歌手与歌曲、T4 歌曲名再按 AdultFilter 明确成人词口径复查一遍，
 * 热歌榜同样过滤。
 */
public final class MusicUnified {

    private static final int MAX_SEARCH_VODS_PER_SITE = 8;
    private static final int MAX_SEARCH_TRACKS_PER_SITE = 60;
    private static final int MAX_SEARCH_TRACKS_PER_PLATFORM = 30;
    private static final int MAX_CANDIDATES_PER_TRACK = 12;
    /** 首页每平台带入混排的歌单/榜单上限（分类页再拉全量），防五平台整段霸屏。 */
    private static final int MAX_HOME_PLAYLISTS_PER_PLATFORM = 15;
    private static final int MAX_HOME_CHARTS_PER_PLATFORM = 5;
    /** 热歌榜：单源最多取的歌曲数与合并后总上限。 */
    private static final int MAX_HOT_TRACKS_PER_SOURCE = 20;
    private static final int MAX_HOT_TRACKS = 50;
    /** 洛雪伪站点 key 前缀：lx:wy / lx:tx / lx:kw / lx:kg / lx:mg。 */
    private static final String LX_SITE_PREFIX = "lx:";
    /** Item.kind 取值：T4 歌单与洛雪四类。 */
    public static final String KIND_T4 = "t4";
    public static final String KIND_PLAYLIST = "playlist";
    public static final String KIND_CHART = "chart";
    public static final String KIND_ARTIST = "artist";
    public static final String KIND_ALBUM = "album";

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(8, runnable -> {
        Thread thread = new Thread(runnable, "music-unified");
        thread.setDaemon(true);
        return thread;
    });
    /** 同一站点的 SiteApi 调用串行化（脚本站 spider 非线程安全），不同站点并行。 */
    private static final Map<String, Object> SITE_LOCKS = new ConcurrentHashMap<>();

    private MusicUnified() {
    }

    // ---------- 令牌与回调 ----------

    /** 请求令牌：cancel 后该请求的全部回调被抑制。UI 在切页/发起新请求时取消旧令牌。 */
    public static final class Token {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        public void cancel() {
            cancelled.set(true);
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    public interface HomeCallback {
        /** 主线程回调；陆续到达多次，最后一次 snapshot.complete=true。 */
        void onUpdate(Home snapshot);

        /** 主线程回调；仅致命错误（如无可用音乐源），此时不再有 onUpdate。 */
        void onError(String message);
    }

    public interface CategoryCallback {
        void onUpdate(CategoryPage snapshot);

        void onError(String message);
    }

    public interface SearchCallback {
        void onUpdate(SearchResult snapshot);

        void onError(String message);
    }

    public interface TracksCallback {
        void onSuccess(List<MusicTrack> tracks);

        void onError(String message);
    }

    public interface ResolveCallback {
        void onSuccess(ResolvedTrack resolved);

        void onError(String message);
    }

    // ---------- 数据模型 ----------

    /** 统一分类（歌单/榜单/歌手/新碟/其它原名）：内部保留每个站对应的 typeId。 */
    public static final class Category {
        public final String id;
        public final String name;
        public final List<SiteCategory> sites;

        Category(String id, String name, List<SiteCategory> sites) {
            this.id = id;
            this.name = name;
            this.sites = sites;
        }
    }

    /**
     * 统一分类在单个来源上的映射：T4 站为真实 siteKey+typeId；
     * 洛雪为伪站点（siteKey="lx:"+platformId，typeId=kind，
     * 如歌单=playlist、榜单=chart、歌手=artist、新碟=album）。
     */
    public static final class SiteCategory {
        public final String siteKey;
        public final String sourceLabel;
        public final String typeId;
        public final String typeName;
        /** 洛雪平台 id（wy/tx/kw/kg/mg）；T4 站为空。 */
        public final String platformId;
        /** {@link #KIND_T4} 或洛雪 kind（playlist/chart/artist/album）。 */
        public final String kind;

        SiteCategory(String siteKey, String sourceLabel, String typeId, String typeName) {
            this(siteKey, sourceLabel, typeId, typeName, "", KIND_T4);
        }

        SiteCategory(String siteKey, String sourceLabel, String typeId, String typeName,
                     String platformId, String kind) {
            this.siteKey = siteKey;
            this.sourceLabel = sourceLabel;
            this.typeId = typeId;
            this.typeName = typeName;
            this.platformId = platformId == null ? "" : platformId;
            this.kind = TextUtils.isEmpty(kind) ? KIND_T4 : kind;
        }

        public boolean isLx() {
            return !platformId.isEmpty();
        }
    }

    /**
     * 混排歌单/榜单/歌手/新碟项：带来源徽标，点开用 {@link #loadTracks(Item, TracksCallback)}。
     * T4 项 vod 为站点原始 Vod；洛雪项 vod 为合成 Vod（id=平台歌单/榜单/歌手/专辑 id，
     * name/pic 已填），platformId/kind 标明平台与类型，description 供 remarks() 展示。
     */
    public static final class Item {
        public final Vod vod;
        public final String siteKey;
        public final String sourceLabel;
        /** 洛雪平台 id（wy/tx/kw/kg/mg）；T4 项为空。 */
        public final String platformId;
        /** {@link #KIND_T4} 或洛雪 kind（playlist/chart/artist/album）。 */
        public final String kind;
        /** 洛雪项简介/曲数等展示文案；T4 项为空，remarks() 回退 vod remarks。 */
        public final String description;
        /** 歌手去重合并的其它来源同一歌手项（不含自身）；未合并为空表。点开时各源歌曲合并去重。 */
        public final List<Item> merged;

        Item(Vod vod, String siteKey, String sourceLabel) {
            this(vod, siteKey, sourceLabel, "", KIND_T4, "");
        }

        Item(Vod vod, String siteKey, String sourceLabel, String platformId, String kind, String description) {
            this(vod, siteKey, sourceLabel, platformId, kind, description, new ArrayList<>());
        }

        Item(Vod vod, String siteKey, String sourceLabel, String platformId, String kind,
             String description, List<Item> merged) {
            this.vod = vod;
            this.siteKey = siteKey;
            this.sourceLabel = sourceLabel;
            this.platformId = platformId == null ? "" : platformId;
            this.kind = TextUtils.isEmpty(kind) ? KIND_T4 : kind;
            this.description = description == null ? "" : description;
            this.merged = merged == null ? new ArrayList<>() : merged;
        }

        /** 合并来源总数（含自身）。 */
        public int mergedCount() {
            return merged.size() + 1;
        }

        public boolean isLx() {
            return !platformId.isEmpty();
        }

        public String id() {
            return vod == null ? "" : vod.getId();
        }

        public String name() {
            return vod == null ? "" : vod.getName();
        }

        public String cover() {
            return vod == null ? "" : vod.getPic();
        }

        public String remarks() {
            if (!description.isEmpty()) return description;
            return vod == null ? "" : vod.getRemarks();
        }

        /** 转现有歌单 UI 模型（徽标另取 sourceLabel）。 */
        public MusicPlaylist toPlaylist() {
            MusicPlaylist playlist = new MusicPlaylist();
            playlist.id = siteKey + "|" + id();
            playlist.name = name();
            playlist.cover = cover();
            playlist.description = remarks();
            return playlist;
        }
    }

    public static final class Home {
        public final List<Category> categories;
        /** 歌单广场混排项（已启用 T4 站首页歌单 + 洛雪歌单/榜单，带来源徽标）。 */
        public final List<Item> items;
        /**
         * 热歌榜歌曲：T4 从首页榜单/歌单详情取、洛雪从榜单取，
         * 同名同歌手合并去重（多源候选保留），带来源徽标与音质提示，
         * 已成人过滤；toPlayableTrack() 可直接进播放队列。无数据时为空表。
         */
        public final List<UnifiedTrack> hotTracks;
        public final List<String> failedSources;
        public final int doneSources;
        public final int totalSources;
        public final boolean complete;

        Home(List<Category> categories, List<Item> items, List<String> failedSources,
             int doneSources, int totalSources, boolean complete) {
            this(categories, items, new ArrayList<>(), failedSources, doneSources, totalSources, complete);
        }

        Home(List<Category> categories, List<Item> items, List<UnifiedTrack> hotTracks,
             List<String> failedSources, int doneSources, int totalSources, boolean complete) {
            this.categories = categories;
            this.items = items;
            this.hotTracks = hotTracks == null ? new ArrayList<>() : hotTracks;
            this.failedSources = failedSources;
            this.doneSources = doneSources;
            this.totalSources = totalSources;
            this.complete = complete;
        }
    }

    public static final class CategoryPage {
        public final Category category;
        public final int page;
        public final List<Item> items;
        public final boolean hasMore;
        public final List<String> failedSources;
        public final int doneSources;
        public final int totalSources;
        public final boolean complete;

        CategoryPage(Category category, int page, List<Item> items, boolean hasMore,
                     List<String> failedSources, int doneSources, int totalSources, boolean complete) {
            this.category = category;
            this.page = page;
            this.items = items;
            this.hasMore = hasMore;
            this.failedSources = failedSources;
            this.doneSources = doneSources;
            this.totalSources = totalSources;
            this.complete = complete;
        }
    }

    /** 一首歌在一个来源上的候选：track 可直接播放解析，qualityRank 越大音质越好。 */
    public static final class Candidate {
        public final MusicTrack track;
        /** "t4" 或 "lx"。 */
        public final String kind;
        public final String sourceLabel;
        public final String qualityLabel;
        public final int qualityRank;

        Candidate(MusicTrack track, String kind, String sourceLabel, String qualityLabel, int qualityRank) {
            this.track = track;
            this.kind = kind;
            this.sourceLabel = sourceLabel;
            this.qualityLabel = qualityLabel;
            this.qualityRank = qualityRank;
        }
    }

    /**
     * 统一搜索合并后的一首歌：多源候选按音质降序，toPlayableTrack() 给播放队列用。
     * 聚合搜索（手机 opt-in）另带 Apple 信息：匹配上国内源的只挂 appleLabels 徽标，
     * 未匹配的 candidates 为空、只有 previewUrl 30 秒试听（isPreviewOnly）。
     * TV/首页热歌不走 Apple，三字段恒为空，行为不变。
     */
    public static final class UnifiedTrack {
        public final String key;
        public final String name;
        public final String singer;
        public final String album;
        public final String cover;
        public final long durationMs;
        public final List<Candidate> candidates;
        /** Apple 区徽标（Apple美区/Apple港区/Apple中国区，去重）；无 Apple 结果为空表。 */
        public final List<String> appleLabels;
        /** Apple 30 秒试听地址；仅试听卡点播用，匹配上国内源时不参与播放。 */
        public final String previewUrl;
        /** Apple 商店页地址（trackViewUrl），仅试听卡分享用。 */
        public final String appleTrackUrl;
        /** Apple 代表条目 id（apple:区:trackId），仅试听转可播放 track 时用。 */
        public final String appleId;

        UnifiedTrack(String key, String name, String singer, String album, String cover,
                     long durationMs, List<Candidate> candidates) {
            this(key, name, singer, album, cover, durationMs, candidates,
                    new ArrayList<>(), "", "", "");
        }

        UnifiedTrack(String key, String name, String singer, String album, String cover,
                     long durationMs, List<Candidate> candidates, List<String> appleLabels,
                     String previewUrl, String appleTrackUrl, String appleId) {
            this.key = key;
            this.name = name;
            this.singer = singer;
            this.album = album;
            this.cover = cover;
            this.durationMs = durationMs;
            this.candidates = candidates == null ? new ArrayList<>() : candidates;
            this.appleLabels = appleLabels == null ? new ArrayList<>() : appleLabels;
            this.previewUrl = previewUrl == null ? "" : previewUrl;
            this.appleTrackUrl = appleTrackUrl == null ? "" : appleTrackUrl;
            this.appleId = appleId == null ? "" : appleId;
        }

        /** 有国内源候选可直接全曲播放。 */
        public boolean isPlayable() {
            return !candidates.isEmpty();
        }

        /** 只有 Apple 试听、无国内源候选。 */
        public boolean isPreviewOnly() {
            return candidates.isEmpty() && !previewUrl.isEmpty();
        }

        /** 可直接播放的来源数（徽标「可直接播放 · N源」的 N，按来源去重）。 */
        public int playableSourceCount() {
            return sourceLabels().size();
        }

        /** 来源徽标列表（去重、按候选音质序），如 [小酷, 网易云, 易听]。 */
        public List<String> sourceLabels() {
            List<String> labels = new ArrayList<>();
            for (Candidate candidate : candidates) {
                if (!labels.contains(candidate.sourceLabel)) labels.add(candidate.sourceLabel);
            }
            return labels;
        }

        public String bestQualityLabel() {
            return candidates.isEmpty() ? "" : candidates.get(0).qualityLabel;
        }

        /**
         * 转可播放 MusicTrack：以最高音质候选为代表，全部候选挂在 unifiedCandidates 上，
         * MusicService 解析时自动逐个容灾。放进 MusicPlayer 队列即可。
         */
        public MusicTrack toPlayableTrack() {
            if (candidates.isEmpty()) {
                // 仅试听：代表 track 只带 preview，解析层直出试听地址；
                // 无试听地址的空卡不该出现，仍返回空 track 兜底不崩。
                MusicTrack preview = new MusicTrack();
                preview.id = appleId;
                preview.name = name;
                preview.singer = singer;
                preview.album = album;
                preview.cover = cover;
                preview.durationMs = durationMs;
                preview.source = "apple";
                preview.sourceLabel = appleLabels.isEmpty() ? "Apple" : appleLabels.get(0);
                preview.qualityLabel = "仅试听30秒";
                preview.previewUrl = previewUrl;
                preview.appleTrackUrl = appleTrackUrl;
                return preview;
            }
            MusicTrack playable = candidates.get(0).track.copy();
            if (!TextUtils.isEmpty(name)) playable.name = name;
            if (!TextUtils.isEmpty(singer)) playable.singer = singer;
            if (TextUtils.isEmpty(playable.album) && !TextUtils.isEmpty(album)) playable.album = album;
            if (TextUtils.isEmpty(playable.cover) && !TextUtils.isEmpty(cover)) playable.cover = cover;
            if (playable.durationMs <= 0) playable.durationMs = durationMs;
            playable.sourceLabel = candidates.get(0).sourceLabel;
            playable.qualityLabel = candidates.get(0).qualityLabel;
            ArrayList<MusicTrack> attached = new ArrayList<>();
            for (Candidate candidate : candidates) {
                if (attached.size() >= MAX_CANDIDATES_PER_TRACK) break;
                MusicTrack copy = candidate.track.copy();
                copy.unifiedCandidates = new ArrayList<>();
                attached.add(copy);
            }
            playable.unifiedCandidates = attached;
            return playable;
        }
    }

    public static final class SearchResult {
        public final String keyword;
        public final List<UnifiedTrack> tracks;
        public final List<String> failedSources;
        public final int doneSources;
        public final int totalSources;
        public final boolean complete;

        SearchResult(String keyword, List<UnifiedTrack> tracks, List<String> failedSources,
                     int doneSources, int totalSources, boolean complete) {
            this.keyword = keyword;
            this.tracks = tracks;
            this.failedSources = failedSources;
            this.doneSources = doneSources;
            this.totalSources = totalSources;
            this.complete = complete;
        }
    }

    /** 容灾解析成功结果：直链 + 实际命中的候选/来源/音质（UI 可提示"已切换到易听·无损"）。 */
    public static final class ResolvedTrack {
        public final MusicT4.Resolved resolved;
        public final MusicTrack candidate;
        public final String sourceLabel;
        public final String qualityLabel;

        ResolvedTrack(MusicT4.Resolved resolved, MusicTrack candidate, String sourceLabel, String qualityLabel) {
            this.resolved = resolved;
            this.candidate = candidate;
            this.sourceLabel = sourceLabel;
            this.qualityLabel = qualityLabel;
        }
    }

    // ---------- 已启用源过滤（停用即不展示，含旧快照/在途请求） ----------

    /** 当前已启用点播音乐站 key 集合（每次现读启停状态，不吃旧快照）。 */
    private static Set<String> enabledSiteKeys() {
        Set<String> keys = new HashSet<>();
        for (Site site : MusicT4.audioSites()) keys.add(site.getKey());
        return keys;
    }

    /** 分类映射只保留当前已启用来源：T4 站须启用，洛雪伪站点须有启用洛雪源。 */
    private static Category enabledCategory(Category category) {
        if (category == null) return null;
        Set<String> keys = enabledSiteKeys();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        List<SiteCategory> kept = new ArrayList<>();
        for (SiteCategory siteCategory : category.sites) {
            if (siteCategory.isLx() ? lxEnabled : keys.contains(siteCategory.siteKey)) kept.add(siteCategory);
        }
        return kept.size() == category.sites.size() ? category
                : new Category(category.id, category.name, kept);
    }

    private static boolean isItemEnabled(Item item, Set<String> keys, boolean lxEnabled) {
        if (item == null) return false;
        if (item.isLx() ? lxEnabled : keys.contains(item.siteKey)) return true;
        // 合并歌手主项停用但其它来源启用时整卡仍可用（展示前用 pruneDisabledItem 重建徽标）。
        if (item.merged != null) {
            for (Item other : item.merged) {
                if (other != null && (other.isLx() ? lxEnabled : keys.contains(other.siteKey))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 该混排项的来源当前是否已启用（UI 过滤分页旧页/恢复缓存用，现读启停状态）。 */
    public static boolean isItemEnabled(Item item) {
        return isItemEnabled(item, enabledSiteKeys(), MusicSourceManager.hasEnabledSources());
    }

    private static boolean isCandidateEnabled(Candidate candidate, Set<String> keys, boolean lxEnabled) {
        if (candidate == null || candidate.track == null) return false;
        return "lx".equals(candidate.kind) ? lxEnabled : keys.contains(candidate.track.t4SiteKey);
    }

    /**
     * 修剪混排项到当前已启用来源：合并歌手（merged）里停用的来源从徽标/源数里剔除，
     * 主项停用但其它来源启用时提升第一个启用来源为主项（整卡不消失、也不挂停用徽标）；
     * 全部来源停用返回 null。UI 恢复分页旧页/首页缓存上屏前必须过一遍，
     * 只用 {@link #isItemEnabled(Item)} 过滤会留下停用源的合并徽标。
     */
    public static Item pruneDisabledItem(Item item) {
        return pruneDisabledItem(item, enabledSiteKeys(), MusicSourceManager.hasEnabledSources());
    }

    /** 批量修剪混排项（启停状态只读一次），返回新列表，停用项剔除、合并徽标重建。 */
    public static List<Item> pruneDisabledItems(List<Item> items) {
        List<Item> result = new ArrayList<>();
        if (items == null) return result;
        Set<String> keys = enabledSiteKeys();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        for (Item item : items) {
            Item pruned = pruneDisabledItem(item, keys, lxEnabled);
            if (pruned != null) result.add(pruned);
        }
        return result;
    }

    private static Item pruneDisabledItem(Item item, Set<String> keys, boolean lxEnabled) {
        if (item == null) return null;
        List<Item> sources = new ArrayList<>();
        sources.add(item);
        if (item.merged != null) sources.addAll(item.merged);
        List<Item> kept = new ArrayList<>();
        for (Item source : sources) {
            if (isItemEnabled(source, keys, lxEnabled)) kept.add(source);
        }
        if (kept.isEmpty()) return null;
        if (kept.size() == sources.size()) return item;
        Item primary = kept.get(0);
        List<Item> others = new ArrayList<>();
        for (int i = 1; i < kept.size(); i++) {
            Item other = kept.get(i);
            others.add(new Item(other.vod, other.siteKey, other.sourceLabel,
                    other.platformId, other.kind, other.description));
        }
        String label;
        if (primary == item) {
            // 主项保留：原徽标是各源短名拼串，摘掉停用来源的短名。
            List<String> labels = new ArrayList<>();
            for (String part : (item.sourceLabel == null ? "" : item.sourceLabel).split("·")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty() && !labels.contains(trimmed)) labels.add(trimmed);
            }
            for (Item source : sources) {
                if (kept.contains(source)) continue;
                boolean labelKept = false;
                for (Item keptSource : kept) {
                    if (source.sourceLabel != null && source.sourceLabel.equals(keptSource.sourceLabel)) labelKept = true;
                }
                if (!labelKept) labels.remove(source.sourceLabel);
            }
            if (labels.isEmpty() && !TextUtils.isEmpty(primary.sourceLabel)) {
                labels.add(primary.sourceLabel);
            }
            label = String.join("·", labels);
        } else {
            List<String> labels = new ArrayList<>();
            for (Item source : kept) {
                if (!TextUtils.isEmpty(source.sourceLabel) && !labels.contains(source.sourceLabel)) {
                    labels.add(source.sourceLabel);
                }
            }
            label = String.join("·", labels);
        }
        String description;
        if (kept.size() > 1) description = "歌手 · " + kept.size() + "个源";
        else if (primary != item) description = primary.description;
        else description = KIND_ARTIST.equals(item.kind) || item.isLx() ? "歌手" : "";
        String cover = "";
        for (Item source : kept) {
            if (!TextUtils.isEmpty(source.cover())) {
                cover = source.cover();
                break;
            }
        }
        Vod vod = new Vod();
        vod.setId(primary.id());
        vod.setName(primary.name());
        vod.setPic(cover);
        return new Item(vod, primary.siteKey, label, primary.platformId, primary.kind,
                description, others);
    }

    /** 修剪热歌/搜索合并歌曲：停用来源候选剔除（徽标随之消失），全停用返回 null。 */
    public static UnifiedTrack pruneDisabledTrack(UnifiedTrack track) {
        return pruneDisabledTrack(track, enabledSiteKeys(),
                MusicSourceManager.hasEnabledSources());
    }

    private static UnifiedTrack pruneDisabledTrack(UnifiedTrack track,
                                                   Set<String> keys, boolean lxEnabled) {
        if (track == null || track.candidates == null) return null;
        List<Candidate> kept = new ArrayList<>();
        for (Candidate candidate : track.candidates) {
            if (isCandidateEnabled(candidate, keys, lxEnabled)) kept.add(candidate);
        }
        // 国内候选全停用但带 Apple 试听：降级为仅试听卡保留，不整卡消失。
        if (kept.isEmpty() && track.previewUrl.isEmpty()) return null;
        if (kept.size() == track.candidates.size()) return track;
        String cover = track.cover;
        for (Candidate candidate : kept) {
            if (!TextUtils.isEmpty(candidate.track.effectiveCover())) {
                cover = candidate.track.effectiveCover();
                break;
            }
        }
        return new UnifiedTrack(track.key, track.name, track.singer, track.album,
                cover, track.durationMs, kept, track.appleLabels,
                track.previewUrl, track.appleTrackUrl, track.appleId);
    }

    /** 批量修剪合并歌曲列表（首页热歌缓存恢复/上屏前用）。 */
    public static List<UnifiedTrack> pruneDisabledTracks(List<UnifiedTrack> tracks) {
        List<UnifiedTrack> result = new ArrayList<>();
        if (tracks == null) return result;
        Set<String> keys = enabledSiteKeys();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        for (UnifiedTrack track : tracks) {
            UnifiedTrack pruned = pruneDisabledTrack(track, keys, lxEnabled);
            if (pruned != null) result.add(pruned);
        }
        return result;
    }

    private static boolean isTrackSourceEnabled(MusicTrack track, Set<String> keys, boolean lxEnabled) {
        if (track == null) return false;
        if (track.isLocal()) return true;
        // Apple 试听不绑任何站/洛雪启停，修剪队列时恒保留。
        if (track.isPreviewOnly()) return true;
        return track.isT4() ? keys.contains(track.t4SiteKey) : lxEnabled;
    }

    /**
     * 修剪可播放歌曲（热歌队列/每日推荐缓存）：统一候选里停用来源剔除，
     * 代表候选停用时换第一个启用候选作代表（徽标/解析都不再指向停用源）；
     * 无候选的单源歌曲来源停用返回 null，本地下载歌曲恒保留。
     */
    public static MusicTrack prunePlayableTrack(MusicTrack track) {
        return prunePlayableTrack(track, enabledSiteKeys(),
                MusicSourceManager.hasEnabledSources());
    }

    private static MusicTrack prunePlayableTrack(MusicTrack track,
                                                 Set<String> keys, boolean lxEnabled) {
        if (track == null || track.isLocal()) return track;
        List<MusicTrack> candidates = track.candidates();
        if (candidates.isEmpty()) {
            return isTrackSourceEnabled(track, keys, lxEnabled) ? track : null;
        }
        List<MusicTrack> kept = new ArrayList<>();
        for (MusicTrack candidate : candidates) {
            if (isTrackSourceEnabled(candidate, keys, lxEnabled)) kept.add(candidate);
        }
        if (kept.isEmpty()) return null;
        if (kept.size() == candidates.size()) return track;
        MusicTrack playable = kept.get(0).copy();
        if (!TextUtils.isEmpty(track.name)) playable.name = track.name;
        if (!TextUtils.isEmpty(track.singer)) playable.singer = track.singer;
        if (TextUtils.isEmpty(playable.album) && !TextUtils.isEmpty(track.album)) {
            playable.album = track.album;
        }
        if (TextUtils.isEmpty(playable.cover) && !TextUtils.isEmpty(track.cover)) {
            playable.cover = track.cover;
        }
        if (playable.durationMs <= 0) playable.durationMs = track.durationMs;
        playable.sourceLabel = kept.get(0).sourceLabel;
        playable.qualityLabel = kept.get(0).qualityLabel;
        ArrayList<MusicTrack> attached = new ArrayList<>();
        for (MusicTrack candidate : kept) {
            MusicTrack copy = candidate.copy();
            copy.unifiedCandidates = new ArrayList<>();
            attached.add(copy);
        }
        playable.unifiedCandidates = attached;
        return playable;
    }

    /** 批量修剪可播放队列（每日推荐/热歌榜缓存上屏与点播前用）。 */
    public static List<MusicTrack> prunePlayableTracks(List<MusicTrack> tracks) {
        List<MusicTrack> result = new ArrayList<>();
        if (tracks == null) return result;
        Set<String> keys = enabledSiteKeys();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        for (MusicTrack track : tracks) {
            MusicTrack pruned = prunePlayableTrack(track, keys, lxEnabled);
            if (pruned != null) result.add(pruned);
        }
        return result;
    }

    // ---------- 首页混排 ----------

    /**
     * 并行拉首页：全部已启用音乐站（配置源+脚本源汇入多选，含手动启用的非正规站）
     * 的分类与首页歌单，加上洛雪五平台歌单/榜单（仅有已启用洛雪源时）；
     * 分类按名合并（歌单/榜单/歌手/新碟优先序，洛雪以伪站点并入同一分类），
     * 歌单广场按源轮转混排，热歌榜歌曲汇总到 {@link Home#hotTracks}。
     * 只有洛雪、没有已启用 T4 站时照常返回歌单广场与热歌榜，不报无源；
     * 两边都没有才 onError。陆续 onUpdate，单源失败只记 failedSources。
     */
    public static Token loadHome(HomeCallback callback) {
        Token token = new Token();
        List<Site> sites = MusicT4.audioSites();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        List<MusicPlatforms.Platform> platforms = lxEnabled ? MusicPlatforms.all() : new ArrayList<>();
        if (sites.isEmpty() && platforms.isEmpty()) {
            postError(token, () -> callback.onError("暂无可用音乐源，请在设置中启用音乐站或导入洛雪音源"));
            return token;
        }
        HomeState state = new HomeState(sites, platforms);
        for (int i = 0; i < sites.size(); i++) {
            int index = i;
            Site site = sites.get(i);
            EXECUTOR.execute(() -> {
                List<Class> types = new ArrayList<>();
                List<Item> items = new ArrayList<>();
                List<Candidate> hot = new ArrayList<>();
                String failure = null;
                try {
                    // 发起后被停用的站不再拉取（快照层还会再过滤一遍）。
                    if (!MusicT4.isSiteEnabled(site)) throw new IOException("已停用");
                    Result result = siteCall(site.getKey(), () -> SiteApi.homeContent(site));
                    if (result != null) {
                        if (result.getTypes() != null) types.addAll(result.getTypes());
                        items.addAll(toItems(site, result.getList()));
                    }
                    hot.addAll(hotFromT4(site, items));
                } catch (Exception e) {
                    // 已停用不是失败，不进 failedSources 误报。
                    if (MusicT4.isSiteEnabled(site)) {
                        failure = MusicT4.shortName(site) + "：" + messageOf(e);
                    }
                }
                Home snapshot;
                synchronized (state) {
                    state.types.set(index, types);
                    state.items.set(index, items);
                    state.hot.set(index, hot);
                    if (failure != null) state.failures.put(site.getKey(), failure);
                    state.done++;
                    snapshot = state.snapshot();
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        for (int i = 0; i < platforms.size(); i++) {
            int index = sites.size() + i;
            MusicPlatforms.Platform platform = platforms.get(i);
            EXECUTOR.execute(() -> {
                List<Item> items = new ArrayList<>();
                List<Candidate> hot = new ArrayList<>();
                String failure = null;
                try {
                    // 发起后洛雪被全部停用则不再拉平台数据（快照层还会再过滤）。
                    if (MusicSourceManager.hasEnabledSources()) {
                        LxHome lx = loadLxHome(platform);
                        items.addAll(lx.items);
                        hot.addAll(lx.hot);
                        failure = lx.failure;
                    }
                } catch (Exception e) {
                    if (MusicSourceManager.hasEnabledSources()) {
                        failure = platform.name + "：" + messageOf(e);
                    }
                }
                Home snapshot;
                synchronized (state) {
                    state.items.set(index, items);
                    state.hot.set(index, hot);
                    if (failure != null) state.failures.put(LX_SITE_PREFIX + platform.id, failure);
                    state.done++;
                    snapshot = state.snapshot();
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        return token;
    }

    /** 单个洛雪平台的首页数据：歌单+榜单混排项与热歌榜候选。 */
    private static final class LxHome {
        final List<Item> items = new ArrayList<>();
        final List<Candidate> hot = new ArrayList<>();
        String failure;
    }

    /**
     * 拉一个洛雪平台的歌单/榜单与热歌榜歌曲（后台线程）。
     * 歌单、榜单各自容错：一边失败另一边照常；两边都失败才记 failure，
     * 平台明确不支持（咪咕歌单/榜单）不算失败、不进 failedSources。
     */
    private static LxHome loadLxHome(MusicPlatforms.Platform platform) {
        LxHome home = new LxHome();
        List<Item> playlists = new ArrayList<>();
        List<Item> charts = new ArrayList<>();
        List<MusicChart> chartBeans = new ArrayList<>();
        String playlistFailure = null;
        String chartFailure = null;
        try {
            List<MusicPlaylist> beans = MusicPlatforms.api(platform.id).playlists();
            if (beans != null) {
                for (MusicPlaylist bean : beans) {
                    if (bean == null) continue;
                    if (playlists.size() >= MAX_HOME_PLAYLISTS_PER_PLATFORM) break;
                    Item item = lxItem(platform, KIND_PLAYLIST, bean.id, bean.name, bean.cover,
                            describe(bean.description, bean.trackCount));
                    if (item != null) playlists.add(item);
                }
            }
        } catch (Exception e) {
            playlistFailure = messageOf(e);
        }
        try {
            List<MusicChart> beans = MusicPlatforms.api(platform.id).charts();
            if (beans != null) {
                chartBeans.addAll(beans);
                for (MusicChart bean : beans) {
                    if (bean == null) continue;
                    if (charts.size() >= MAX_HOME_CHARTS_PER_PLATFORM) break;
                    Item item = lxItem(platform, KIND_CHART, bean.id, bean.name, bean.cover,
                            describe(bean.description, bean.trackCount));
                    if (item != null) charts.add(item);
                }
            }
        } catch (Exception e) {
            chartFailure = messageOf(e);
        }
        List<List<Item>> perKind = new ArrayList<>();
        perKind.add(playlists);
        perKind.add(charts);
        home.items.addAll(interleave(perKind));
        home.hot.addAll(hotFromLx(platform, chartBeans));
        if (home.items.isEmpty() && playlistFailure != null && chartFailure != null
                && !isUnsupported(playlistFailure) && !isUnsupported(chartFailure)) {
            home.failure = platform.name + "：" + chartFailure;
        }
        return home;
    }

    /** T4 热歌榜：优先首页榜单/热歌类歌单详情，没有则取第一个首页歌单详情；失败返回空。 */
    private static List<Candidate> hotFromT4(Site site, List<Item> homeItems) {
        List<Candidate> hot = new ArrayList<>();
        Item target = null;
        for (Item item : homeItems) {
            if (isHotName(item.name())) {
                target = item;
                break;
            }
        }
        if (target == null && !homeItems.isEmpty()) target = homeItems.get(0);
        if (target == null) return hot;
        try {
            String label = MusicT4.shortName(site);
            for (MusicTrack track : tracksSync(target)) {
                if (hot.size() >= MAX_HOT_TRACKS_PER_SOURCE) break;
                String quality = TextUtils.isEmpty(track.qualityLabel) ? "自动音质" : track.qualityLabel;
                hot.add(new Candidate(track, "t4", label, quality, candidateRank(track)));
            }
        } catch (Exception ignored) {
            // 热歌榜取不到不拖垮首页，歌单广场照常展示。
        }
        return hot;
    }

    /** 洛雪热歌榜：优先热歌/热播/飙升类榜单，没有则取第一个榜单；失败返回空。 */
    private static List<Candidate> hotFromLx(MusicPlatforms.Platform platform, List<MusicChart> charts) {
        List<Candidate> hot = new ArrayList<>();
        MusicChart target = null;
        for (MusicChart chart : charts) {
            if (chart != null && !TextUtils.isEmpty(chart.id) && isHotName(chart.name)) {
                target = chart;
                break;
            }
        }
        if (target == null) {
            for (MusicChart chart : charts) {
                if (chart != null && !TextUtils.isEmpty(chart.id)) {
                    target = chart;
                    break;
                }
            }
        }
        if (target == null) return hot;
        try {
            List<MusicTrack> tracks = MusicPlatforms.api(platform.id).playlistTracks(target.id);
            hot.addAll(lxCandidates(platform, tracks, target.cover));
        } catch (Exception ignored) {
            // 同 T4：热歌榜失败不记源失败，歌单/榜单项照常展示。
        }
        return hot;
    }

    private static boolean isHotName(String name) {
        if (TextUtils.isEmpty(name)) return false;
        return name.contains("热歌") || name.contains("热播") || name.contains("热门")
                || name.contains("飙升") || name.contains("榜单") || name.contains("排行榜")
                || name.contains("排行") || name.contains("流行");
    }

    /** 平台明确不支持某类数据（咪咕歌单/榜单/歌手/新碟）：不算源失败。 */
    private static boolean isUnsupported(String message) {
        return message != null && message.contains("暂不支持");
    }

    private static String describe(String description, long trackCount) {
        String text = description == null ? "" : description.trim();
        if (trackCount > 0) text = text.isEmpty() ? trackCount + "首" : text + " · " + trackCount + "首";
        return text;
    }

    private static final class HomeState {
        final List<Site> sites;
        final List<MusicPlatforms.Platform> platforms;
        final List<List<Class>> types = new ArrayList<>();
        final List<List<Item>> items = new ArrayList<>();
        final List<List<Candidate>> hot = new ArrayList<>();
        /** 失败源按 siteKey（洛雪为 lx:平台）记，快照时停用的源不再报失败名。 */
        final Map<String, String> failures = new LinkedHashMap<>();
        int done;

        HomeState(List<Site> sites, List<MusicPlatforms.Platform> platforms) {
            this.sites = sites;
            this.platforms = platforms;
            for (int i = 0; i < sites.size(); i++) types.add(new ArrayList<>());
            for (int i = 0; i < sites.size() + platforms.size(); i++) {
                items.add(new ArrayList<>());
                hot.add(new ArrayList<>());
            }
        }

        int total() {
            return sites.size() + platforms.size();
        }

        /** 调用方须持有 this 锁。分类合并与混排每次按源固定序重建，顺序不随到达先后漂移。 */
        Home snapshot() {
            // 现读启停状态：请求发起后被停用的源，其分类/歌单/热歌都不进快照。
            Set<String> enabledKeys = enabledSiteKeys();
            boolean lxEnabled = MusicSourceManager.hasEnabledSources();
            Map<String, CategoryBuilder> builders = new LinkedHashMap<>();
            int seq = 0;
            for (int i = 0; i < sites.size(); i++) {
                Site site = sites.get(i);
                if (!enabledKeys.contains(site.getKey())) continue;
                boolean regular = MusicT4.isRegularSite(site);
                for (Class type : types.get(i)) {
                    if (type == null || TextUtils.isEmpty(type.getTypeId())) continue;
                    String typeName = type.getTypeName() == null ? "" : type.getTypeName().trim();
                    if (typeName.isEmpty()) continue;
                    // 正规站里的非正规分类（跳舞/戏曲等）仍隐藏；
                    // 已手动启用的非正规站，其分类照常展示。
                    if (regular && MusicT4.isExcludedName(typeName)) continue;
                    String unifiedName = unifiedCategoryName(typeName);
                    CategoryBuilder builder = builders.computeIfAbsent(unifiedName,
                            name -> new CategoryBuilder(name, categoryRank(name)));
                    builder.sites.putIfAbsent(site.getKey(),
                            new SiteCategory(site.getKey(), MusicT4.shortName(site), type.getTypeId(), typeName));
                }
            }
            // 洛雪伪站点并入歌单/榜单/歌手/新碟：没有 T4 时分类也齐全；
            // 洛雪已全部停用时伪站点分类一并消失。
            for (MusicPlatforms.Platform platform : platforms) {
                if (!lxEnabled) break;
                addLxCategory(builders, "歌单", KIND_PLAYLIST, platform);
                addLxCategory(builders, "榜单", KIND_CHART, platform);
                addLxCategory(builders, "歌手", KIND_ARTIST, platform);
                addLxCategory(builders, "新碟", KIND_ALBUM, platform);
            }
            List<CategoryBuilder> sorted = new ArrayList<>(builders.values());
            sorted.sort(Comparator.comparingInt((CategoryBuilder b) -> b.rank).thenComparingInt(b -> b.seq));
            List<Category> categories = new ArrayList<>();
            for (CategoryBuilder builder : sorted) {
                categories.add(new Category(builder.name, builder.name, new ArrayList<>(builder.sites.values())));
            }
            List<List<Item>> visibleItems = new ArrayList<>();
            List<List<Candidate>> visibleHot = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                boolean sourceEnabled = i < sites.size()
                        ? enabledKeys.contains(sites.get(i).getKey()) : lxEnabled;
                visibleItems.add(sourceEnabled ? items.get(i) : new ArrayList<>());
                visibleHot.add(sourceEnabled ? hot.get(i) : new ArrayList<>());
            }
            List<String> visibleFailures = new ArrayList<>();
            for (Map.Entry<String, String> entry : failures.entrySet()) {
                boolean sourceEnabled = entry.getKey().startsWith(LX_SITE_PREFIX)
                        ? lxEnabled : enabledKeys.contains(entry.getKey());
                if (sourceEnabled) visibleFailures.add(entry.getValue());
            }
            return new Home(categories, pruneDisabledItems(interleave(visibleItems)),
                    pruneDisabledTracks(mergeHot(visibleHot)),
                    visibleFailures, done, total(), done >= total());
        }

        private void addLxCategory(Map<String, CategoryBuilder> builders, String name, String kind,
                                   MusicPlatforms.Platform platform) {
            CategoryBuilder builder = builders.computeIfAbsent(name,
                    key -> new CategoryBuilder(key, categoryRank(key)));
            builder.sites.putIfAbsent(LX_SITE_PREFIX + platform.id,
                    new SiteCategory(LX_SITE_PREFIX + platform.id, platform.name, kind, name, platform.id, kind));
        }
    }

    private static final class CategoryBuilder {
        final String name;
        final int rank;
        final int seq;
        final Map<String, SiteCategory> sites = new LinkedHashMap<>();

        CategoryBuilder(String name, int rank) {
            this(name, rank, rank);
        }

        CategoryBuilder(String name, int rank, int seq) {
            this.name = name;
            this.rank = rank;
            this.seq = seq;
        }
    }

    private static String unifiedCategoryName(String typeName) {
        if (typeName.contains("歌单")) return "歌单";
        if (typeName.contains("榜") || typeName.contains("排行")) return "榜单";
        if (typeName.contains("歌手")) return "歌手";
        if (typeName.contains("新碟") || typeName.contains("专辑")) return "新碟";
        return typeName;
    }

    private static int categoryRank(String unifiedName) {
        switch (unifiedName) {
            case "歌单":
                return 0;
            case "榜单":
                return 1;
            case "歌手":
                return 2;
            case "新碟":
                return 3;
            default:
                return 4;
        }
    }

    /**
     * 热歌榜合并：按源轮转（各源榜首靠前）后同名同歌手去重合并多源候选，
     * 保留首次出现顺序（榜单名次序），上限 {@link #MAX_HOT_TRACKS}。
     */
    private static List<UnifiedTrack> mergeHot(List<List<Candidate>> perSource) {
        List<Candidate> ordered = new ArrayList<>();
        int max = 0;
        for (List<Candidate> candidates : perSource) max = Math.max(max, candidates.size());
        for (int i = 0; i < max; i++) {
            for (List<Candidate> candidates : perSource) {
                if (i < candidates.size()) ordered.add(candidates.get(i));
            }
        }
        Map<String, TrackBuilder> byExact = new LinkedHashMap<>();
        Map<String, TrackBuilder> byName = new LinkedHashMap<>();
        List<TrackBuilder> builders = new ArrayList<>();
        for (Candidate candidate : ordered) {
            MusicTrack track = candidate.track;
            String nameKey = normalize(track.name);
            if (nameKey.isEmpty()) continue;
            String singerKey = singerKey(track, candidate.sourceLabel);
            TrackBuilder builder = null;
            if (!singerKey.isEmpty()) builder = byExact.get(nameKey + "|" + singerKey);
            if (builder == null) {
                TrackBuilder sameName = byName.get(nameKey);
                if (sameName != null && (singerKey.isEmpty() || sameName.singerKey.isEmpty())) builder = sameName;
            }
            if (builder == null) {
                if (builders.size() >= MAX_HOT_TRACKS) continue;
                builder = new TrackBuilder(nameKey);
                builders.add(builder);
                byName.putIfAbsent(nameKey, builder);
            }
            builder.add(candidate, singerKey);
            if (!builder.singerKey.isEmpty()) byExact.put(nameKey + "|" + builder.singerKey, builder);
        }
        List<UnifiedTrack> result = new ArrayList<>();
        for (TrackBuilder builder : builders) result.add(builder.build());
        return result;
    }

    // ---------- 分类混排 ----------

    /**
     * 并行拉统一分类在各来源的同一页歌单/榜单/歌手/新碟，轮转混排、带徽标，陆续 onUpdate。
     * T4 站走 categoryContent 分页；洛雪伪站点走平台歌单/榜单/歌手/新碟接口
     * （无分页，第一页全量、后续页为空且不贡献 hasMore）。
     * category 应取自最新 Home 快照（首页未 complete 时站点映射可能不全）。
     */
    public static Token loadCategory(Category rawCategory, int page, CategoryCallback callback) {
        Token token = new Token();
        // 旧分类快照可能含已停用源：只拉当前已启用来源，全部停用直接报错不清旧网格靠 UI。
        Category category = enabledCategory(rawCategory);
        if (category == null || category.sites.isEmpty()) {
            postError(token, () -> callback.onError("该分类暂无已启用来源，请在全部源中启用"));
            return token;
        }
        int requestPage = Math.max(1, page);
        CategoryState state = new CategoryState(category.sites);
        for (int i = 0; i < category.sites.size(); i++) {
            int index = i;
            SiteCategory siteCategory = category.sites.get(i);
            EXECUTOR.execute(() -> {
                List<Item> items = new ArrayList<>();
                boolean hasMore = false;
                String failure = null;
                try {
                    if (siteCategory.isLx()) {
                        if (requestPage == 1 && MusicSourceManager.hasEnabledSources()) {
                            items.addAll(lxCategoryItems(siteCategory));
                        }
                    } else if (enabledSiteKeys().contains(siteCategory.siteKey)) {
                        Site site = findSite(siteCategory.siteKey);
                        Result result = siteCall(siteCategory.siteKey, () -> SiteApi.categoryContent(
                                siteCategory.siteKey, siteCategory.typeId, String.valueOf(requestPage), false, new HashMap<>()));
                        if (result != null) {
                            items.addAll(toItems(site, siteCategory, result.getList()));
                            hasMore = result.getPageCount() != null && result.getPageCount() > requestPage;
                        }
                    }
                } catch (Exception e) {
                    // 平台明确不支持（咪咕歌手/新碟等）不记失败，其余源照常。
                    if (!isUnsupported(messageOf(e))) {
                        failure = siteCategory.sourceLabel + "：" + messageOf(e);
                    }
                }
                CategoryPage snapshot;
                synchronized (state) {
                    state.items.set(index, items);
                    state.hasMore.set(index, hasMore);
                    if (failure != null) state.failures.put(siteCategory.siteKey, failure);
                    state.done++;
                    // 在途被停用的源不进快照：其项、失败名与 hasMore 都不算，
                    // 否则停用后还能靠它的 hasMore 翻页、或在提示里看到停用源名。
                    Set<String> enabledKeys = enabledSiteKeys();
                    boolean lxEnabled = MusicSourceManager.hasEnabledSources();
                    List<List<Item>> visible = new ArrayList<>();
                    for (List<Item> perSite : state.items) {
                        List<Item> kept = new ArrayList<>();
                        for (Item item : perSite) {
                            Item pruned = pruneDisabledItem(item, enabledKeys, lxEnabled);
                            if (pruned != null) kept.add(pruned);
                        }
                        visible.add(kept);
                    }
                    boolean visibleHasMore = false;
                    List<String> visibleFailures = new ArrayList<>();
                    for (int j = 0; j < state.siteCategories.size(); j++) {
                        SiteCategory source = state.siteCategories.get(j);
                        boolean sourceEnabled = source.isLx()
                                ? lxEnabled : enabledKeys.contains(source.siteKey);
                        if (!sourceEnabled) continue;
                        if (state.hasMore.get(j)) visibleHasMore = true;
                        String sourceFailure = state.failures.get(source.siteKey);
                        if (sourceFailure != null) visibleFailures.add(sourceFailure);
                    }
                    snapshot = new CategoryPage(enabledCategory(category), requestPage,
                            pruneDisabledItems(isArtistCategory(category)
                                    ? mergeArtists(interleave(visible)) : interleave(visible)),
                            visibleHasMore, visibleFailures, state.done, category.sites.size(),
                            state.done >= category.sites.size());
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        return token;
    }

    private static final class CategoryState {
        final List<SiteCategory> siteCategories;
        final List<List<Item>> items = new ArrayList<>();
        final List<Boolean> hasMore = new ArrayList<>();
        /** 失败源按 siteKey 记，快照时停用的源不再报失败名。 */
        final Map<String, String> failures = new LinkedHashMap<>();
        int done;

        CategoryState(List<SiteCategory> siteCategories) {
            this.siteCategories = siteCategories;
            for (int i = 0; i < siteCategories.size(); i++) {
                items.add(new ArrayList<>());
                hasMore.add(false);
            }
        }
    }

    // ---------- 歌单歌曲 ----------

    /** 点混排歌单：拉该站详情转歌曲列表（带徽标/音质提示），主线程回调。 */
    public static Token loadTracks(Item item, TracksCallback callback) {
        Token token = new Token();
        if (item == null) {
            postError(token, () -> callback.onError("歌单无效"));
            return token;
        }
        EXECUTOR.execute(() -> {
            try {
                List<MusicTrack> tracks = tracksSync(item);
                post(token, () -> callback.onSuccess(tracks));
            } catch (Exception e) {
                String message = messageOf(e);
                post(token, () -> callback.onError(message));
            }
        });
        return token;
    }

    /**
     * 同步拉歌单/榜单/歌手/新碟歌曲（后台线程调用）：T4 项拉站点详情，
     * 洛雪项按 platformId/kind 拉平台接口；歌曲带 sourceLabel/qualityLabel 徽标。
     */
    public static List<MusicTrack> tracksSync(Item item) throws IOException {
        if (item == null || TextUtils.isEmpty(item.id())) throw new IOException("歌单无效");
        if (!item.merged.isEmpty()) return mergedTracksSync(item);
        return tracksSyncSingle(item);
    }

    /** 合并歌手点开：各来源歌曲轮转混排、同名同歌手去重；单源失败/停用跳过，全失败才报错。 */
    private static List<MusicTrack> mergedTracksSync(Item item) throws IOException {
        List<Item> sources = new ArrayList<>();
        sources.add(item);
        sources.addAll(item.merged);
        List<List<MusicTrack>> perSource = new ArrayList<>();
        String firstError = null;
        for (Item source : sources) {
            try {
                // merged 里的项自身 merged 为空表，走单源拉取不递归。
                perSource.add(tracksSyncSingle(source));
            } catch (Exception e) {
                if (firstError == null) firstError = messageOf(e);
                perSource.add(new ArrayList<>());
            }
        }
        List<MusicTrack> merged = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int max = 0;
        for (List<MusicTrack> tracks : perSource) max = Math.max(max, tracks.size());
        for (int i = 0; i < max; i++) {
            for (List<MusicTrack> tracks : perSource) {
                if (i >= tracks.size()) continue;
                MusicTrack track = tracks.get(i);
                String key = normalize(track.name) + "|" + singerKey(track, track.sourceLabel);
                if (seen.add(key)) merged.add(track);
            }
        }
        if (merged.isEmpty()) {
            throw new IOException(TextUtils.isEmpty(firstError) ? "该歌手暂无歌曲" : firstError);
        }
        return merged;
    }

    private static List<MusicTrack> tracksSyncSingle(Item item) throws IOException {
        // 旧列表里的歌单若来源已停用，不再拉详情（启用后刷新列表即可）。
        if (item.isLx()) {
            if (!MusicSourceManager.hasEnabledSources()) {
                throw new IOException("洛雪音源未启用，请在全部源中启用后重试");
            }
            return lxTracksSync(item);
        }
        if (!enabledSiteKeys().contains(item.siteKey)) {
            throw new IOException("该音乐源未启用，请在全部源中启用后重试");
        }
        Site site = findSite(item.siteKey);
        if (site != null && !site.isEmpty() && MusicT4.isAdultMusicSite(site)) {
            throw new IOException("该来源已被成人过滤屏蔽");
        }
        Result result;
        try {
            result = siteCall(item.siteKey, () -> SiteApi.detailContent(item.siteKey, item.id()));
        } catch (Exception e) {
            throw new IOException(item.sourceLabel + "加载失败：" + messageOf(e));
        }
        Vod detail = result == null ? null : result.getVod();
        if (detail == null || TextUtils.isEmpty(detail.getName())) detail = item.vod;
        String cover = detail != null && !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : item.cover();
        List<MusicTrack> tracks = buildTracks(site, item.sourceLabel, detail, cover);
        if (tracks.isEmpty()) throw new IOException("该歌单暂无歌曲");
        return tracks;
    }

    /** 洛雪项歌曲：歌单/榜单走 playlistTracks（榜单 id 前缀由各平台 api 分流），歌手/新碟走对应接口。 */
    private static List<MusicTrack> lxTracksSync(Item item) throws IOException {
        List<MusicTrack> raw;
        try {
            if (KIND_ARTIST.equals(item.kind)) raw = MusicPlatforms.api(item.platformId).artistTracks(item.id());
            else if (KIND_ALBUM.equals(item.kind)) raw = MusicPlatforms.api(item.platformId).albumTracks(item.id());
            else raw = MusicPlatforms.api(item.platformId).playlistTracks(item.id());
        } catch (Exception e) {
            throw new IOException(item.sourceLabel + "加载失败：" + messageOf(e));
        }
        List<MusicTrack> tracks = new ArrayList<>();
        String quality = MusicSourceManager.hasEnabledSources() ? "洛雪自动" : "洛雪未导入";
        if (raw != null) {
            for (MusicTrack track : raw) {
                if (track == null || TextUtils.isEmpty(track.id) || TextUtils.isEmpty(track.name)) continue;
                if (AdultFilter.isEnabled()
                        && AdultFilter.matchesExplicit(track.name, track.singer, track.album)) continue;
                if (TextUtils.isEmpty(track.source)) track.source = item.platformId;
                track.sourceLabel = item.sourceLabel;
                track.qualityLabel = quality;
                if (TextUtils.isEmpty(track.playlistCover)) track.playlistCover = item.cover();
                tracks.add(track);
            }
        }
        if (tracks.isEmpty()) throw new IOException("该歌单暂无歌曲");
        return tracks;
    }

    /** 洛雪伪站点分类项：按 kind 拉平台歌单/榜单/歌手/新碟，成人过滤后转 Item。 */
    private static List<Item> lxCategoryItems(SiteCategory siteCategory) throws IOException {
        MusicPlatforms.Platform platform = new MusicPlatforms.Platform(
                siteCategory.platformId, siteCategory.sourceLabel);
        List<Item> items = new ArrayList<>();
        switch (siteCategory.kind) {
            case KIND_CHART: {
                List<MusicChart> beans = MusicPlatforms.api(platform.id).charts();
                if (beans != null) {
                    for (MusicChart bean : beans) {
                        if (bean == null) continue;
                        Item item = lxItem(platform, KIND_CHART, bean.id, bean.name, bean.cover,
                                describe(bean.description, bean.trackCount));
                        if (item != null) items.add(item);
                    }
                }
                break;
            }
            case KIND_ARTIST: {
                List<MusicArtist> beans = MusicPlatforms.api(platform.id).artists();
                if (beans != null) {
                    for (MusicArtist bean : beans) {
                        if (bean == null) continue;
                        Item item = lxItem(platform, KIND_ARTIST, bean.id, bean.name, bean.cover, "歌手");
                        if (item != null) items.add(item);
                    }
                }
                break;
            }
            case KIND_ALBUM: {
                List<MusicAlbum> beans = MusicPlatforms.api(platform.id).newAlbums();
                if (beans != null) {
                    for (MusicAlbum bean : beans) {
                        if (bean == null) continue;
                        String description = TextUtils.isEmpty(bean.artist)
                                ? describe("", bean.trackCount) : describe(bean.artist, bean.trackCount);
                        Item item = lxItem(platform, KIND_ALBUM, bean.id, bean.name, bean.cover, description);
                        if (item != null) items.add(item);
                    }
                }
                break;
            }
            case KIND_PLAYLIST:
            default: {
                List<MusicPlaylist> beans = MusicPlatforms.api(platform.id).playlists();
                if (beans != null) {
                    for (MusicPlaylist bean : beans) {
                        if (bean == null) continue;
                        Item item = lxItem(platform, KIND_PLAYLIST, bean.id, bean.name, bean.cover,
                                describe(bean.description, bean.trackCount));
                        if (item != null) items.add(item);
                    }
                }
                break;
            }
        }
        return items;
    }

    /**
     * 点分类直接播放：拉分类第一页混排歌单/榜单/歌手/新碟前 limitItems 个
     * （T4 与洛雪伪站点同口径），逐个拉歌曲汇总队列（单项失败跳过）。
     * 主线程回调，队列顺序为混排项序、项内原序。
     */
    public static Token loadCategoryTracks(Category rawCategory, int limitItems, TracksCallback callback) {
        Token token = new Token();
        Category category = enabledCategory(rawCategory);
        if (category == null || category.sites.isEmpty()) {
            postError(token, () -> callback.onError("该分类暂无已启用来源，请在全部源中启用"));
            return token;
        }
        EXECUTOR.execute(() -> {
            try {
                List<List<Item>> perSite = new ArrayList<>();
                for (SiteCategory siteCategory : category.sites) {
                    List<Item> items = new ArrayList<>();
                    try {
                        if (siteCategory.isLx()) {
                            if (MusicSourceManager.hasEnabledSources()) {
                                items.addAll(lxCategoryItems(siteCategory));
                            }
                        } else if (enabledSiteKeys().contains(siteCategory.siteKey)) {
                            Site site = findSite(siteCategory.siteKey);
                            Result result = siteCall(siteCategory.siteKey, () -> SiteApi.categoryContent(
                                    siteCategory.siteKey, siteCategory.typeId, "1", false, new HashMap<>()));
                            if (result != null) items.addAll(toItems(site, siteCategory, result.getList()));
                        }
                    } catch (Exception ignored) {
                        // 单源失败跳过，其余源歌单照常汇总。
                    }
                    perSite.add(items);
                }
                // 拉取期间被停用的源不占 limit 名额、合并歌手徽标也先修剪再拉歌曲。
                List<Item> mixed = pruneDisabledItems(isArtistCategory(category)
                        ? mergeArtists(interleave(perSite)) : interleave(perSite));
                int limit = Math.min(mixed.size(), Math.max(1, limitItems));
                List<MusicTrack> all = new ArrayList<>();
                for (int i = 0; i < limit; i++) {
                    try {
                        all.addAll(tracksSync(mixed.get(i)));
                    } catch (Exception ignored) {
                        // 单个歌单拉取失败跳过，不挡整个分类播放。
                    }
                }
                if (all.isEmpty()) throw new IOException("该分类暂无歌曲");
                post(token, () -> callback.onSuccess(all));
            } catch (Exception e) {
                String message = messageOf(e);
                post(token, () -> callback.onError(message));
            }
        });
        return token;
    }

    /** 详情第一条线路的集数转歌曲（与旧 UI buildTracks 同口径，另加徽标/音质提示/成人复查）。 */
    static List<MusicTrack> buildTracks(Site site, String sourceLabel, Vod detail, String coverUrl) {
        List<MusicTrack> list = new ArrayList<>();
        if (site == null || detail == null) return list;
        List<Flag> flags = detail.getFlags() == null ? new ArrayList<>() : detail.getFlags();
        if (flags.isEmpty()) return list;
        Flag flag = flags.get(0);
        List<Episode> episodes = flag.getEpisodes() == null ? new ArrayList<>() : flag.getEpisodes();
        String label = TextUtils.isEmpty(sourceLabel) ? MusicT4.shortName(site) : sourceLabel;
        for (int i = 0; i < episodes.size(); i++) {
            Episode episode = episodes.get(i);
            if (episode == null || TextUtils.isEmpty(episode.getUrl())) continue;
            String name = TextUtils.isEmpty(episode.getName()) ? detail.getName() : episode.getName();
            if (AdultFilter.isEnabled() && AdultFilter.matchesExplicit(name)) continue;
            MusicTrack track = new MusicTrack();
            track.source = "t4";
            track.t4SiteKey = site.getKey();
            track.t4Flag = flag.getFlag();
            track.t4EpisodeUrl = episode.getUrl();
            track.id = site.getKey() + "|" + flag.getFlag() + "|" + episode.getUrl();
            track.name = name;
            track.singer = !TextUtils.isEmpty(detail.getActor()) ? detail.getActor() : label;
            track.album = detail.getName();
            track.cover = !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : coverUrl;
            track.playlistCover = coverUrl;
            track.sourceLabel = label;
            fillFlagOptions(track, flags, i, episode.getName());
            track.qualityLabel = bestFlagName(track);
            list.add(track);
        }
        return list;
    }

    /** 全部线路（音质）挂到歌曲上：各线路按集名优先、序号兜底找同一首。 */
    private static void fillFlagOptions(MusicTrack track, List<Flag> allFlags, int index, String episodeName) {
        for (Flag flag : allFlags) {
            if (flag == null) continue;
            List<Episode> episodes = flag.getEpisodes() == null ? new ArrayList<>() : flag.getEpisodes();
            Episode match = null;
            if (!TextUtils.isEmpty(episodeName)) {
                for (Episode episode : episodes) {
                    if (episode != null && episodeName.equals(episode.getName())) {
                        match = episode;
                        break;
                    }
                }
            }
            if (match == null && index >= 0 && index < episodes.size()) match = episodes.get(index);
            if (match == null || TextUtils.isEmpty(match.getUrl())) continue;
            track.t4FlagNames.add(TextUtils.isEmpty(flag.getShow()) ? flag.getFlag() : flag.getShow());
            track.t4FlagKeys.add(flag.getFlag() == null ? "" : flag.getFlag());
            track.t4FlagUrls.add(match.getUrl());
        }
    }

    private static String bestFlagName(MusicTrack track) {
        String best = "";
        int bestRank = -1;
        if (track.t4FlagNames != null) {
            for (String name : track.t4FlagNames) {
                int rank = MusicT4.qualityRank(name);
                if (rank > bestRank) {
                    bestRank = rank;
                    best = name == null ? "" : name;
                }
            }
        }
        return best;
    }

    // ---------- 统一搜索 ----------

    /**
     * 统一搜索：只搜已启用音乐站（配置源+脚本源汇入多选，含手动启用的非正规站，
     * 搜索结果展开到歌曲级）+ 洛雪五平台（仅有已启用洛雪源时，未导入/全停用不搜），
     * 同名同歌手合并去重，候选保留来源/音质并按音质排序；陆续 onUpdate，
     * 单源失败只记 failedSources。两边都没有可用源时 onError。
     * TV 走此入口，行为与聚合搜索批次前完全一致。
     */
    public static Token search(String keyword, SearchCallback callback) {
        return search(keyword, callback, false);
    }

    /**
     * 聚合搜索（手机先行，includeApple=true 时调用）：在统一搜索基础上并发
     * Apple iTunes 三区（US/HK/CN）元数据，匹配上国内源的挂 Apple 徽标、
     * 未匹配的以「仅试听30秒」成卡，可播排前。Apple 单区超时/失败静默降级
     * （不记 failedSources、不报错）；国内源全无时仍可只搜 Apple 出试听卡。
     * 迟到回调与国内源共用同一 Token，页面切走/新搜即丢弃，不自动打开播放。
     */
    public static Token search(String keyword, SearchCallback callback, boolean includeApple) {
        Token token = new Token();
        String query = keyword == null ? "" : keyword.trim();
        if (query.isEmpty()) {
            postError(token, () -> callback.onError("请输入搜索关键词"));
            return token;
        }
        List<Site> sites = MusicT4.audioSites();
        List<MusicPlatforms.Platform> platforms = MusicSourceManager.hasEnabledSources()
                ? MusicPlatforms.all() : new ArrayList<>();
        if (sites.isEmpty() && platforms.isEmpty() && !includeApple) {
            postError(token, () -> callback.onError("暂无可用音乐源，请在设置中启用音乐站或导入洛雪音源"));
            return token;
        }
        int appleRegions = includeApple ? AppleMusicApi.COUNTRIES.length : 0;
        SearchState state = new SearchState(sites.size() + platforms.size() + appleRegions);
        for (Site site : sites) {
            EXECUTOR.execute(() -> {
                List<Candidate> found = new ArrayList<>();
                String failure = null;
                try {
                    if (MusicT4.isSiteEnabled(site)) found.addAll(searchSite(site, query));
                } catch (Exception e) {
                    if (MusicT4.isSiteEnabled(site)) {
                        failure = MusicT4.shortName(site) + "：" + messageOf(e);
                    }
                }
                SearchResult snapshot;
                synchronized (state) {
                    state.candidates.addAll(found);
                    if (failure != null) state.failures.put(site.getKey(), failure);
                    state.done++;
                    snapshot = state.snapshot(query);
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        for (MusicPlatforms.Platform platform : platforms) {
            EXECUTOR.execute(() -> {
                List<Candidate> found = new ArrayList<>();
                String failure = null;
                try {
                    if (MusicSourceManager.hasEnabledSources()) {
                        found.addAll(searchPlatform(platform, query));
                    }
                } catch (Exception e) {
                    if (MusicSourceManager.hasEnabledSources()) {
                        failure = platform.name + "：" + messageOf(e);
                    }
                }
                SearchResult snapshot;
                synchronized (state) {
                    state.candidates.addAll(found);
                    if (failure != null) state.failures.put(LX_SITE_PREFIX + platform.id, failure);
                    state.done++;
                    snapshot = state.snapshot(query);
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        if (includeApple) {
            for (String country : AppleMusicApi.COUNTRIES) {
                EXECUTOR.execute(() -> {
                    List<MusicTrack> found = new ArrayList<>();
                    try {
                        found.addAll(searchApple(country, query));
                    } catch (Exception ignored) {
                        // Apple 是补充目录：单区超时/失败静默降级，不记失败源、不报错。
                    }
                    SearchResult snapshot;
                    synchronized (state) {
                        state.appleTracks.addAll(found);
                        state.done++;
                        snapshot = state.snapshot(query);
                    }
                    post(token, () -> callback.onUpdate(snapshot));
                });
            }
        }
        return token;
    }

    /**
     * Apple 单区搜索：成人过滤口径与洛雪平台歌曲一致（明确成人词），不绕过屏蔽；
     * 另加 Apple 自带 explicit 标记（track/collectionExplicitness），屏蔽开启时
     * explicit 条目整条丢弃（不挂徽标、不成试听卡），关闭时保留。
     * 收藏/最近的既有条目不走这里，行为不动。
     */
    private static List<MusicTrack> searchApple(String country, String query) throws IOException {
        List<MusicTrack> tracks = AppleMusicApi.search(query, country);
        List<MusicTrack> kept = new ArrayList<>();
        if (tracks == null) return kept;
        boolean blockAdult = AdultFilter.isEnabled();
        for (MusicTrack track : tracks) {
            if (track == null || TextUtils.isEmpty(track.name)) continue;
            if (blockAdult && (track.explicit
                    || AdultFilter.matchesExplicit(track.name, track.singer, track.album))) continue;
            kept.add(track);
        }
        return kept;
    }

    /** T4 站搜索展开到歌曲：搜索 Vod（歌单/歌手/专辑）逐个拉详情取集，按关键词相关性过滤。 */
    private static List<Candidate> searchSite(Site site, String query) throws Exception {
        Result result = siteCall(site.getKey(), () -> SiteApi.searchContent(site, query, false, "1"));
        List<Candidate> candidates = new ArrayList<>();
        if (result == null || result.getList() == null) return candidates;
        String label = MusicT4.shortName(site);
        String queryNorm = normalize(query);
        Set<String> seen = new HashSet<>();
        int vodCount = 0;
        for (Vod vod : result.getList()) {
            if (vod == null || TextUtils.isEmpty(vod.getId()) || vodCount >= MAX_SEARCH_VODS_PER_SITE) continue;
            if (candidates.size() >= MAX_SEARCH_TRACKS_PER_SITE) break;
            vodCount++;
            Vod detail;
            try {
                Result detailResult = siteCall(site.getKey(), () -> SiteApi.detailContent(site.getKey(), vod.getId()));
                detail = detailResult == null ? null : detailResult.getVod();
            } catch (Exception e) {
                continue;
            }
            if (detail == null || TextUtils.isEmpty(detail.getName())) detail = vod;
            String cover = !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : vod.getPic();
            boolean containerMatch = containsNormalized(detail.getName(), queryNorm)
                    || containsNormalized(detail.getActor(), queryNorm)
                    || containsNormalized(vod.getName(), queryNorm);
            for (MusicTrack track : buildTracks(site, label, detail, cover)) {
                if (candidates.size() >= MAX_SEARCH_TRACKS_PER_SITE) break;
                parseSingerPrefix(track, detail);
                if (!containerMatch && !containsNormalized(track.name, queryNorm)
                        && !containsNormalized(track.singer, queryNorm)) continue;
                if (!seen.add(track.id)) continue;
                String quality = TextUtils.isEmpty(track.qualityLabel) ? "自动音质" : track.qualityLabel;
                candidates.add(new Candidate(track, "t4", label, quality, candidateRank(track)));
            }
        }
        return candidates;
    }

    /** 集名形如「歌手 - 歌名」且歌手段与详情演员/歌单名吻合时拆分，助与洛雪结果合并。 */
    private static void parseSingerPrefix(MusicTrack track, Vod detail) {
        if (track == null || TextUtils.isEmpty(track.name) || !track.name.contains(" - ")) return;
        String[] parts = track.name.split(" - ", 2);
        if (parts.length != 2) return;
        String left = parts[0].trim();
        String right = parts[1].trim();
        if (left.isEmpty() || right.isEmpty()) return;
        String actor = detail == null ? "" : detail.getActor();
        String container = detail == null ? "" : detail.getName();
        if (left.equals(actor) || left.equals(container)) {
            track.singer = left;
            track.name = right;
        } else if (right.equals(actor) || right.equals(container)) {
            track.singer = right;
            track.name = left;
        }
    }

    private static List<Candidate> searchPlatform(MusicPlatforms.Platform platform, String query) throws IOException {
        List<MusicTrack> tracks = MusicPlatforms.api(platform.id).search(query);
        List<Candidate> candidates = new ArrayList<>();
        boolean lxUsable = MusicSourceManager.hasEnabledSources();
        String quality = lxUsable ? "洛雪自动" : "洛雪未导入";
        int rank = lxUsable ? 70 : 10;
        if (tracks == null) return candidates;
        for (MusicTrack track : tracks) {
            if (candidates.size() >= MAX_SEARCH_TRACKS_PER_PLATFORM) break;
            if (track == null || TextUtils.isEmpty(track.id) || TextUtils.isEmpty(track.name)) continue;
            if (AdultFilter.isEnabled()
                    && AdultFilter.matchesExplicit(track.name, track.singer, track.album)) continue;
            track.sourceLabel = platform.name;
            track.qualityLabel = quality;
            candidates.add(new Candidate(track, "lx", platform.name, quality, rank));
        }
        return candidates;
    }

    private static final class SearchState {
        final List<Candidate> candidates = new ArrayList<>();
        /** Apple 三区原始条目（聚合搜索才有）；快照时与国内合并结果匹配挂徽标/成试听卡。 */
        final List<MusicTrack> appleTracks = new ArrayList<>();
        /** 失败源按 siteKey（洛雪为 lx:平台）记，快照时停用的源不再报失败名。 */
        final Map<String, String> failures = new LinkedHashMap<>();
        final int total;
        int done;

        SearchState(int total) {
            this.total = total;
        }

        /** 调用方须持有 this 锁。每次按已到达候选全量重合并，增量快照自洽。 */
        SearchResult snapshot(String query) {
            // 在途被停用的源候选不进合并结果（同歌其它已启用源候选保留）。
            Set<String> enabledKeys = enabledSiteKeys();
            boolean lxEnabled = MusicSourceManager.hasEnabledSources();
            List<Candidate> visible = new ArrayList<>();
            for (Candidate candidate : candidates) {
                if (isCandidateEnabled(candidate, enabledKeys, lxEnabled)) visible.add(candidate);
            }
            List<String> visibleFailures = new ArrayList<>();
            for (Map.Entry<String, String> entry : failures.entrySet()) {
                boolean sourceEnabled = entry.getKey().startsWith(LX_SITE_PREFIX)
                        ? lxEnabled : enabledKeys.contains(entry.getKey());
                if (sourceEnabled) visibleFailures.add(entry.getValue());
            }
            List<UnifiedTrack> merged = pruneDisabledTracks(merge(visible, query));
            if (!appleTracks.isEmpty()) merged = attachApple(merged, appleTracks, query);
            return new SearchResult(query, merged,
                    visibleFailures, done, total, done >= total);
        }
    }

    /** 同名同歌手合并：歌手未知（T4 兜底为来源名）的候选按歌名并入已知歌手组。 */
    static List<UnifiedTrack> merge(List<Candidate> candidates, String query) {
        Map<String, TrackBuilder> byExact = new LinkedHashMap<>();
        Map<String, TrackBuilder> byName = new LinkedHashMap<>();
        List<TrackBuilder> builders = new ArrayList<>();
        for (Candidate candidate : candidates) {
            MusicTrack track = candidate.track;
            String nameKey = normalize(track.name);
            if (nameKey.isEmpty()) continue;
            String singerKey = singerKey(track, candidate.sourceLabel);
            TrackBuilder builder = null;
            if (!singerKey.isEmpty()) builder = byExact.get(nameKey + "|" + singerKey);
            if (builder == null) {
                TrackBuilder sameName = byName.get(nameKey);
                if (sameName != null && (singerKey.isEmpty() || sameName.singerKey.isEmpty())) builder = sameName;
            }
            if (builder == null) {
                builder = new TrackBuilder(nameKey);
                builders.add(builder);
                byName.putIfAbsent(nameKey, builder);
            }
            builder.add(candidate, singerKey);
            if (!builder.singerKey.isEmpty()) byExact.put(nameKey + "|" + builder.singerKey, builder);
        }
        String queryNorm = normalize(query);
        List<UnifiedTrack> result = new ArrayList<>();
        for (TrackBuilder builder : builders) result.add(builder.build());
        result.sort(Comparator.comparingInt((UnifiedTrack t) -> relevance(t, queryNorm)).reversed()
                .thenComparing(t -> t.name));
        return result;
    }

    /**
     * Apple 条目并入国内合并结果：一首歌一张卡。
     * 先把三区同一首歌（规范化歌名+歌手一致、时长差 ≤3 秒）并成一条、徽标汇总；
     * 再与国内卡匹配：规范化歌名相等、歌手一致（国内歌手未知时放行）、
     * 两边时长都已知时差 ≤3 秒（>3 秒视为不同版本不合并）——匹配上只挂
     * Apple 徽标与试听/商店地址，播放仍走国内候选；未匹配且有试听地址的
     * 单独成「仅试听30秒」卡，无试听地址的丢弃（不出点不动的卡）。
     * 歌手与时长双未知（两边都无从核对、只剩歌名相同）时不匹配，宁可多一张
     * 试听卡，也不误挂徽标/封面、或在国内源停用降级时播错试听；单未知照旧放行。
     * 排序：可直接播放排前，其余保持相关性序（稳定排序，国内原序不乱）。
     * <p>本方法在 SearchState 锁内被调用：每条 Apple/国内卡的 matchKey/singerKey
     * 只预计算一次，比较全用缓存值，不在锁内反复跑正则或分配 sourceLabels；
     * 三区先按 US/HK/CN 定序（区内保持相关性序），徽标序与代表条目不随到达序漂移。
     */
    static List<UnifiedTrack> attachApple(List<UnifiedTrack> domestic,
                                          List<MusicTrack> appleTracks, String query) {
        // 三区定序：US→HK→CN 稳定排序，代表条目/徽标序固定，不看哪区先返回。
        List<MusicTrack> ordered = new ArrayList<>();
        for (MusicTrack apple : appleTracks) {
            if (apple != null && !TextUtils.isEmpty(apple.name)) ordered.add(apple);
        }
        ordered.sort(Comparator.comparingInt(MusicUnified::appleRegionRank));
        // 预计算国内卡匹配键（knownSinger 只算一次，且不分配 sourceLabels）。
        List<String> domesticNameKeys = new ArrayList<>(domestic.size());
        List<String> domesticSingerKeys = new ArrayList<>(domestic.size());
        for (UnifiedTrack track : domestic) {
            domesticNameKeys.add(matchKey(track.name));
            domesticSingerKeys.add(knownSingerKey(track));
        }
        // 三区去重：同歌保留首现条目（定序后即美区优先），徽标/试听/商店地址补齐。
        List<AppleEntry> deduped = new ArrayList<>();
        for (MusicTrack apple : ordered) {
            String nameKey = matchKey(apple.name);
            String singerKey = matchSingerKey(apple.singer);
            AppleEntry hit = null;
            for (AppleEntry entry : deduped) {
                if (sameSongKeys(entry.nameKey, entry.singerKey, entry.track.durationMs,
                        nameKey, singerKey, apple.durationMs)) {
                    hit = entry;
                    break;
                }
            }
            if (hit == null) {
                AppleEntry entry = new AppleEntry(apple, nameKey, singerKey);
                if (!TextUtils.isEmpty(apple.sourceLabel)) entry.labels.add(apple.sourceLabel);
                deduped.add(entry);
            } else {
                if (!TextUtils.isEmpty(apple.sourceLabel) && !hit.labels.contains(apple.sourceLabel)) {
                    hit.labels.add(apple.sourceLabel);
                }
                if (TextUtils.isEmpty(hit.track.previewUrl) && !TextUtils.isEmpty(apple.previewUrl)) {
                    hit.track.previewUrl = apple.previewUrl;
                }
                if (TextUtils.isEmpty(hit.track.appleTrackUrl) && !TextUtils.isEmpty(apple.appleTrackUrl)) {
                    hit.track.appleTrackUrl = apple.appleTrackUrl;
                }
                if (TextUtils.isEmpty(hit.track.cover) && !TextUtils.isEmpty(apple.cover)) {
                    hit.track.cover = apple.cover;
                }
            }
        }
        List<UnifiedTrack> result = new ArrayList<>(domestic);
        // 国内卡的 Apple 附加信息（下标对齐 result 前段），匹配后统一重建不可变卡。
        Map<Integer, List<String>> matchedLabels = new HashMap<>();
        Map<Integer, MusicTrack> matchedApple = new HashMap<>();
        for (AppleEntry entry : deduped) {
            MusicTrack apple = entry.track;
            int best = -1;
            long bestDiff = Long.MAX_VALUE;
            for (int i = 0; i < domestic.size(); i++) {
                UnifiedTrack track = domestic.get(i);
                // 歌手、时长双未知（任一边缺失即无从核对）只剩歌名相同：不匹配。
                boolean singerVerifiable = !domesticSingerKeys.get(i).isEmpty()
                        && !entry.singerKey.isEmpty();
                boolean durationVerifiable = track.durationMs > 0 && apple.durationMs > 0;
                if (!singerVerifiable && !durationVerifiable) continue;
                if (!sameSongKeys(domesticNameKeys.get(i), domesticSingerKeys.get(i), track.durationMs,
                        entry.nameKey, entry.singerKey, apple.durationMs)) continue;
                long diff = durationVerifiable
                        ? Math.abs(track.durationMs - apple.durationMs) : 0;
                if (diff < bestDiff) {
                    bestDiff = diff;
                    best = i;
                }
            }
            if (best >= 0) {
                List<String> labels = matchedLabels.computeIfAbsent(best, key -> new ArrayList<>());
                for (String label : entry.labels) {
                    if (!labels.contains(label)) labels.add(label);
                }
                matchedApple.putIfAbsent(best, apple);
            } else if (!TextUtils.isEmpty(apple.previewUrl)) {
                result.add(new UnifiedTrack(
                        "apple|" + entry.nameKey + "|" + entry.singerKey,
                        apple.name, apple.singer == null ? "" : apple.singer,
                        apple.album == null ? "" : apple.album,
                        apple.cover == null ? "" : apple.cover, apple.durationMs,
                        new ArrayList<>(), entry.labels,
                        apple.previewUrl, apple.appleTrackUrl, apple.id));
            }
        }
        for (Map.Entry<Integer, MusicTrack> entry : matchedApple.entrySet()) {
            int index = entry.getKey();
            UnifiedTrack track = result.get(index);
            MusicTrack apple = entry.getValue();
            List<String> labels = matchedLabels.get(index);
            labels.sort(Comparator.comparingInt(MusicUnified::appleLabelRank));
            result.set(index, new UnifiedTrack(track.key, track.name, track.singer, track.album,
                    TextUtils.isEmpty(track.cover) ? apple.cover : track.cover,
                    track.durationMs > 0 ? track.durationMs : apple.durationMs,
                    track.candidates, labels,
                    apple.previewUrl, apple.appleTrackUrl, apple.id));
        }
        // 相关性分预计算一次，排序比较只查缓存，不反复 normalize。
        String queryNorm = normalize(query);
        Map<UnifiedTrack, Integer> scores = new HashMap<>();
        for (UnifiedTrack track : result) scores.put(track, relevance(track, queryNorm));
        result.sort(Comparator
                .comparingInt((UnifiedTrack t) -> t.isPlayable() ? 0 : 1)
                .thenComparing(Comparator.comparingInt(
                        (UnifiedTrack t) -> scores.getOrDefault(t, 0)).reversed()));
        return result;
    }

    /** Apple 去重条目 + 预计算匹配键（锁内比较只用缓存值）。 */
    private static final class AppleEntry {
        final MusicTrack track;
        final String nameKey;
        final String singerKey;
        final List<String> labels = new ArrayList<>();

        AppleEntry(MusicTrack track, String nameKey, String singerKey) {
            this.track = track;
            this.nameKey = nameKey;
            this.singerKey = singerKey;
        }
    }

    /** Apple 区定序：US=0 / HK=1 / CN=2，未知区垫底（id 形如 apple:US:trackId）。 */
    private static int appleRegionRank(MusicTrack track) {
        String id = track == null || track.id == null ? "" : track.id;
        if (id.startsWith("apple:US:")) return 0;
        if (id.startsWith("apple:HK:")) return 1;
        if (id.startsWith("apple:CN:")) return 2;
        return appleLabelRank(track == null ? "" : track.sourceLabel);
    }

    /** Apple 区徽标定序（与 appleRegionRank 同序），徽标展示恒为美区/港区/中国区。 */
    private static int appleLabelRank(String label) {
        if ("Apple美区".equals(label)) return 0;
        if ("Apple港区".equals(label)) return 1;
        if ("Apple中国区".equals(label)) return 2;
        return 3;
    }

    /**
     * 国内卡歌手匹配键：T4 无演员时歌手兜底为来源名，匹配时视为未知（返回空）。
     * 直接遍历候选比对，不分配 sourceLabels 列表。
     */
    private static String knownSingerKey(UnifiedTrack track) {
        if (track == null || TextUtils.isEmpty(track.singer)) return "";
        for (Candidate candidate : track.candidates) {
            if (track.singer.equals(candidate.sourceLabel)) return "";
        }
        return matchSingerKey(track.singer);
    }

    /**
     * 同一首歌判定（预计算键版，Apple↔国内 / Apple 三区间共用）：
     * 规范化歌名相等；歌手两边都已知时必须一致（不同歌手同名歌不合并），
     * 一边未知（国内 T4 歌手兜底为空/来源名）时放行靠歌名+时长；
     * 时长两边都已知时差 >3 秒视为不同版本（Live/伴奏/加长版）不合并，
     * 一边未知时不因时长否决（T4 集时长常为 0，歌名+歌手已足够强）。
     * 双未知不匹配的守卫在 attachApple 国内匹配处单独做（三区去重不适用）。
     */
    private static boolean sameSongKeys(String nameKeyA, String singerKeyA, long durationA,
                                        String nameKeyB, String singerKeyB, long durationB) {
        if (nameKeyA.isEmpty() || !nameKeyA.equals(nameKeyB)) return false;
        if (!singerKeyA.isEmpty() && !singerKeyB.isEmpty()
                && !singerKeyA.equals(singerKeyB)) return false;
        return durationA <= 0 || durationB <= 0
                || Math.abs(durationA - durationB) <= 3000;
    }

    /**
     * 匹配用歌名规范化：在 normalize（小写、去空格标点）基础上，
     * 去掉 feat./ft./featuring 及其后内容、含 feat 的括号段；
     * 其它括号后缀（Live/伴奏/Remix 等版本标记）保留，避免不同版本误合并。
     */
    static String matchKey(String name) {
        if (TextUtils.isEmpty(name)) return "";
        String text = name;
        // 去掉含 feat/ft/featuring 的括号段，如「歌名 (feat. X)」「歌名（ft. X）」。
        text = text.replaceAll("(?i)[(（\\[【][^)）\\]】]*\\b(feat|ft|featuring)\\b[^)）\\]】]*[)）\\]】]", " ");
        // 去掉裸 feat 后缀，如「歌名 feat. X」「歌名 - feat. X」。
        text = text.replaceAll("(?i)[\\s\\-–—]*\\b(feat|ft|featuring)\\b.*$", " ");
        return normalize(text);
    }

    /** 匹配用歌手规范化：取第一位歌手、去 feat 后缀，再 normalize；未知歌手返回空。 */
    static String matchSingerKey(String singer) {
        if (TextUtils.isEmpty(singer)) return "";
        String first = singer.split("[/、&，,;；|]")[0];
        first = first.replaceAll("(?i)[\\s\\-–—]*\\b(feat|ft|featuring)\\b.*$", " ");
        first = first.replaceAll("(?i)[(（\\[【][^)）\\]】]*[)）\\]】]", " ");
        return normalize(first);
    }

    private static final class TrackBuilder {
        final String nameKey;
        String singerKey = "";
        String name = "";
        String singer = "";
        String album = "";
        String cover = "";
        long durationMs;
        final List<Candidate> candidates = new ArrayList<>();
        final Set<String> candidateIds = new HashSet<>();

        TrackBuilder(String nameKey) {
            this.nameKey = nameKey;
        }

        void add(Candidate candidate, String candidateSingerKey) {
            MusicTrack track = candidate.track;
            String identity = candidate.kind + "|" + track.source + "|" + track.t4SiteKey + "|" + track.id;
            if (candidateIds.add(identity)) candidates.add(candidate);
            if (singerKey.isEmpty() && !candidateSingerKey.isEmpty()) {
                singerKey = candidateSingerKey;
                singer = track.singer == null ? "" : track.singer;
            }
            if (name.isEmpty() || (track.name != null && track.name.length() < name.length()
                    && normalize(track.name).equals(nameKey))) {
                name = track.name == null ? "" : track.name;
            }
            if (album.isEmpty() && !TextUtils.isEmpty(track.album)) album = track.album;
            if (cover.isEmpty() && !TextUtils.isEmpty(track.effectiveCover())) cover = track.effectiveCover();
            durationMs = Math.max(durationMs, track.durationMs);
        }

        UnifiedTrack build() {
            List<Candidate> sorted = new ArrayList<>(candidates);
            sorted.sort(Comparator.comparingInt((Candidate c) -> c.qualityRank).reversed());
            String displaySinger = singer;
            if (displaySinger.isEmpty() && !sorted.isEmpty()) displaySinger = sorted.get(0).track.singer;
            return new UnifiedTrack(nameKey + "|" + singerKey, name,
                    displaySinger == null ? "" : displaySinger, album, cover, durationMs, sorted);
        }
    }

    private static int relevance(UnifiedTrack track, String queryNorm) {
        if (queryNorm.isEmpty()) return track.candidates.size();
        String nameNorm = normalize(track.name);
        String singerNorm = normalize(track.singer);
        int score = 0;
        if (nameNorm.equals(queryNorm)) score += 100;
        else if (nameNorm.contains(queryNorm)) score += 60;
        else if (queryNorm.contains(nameNorm) && !nameNorm.isEmpty()) score += 40;
        if (!singerNorm.isEmpty() && (singerNorm.contains(queryNorm) || queryNorm.contains(singerNorm))) score += 30;
        score += track.candidates.size() * 2;
        if (!track.candidates.isEmpty()) score += track.candidates.get(0).qualityRank / 10;
        return score;
    }

    // ---------- 播放解析容灾 ----------

    /** 异步容灾解析（主线程回调）：候选按音质降序逐个试，成功即返回。 */
    public static Token resolve(MusicTrack track, ResolveCallback callback) {
        Token token = new Token();
        EXECUTOR.execute(() -> {
            try {
                ResolvedTrack resolved = resolveSync(track);
                post(token, () -> callback.onSuccess(resolved));
            } catch (Exception e) {
                String message = messageOf(e);
                post(token, () -> callback.onError(message));
            }
        });
        return token;
    }

    /** 统一搜索点歌：等价 resolve(track.toPlayableTrack(), callback)。 */
    public static Token resolve(UnifiedTrack track, ResolveCallback callback) {
        return resolve(track == null ? null : track.toPlayableTrack(), callback);
    }

    /**
     * 同步容灾解析（后台线程调用，MusicService 播放路径用）：
     * track 带 unifiedCandidates 时按音质排序逐个候选试（本地文件优先；
     * T4 候选内先试高音质线路并自动选最高音质；洛雪候选走多音源容灾），
     * 无候选时只试 track 本身（兼容旧队列/收藏/下载）。全部失败抛汇总原因。
     */
    public static ResolvedTrack resolveSync(MusicTrack track) throws IOException {
        if (track == null) throw new IOException("歌曲信息无效");
        List<MusicTrack> candidates = new ArrayList<>();
        if (!track.candidates().isEmpty()) candidates.addAll(track.candidates());
        else candidates.add(track);
        candidates.sort(Comparator.comparingInt(MusicUnified::candidateRank).reversed());
        List<String> failures = new ArrayList<>();
        Set<String> tried = new HashSet<>();
        for (MusicTrack candidate : candidates) {
            if (candidate == null) continue;
            String identity = candidate.source + "|" + candidate.t4SiteKey + "|" + candidate.t4Flag
                    + "|" + candidate.t4EpisodeUrl + "|" + candidate.id + "|" + candidate.localPath;
            if (!tried.add(identity)) continue;
            String label = TextUtils.isEmpty(candidate.sourceLabel) ? labelOf(candidate) : candidate.sourceLabel;
            try {
                ResolvedTrack resolved = resolveCandidate(candidate, label);
                // 把实际音质信息回填代表 track，播放页音质入口据此展示。
                if (resolved.resolved.qualityNames != null && !resolved.resolved.qualityNames.isEmpty()) {
                    track.t4QualityNames = new ArrayList<>(resolved.resolved.qualityNames);
                    track.t4QualityIndex = resolved.resolved.qualityIndex;
                }
                if (!TextUtils.isEmpty(resolved.qualityLabel)) track.qualityLabel = resolved.qualityLabel;
                if (!TextUtils.isEmpty(resolved.sourceLabel)) track.sourceLabel = resolved.sourceLabel;
                return resolved;
            } catch (Exception e) {
                failures.add(label + "：" + messageOf(e));
            }
        }
        if (failures.size() == 1) throw new IOException(failures.get(0));
        throw new IOException("全部来源解析失败（" + String.join("；", failures.subList(0, Math.min(4, failures.size()))) + "）");
    }

    private static ResolvedTrack resolveCandidate(MusicTrack candidate, String label) throws Exception {
        // Apple 仅试听：直出 30 秒 preview，不走洛雪/T4 解析；
        // 匹配上国内源的卡候选里没有 Apple 条目，永远不会误播试听冒充全曲。
        if (candidate.isPreviewOnly()) {
            return new ResolvedTrack(new MusicT4.Resolved(candidate.previewUrl, null),
                    candidate, TextUtils.isEmpty(label) ? "Apple" : label, "仅试听30秒");
        }
        if (candidate.isLocal() && new File(candidate.localPath).exists()) {
            return new ResolvedTrack(
                    new MusicT4.Resolved(Uri.fromFile(new File(candidate.localPath)).toString(), null),
                    candidate, TextUtils.isEmpty(label) ? "本地" : label, "本地文件");
        }
        if (candidate.isT4()) {
            // 站内线路（音质）按等级降序逐个试，线路内再自动选最高音质。
            List<String[]> variants = new ArrayList<>();
            variants.add(new String[]{candidate.t4Flag == null ? "" : candidate.t4Flag, candidate.t4EpisodeUrl,
                    TextUtils.isEmpty(candidate.qualityLabel) ? "" : candidate.qualityLabel});
            if (candidate.t4FlagKeys != null && candidate.t4FlagUrls != null) {
                int count = Math.min(candidate.t4FlagKeys.size(), candidate.t4FlagUrls.size());
                for (int i = 0; i < count; i++) {
                    String name = candidate.t4FlagNames != null && i < candidate.t4FlagNames.size()
                            ? candidate.t4FlagNames.get(i) : "";
                    variants.add(new String[]{candidate.t4FlagKeys.get(i), candidate.t4FlagUrls.get(i), name});
                }
            }
            variants.sort(Comparator.comparingInt((String[] v) -> MusicT4.qualityRank(v[2])).reversed());
            List<String> failures = new ArrayList<>();
            Set<String> tried = new HashSet<>();
            for (String[] variant : variants) {
                if (TextUtils.isEmpty(variant[1]) || !tried.add(variant[0] + "|" + variant[1])) continue;
                MusicTrack clone = candidate.copy();
                clone.unifiedCandidates = new ArrayList<>();
                clone.t4Flag = variant[0];
                clone.t4EpisodeUrl = variant[1];
                clone.t4QualityIndex = -1;
                try {
                    MusicT4.Resolved resolved = siteCall(candidate.t4SiteKey, () -> MusicT4.resolvePreferHighest(clone));
                    String quality = variant[2];
                    if (resolved.qualityNames != null && resolved.qualityIndex >= 0
                            && resolved.qualityIndex < resolved.qualityNames.size()) {
                        quality = resolved.qualityNames.get(resolved.qualityIndex);
                    }
                    if (TextUtils.isEmpty(quality)) quality = "自动音质";
                    return new ResolvedTrack(resolved, candidate, label, quality);
                } catch (Exception e) {
                    failures.add(messageOf(e));
                }
            }
            throw new IOException(failures.isEmpty() ? "站点解析失败" : failures.get(0));
        }
        String url = LxHost.resolve(candidate);
        String quality = TextUtils.isEmpty(candidate.qualityLabel) ? "洛雪自动" : candidate.qualityLabel;
        return new ResolvedTrack(new MusicT4.Resolved(url, null), candidate, label, quality);
    }

    /** 候选有效音质等级：本地最高；T4 看最高线路/音质提示；洛雪可用时按 320K 档、未导入垫底。 */
    public static int candidateRank(MusicTrack track) {
        if (track == null) return 0;
        if (track.isPreviewOnly()) return 1;
        if (track.isLocal() && new File(track.localPath).exists()) return 1000;
        if (track.isT4()) {
            int rank = MusicT4.qualityRank(track.qualityLabel);
            if (track.t4FlagNames != null) {
                for (String name : track.t4FlagNames) rank = Math.max(rank, MusicT4.qualityRank(name));
            }
            return rank;
        }
        return MusicSourceManager.hasEnabledSources() ? 70 : 10;
    }

    private static String labelOf(MusicTrack track) {
        if ("apple".equals(track.source)) {
            return TextUtils.isEmpty(track.sourceLabel) ? "Apple" : track.sourceLabel;
        }
        if (track.isT4()) {
            Site site = findSite(track.t4SiteKey);
            String label = site == null ? "" : MusicT4.shortName(site);
            return label.isEmpty() ? "网络源" : label;
        }
        return MusicPlatforms.nameOf(track.source);
    }

    // ---------- 工具 ----------

    private interface SiteCall<T> {
        T run() throws Exception;
    }

    /** 同站串行、异站并行地执行 SiteApi 调用。 */
    private static <T> T siteCall(String siteKey, SiteCall<T> call) throws Exception {
        Object lock = SITE_LOCKS.computeIfAbsent(siteKey == null ? "" : siteKey, key -> new Object());
        synchronized (lock) {
            return call.run();
        }
    }

    /** 按 key 找站：先全部汇入音乐站（配置源+脚本源），再跨两源兜底（旧队列/收藏）。 */
    private static Site findSite(String siteKey) {
        for (Site site : MusicT4.allMusicSites()) {
            if (site.getKey().equals(siteKey)) return site;
        }
        return com.fongmi.android.tv.api.config.VodConfig.get().getSite(siteKey == null ? "" : siteKey);
    }

    /**
     * 洛雪歌单/榜单/歌手/新碟转混排 Item：合成 Vod 填 id/name/pic，
     * platformId/kind 标明来源，description 供 remarks()；成人项返回 null。
     */
    private static Item lxItem(MusicPlatforms.Platform platform, String kind, String id,
                               String name, String cover, String description) {
        if (platform == null || TextUtils.isEmpty(id) || TextUtils.isEmpty(name)) return null;
        if (AdultFilter.isEnabled() && AdultFilter.matchesExplicit(name, description)) return null;
        Vod vod = new Vod();
        vod.setId(id);
        vod.setName(name);
        vod.setPic(cover == null ? "" : cover);
        return new Item(vod, LX_SITE_PREFIX + platform.id, platform.name, platform.id, kind, description);
    }

    /** 洛雪歌曲转热歌榜候选：填来源/音质徽标、成人过滤、上限截断。 */
    private static List<Candidate> lxCandidates(MusicPlatforms.Platform platform,
                                                List<MusicTrack> tracks, String playlistCover) {
        List<Candidate> candidates = new ArrayList<>();
        if (tracks == null) return candidates;
        String quality = MusicSourceManager.hasEnabledSources() ? "洛雪自动" : "洛雪未导入";
        int rank = MusicSourceManager.hasEnabledSources() ? 70 : 10;
        for (MusicTrack track : tracks) {
            if (candidates.size() >= MAX_HOT_TRACKS_PER_SOURCE) break;
            if (track == null || TextUtils.isEmpty(track.id) || TextUtils.isEmpty(track.name)) continue;
            if (AdultFilter.isEnabled()
                    && AdultFilter.matchesExplicit(track.name, track.singer, track.album)) continue;
            if (TextUtils.isEmpty(track.source)) track.source = platform.id;
            track.sourceLabel = platform.name;
            track.qualityLabel = quality;
            if (TextUtils.isEmpty(track.playlistCover) && !TextUtils.isEmpty(playlistCover)) {
                track.playlistCover = playlistCover;
            }
            candidates.add(new Candidate(track, "lx", platform.name, quality, rank));
        }
        return candidates;
    }

    private static List<Item> toItems(Site site, List<Vod> vods) {
        return toItems(site, null, vods);
    }

    private static List<Item> toItems(Site site, SiteCategory siteCategory, List<Vod> vods) {
        List<Item> items = new ArrayList<>();
        if (vods == null) return items;
        String siteKey = siteCategory != null ? siteCategory.siteKey : site == null ? "" : site.getKey();
        String label = siteCategory != null ? siteCategory.sourceLabel
                : site == null ? "" : MusicT4.shortName(site);
        for (Vod vod : vods) {
            if (vod == null || TextUtils.isEmpty(vod.getId()) || TextUtils.isEmpty(vod.getName())) continue;
            if (AdultFilter.isEnabled()
                    && AdultFilter.matchesExplicit(vod.getName(), vod.getRemarks(), vod.getTypeName())) continue;
            items.add(new Item(vod, siteKey, label));
        }
        return items;
    }

    private static boolean isArtistCategory(Category category) {
        if (category == null) return false;
        if ("歌手".equals(category.name)) return true;
        for (SiteCategory siteCategory : category.sites) {
            if (KIND_ARTIST.equals(siteCategory.kind)) return true;
        }
        return false;
    }

    /**
     * 歌手去重合并源：同名歌手（归一化）只留一张卡，保留首现位置与封面（首现无封面取后续），
     * 其余来源挂到 merged，徽标拼全部来源名，点开各源歌曲合并（见 mergedTracksSync）。
     * 同源重复同名也合并；名字归一化为空的不合并。
     */
    private static List<Item> mergeArtists(List<Item> items) {
        Map<String, Item> firstByKey = new LinkedHashMap<>();
        Map<String, List<Item>> alternates = new LinkedHashMap<>();
        List<Item> order = new ArrayList<>();
        for (Item item : items) {
            String key = normalize(item.name());
            if (key.isEmpty() || !firstByKey.containsKey(key)) {
                if (!key.isEmpty()) {
                    firstByKey.put(key, item);
                    alternates.put(key, new ArrayList<>());
                }
                order.add(item);
            } else {
                alternates.get(key).add(item);
            }
        }
        List<Item> result = new ArrayList<>();
        for (Item item : order) {
            List<Item> others = alternates.get(normalize(item.name()));
            if (others == null || others.isEmpty()) {
                result.add(item);
                continue;
            }
            List<String> labels = new ArrayList<>();
            if (!TextUtils.isEmpty(item.sourceLabel)) labels.add(item.sourceLabel);
            String cover = item.cover();
            for (Item other : others) {
                if (!TextUtils.isEmpty(other.sourceLabel) && !labels.contains(other.sourceLabel)) {
                    labels.add(other.sourceLabel);
                }
                if (TextUtils.isEmpty(cover)) cover = other.cover();
            }
            Vod vod = new Vod();
            vod.setId(item.id());
            vod.setName(item.name());
            vod.setPic(cover == null ? "" : cover);
            String label = String.join("·", labels);
            String description = "歌手 · " + (others.size() + 1) + "个源";
            result.add(new Item(vod, item.siteKey, label, item.platformId, item.kind, description, others));
        }
        return result;
    }

    /** 按源序轮转混排并按 站+kind+id 去重（洛雪歌单/榜单 id 可能同号），任一源排前面都不会整段霸屏。 */
    private static List<Item> interleave(List<List<Item>> perSite) {
        List<Item> mixed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int max = 0;
        for (List<Item> items : perSite) max = Math.max(max, items.size());
        for (int i = 0; i < max; i++) {
            for (List<Item> items : perSite) {
                if (i >= items.size()) continue;
                Item item = items.get(i);
                if (seen.add(item.siteKey + "|" + item.kind + "|" + item.id())) mixed.add(item);
            }
        }
        return mixed;
    }

    /** 归一化歌名/歌手：小写、去音质词、只留字母数字（去空格标点），供合并与相关性判断。 */
    static String normalize(String text) {
        if (TextUtils.isEmpty(text)) return "";
        String lower = text.toLowerCase(Locale.ROOT)
                .replace("flac", "").replace("320k", "").replace("128k", "")
                .replace("无损", "").replace("高品质", "").replace("标准音质", "");
        StringBuilder builder = new StringBuilder();
        lower.codePoints().forEach(cp -> {
            if (Character.isLetterOrDigit(cp)) builder.appendCodePoint(cp);
        });
        return builder.toString();
    }

    private static boolean containsNormalized(String text, String queryNorm) {
        if (queryNorm.isEmpty()) return false;
        String norm = normalize(text);
        return !norm.isEmpty() && (norm.contains(queryNorm) || queryNorm.contains(norm));
    }

    /** 歌手合并键：取第一位歌手归一化；歌手为空或只是来源名（T4 兜底）时为空，表示未知。 */
    private static String singerKey(MusicTrack track, String sourceLabel) {
        String singer = track.singer == null ? "" : track.singer.trim();
        if (singer.isEmpty() || singer.equals(sourceLabel)) return "";
        String first = singer.split("[/、&，,;；|]")[0];
        int feat = first.toLowerCase(Locale.ROOT).indexOf("feat");
        if (feat > 0) first = first.substring(0, feat);
        return normalize(first);
    }

    private static void post(Token token, Runnable runnable) {
        App.post(() -> {
            if (!token.isCancelled()) runnable.run();
        });
    }

    private static void postError(Token token, Runnable runnable) {
        post(token, runnable);
    }

    private static String messageOf(Exception e) {
        String message = e == null ? "" : e.getMessage();
        return TextUtils.isEmpty(message) ? "网络异常" : message;
    }
}
