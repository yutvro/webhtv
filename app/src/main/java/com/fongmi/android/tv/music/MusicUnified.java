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
import com.fongmi.android.tv.music.api.MusicPlatforms;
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
 * 首页不用切换数据源——各真音乐 T4 站（小酷/易听/酷听等，见 {@link MusicT4#audioSites()}）
 * 的分类与歌单并行拉取、混排展示，每项带来源徽标（sourceLabel）；
 * 统一搜索并行搜全部 T4 站 + 洛雪五平台元数据，同名同歌手合并去重、保留多源候选与音质信息；
 * 点歌播放解析按音质排序逐个候选容灾（T4 站内先试高音质线路，失败换源；
 * 洛雪候选内部再走 {@link LxHost} 多音源容灾）。
 *
 * <p>线程约定：所有异步方法的回调都在主线程（App.post 投递），callback 不可为 null；
 * *Sync 方法必须在后台线程调用。
 * 每个异步方法返回 {@link Token}，页面切换/新请求时调用 token.cancel()，
 * 迟到结果不会再回调（网络请求本身不中断，只是结果被丢弃，防串页）。
 * 单源失败不拖垮整体：失败源记入快照的 failedSources，其余源照常陆续回调 onUpdate，
 * 全部源结束时再回调一次 complete=true 的 onUpdate。
 *
 * <p>成人过滤不绕过：T4 数据全部经 SiteApi（内部 AdultFilter + 黑名单，音乐口径不变），
 * 洛雪平台歌曲与 T4 歌曲名再按 AdultFilter 明确成人词口径复查一遍。
 */
public final class MusicUnified {

    private static final int MAX_SEARCH_VODS_PER_SITE = 8;
    private static final int MAX_SEARCH_TRACKS_PER_SITE = 60;
    private static final int MAX_SEARCH_TRACKS_PER_PLATFORM = 30;
    private static final int MAX_CANDIDATES_PER_TRACK = 12;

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

    public static final class SiteCategory {
        public final String siteKey;
        public final String sourceLabel;
        public final String typeId;
        public final String typeName;

        SiteCategory(String siteKey, String sourceLabel, String typeId, String typeName) {
            this.siteKey = siteKey;
            this.sourceLabel = sourceLabel;
            this.typeId = typeId;
            this.typeName = typeName;
        }
    }

    /** 混排歌单/榜单项：带来源徽标，点开用 {@link #loadTracks(Item, TracksCallback)}。 */
    public static final class Item {
        public final Vod vod;
        public final String siteKey;
        public final String sourceLabel;

        Item(Vod vod, String siteKey, String sourceLabel) {
            this.vod = vod;
            this.siteKey = siteKey;
            this.sourceLabel = sourceLabel;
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
        public final List<Item> items;
        public final List<String> failedSources;
        public final int doneSources;
        public final int totalSources;
        public final boolean complete;

        Home(List<Category> categories, List<Item> items, List<String> failedSources,
             int doneSources, int totalSources, boolean complete) {
            this.categories = categories;
            this.items = items;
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

    /** 统一搜索合并后的一首歌：多源候选按音质降序，toPlayableTrack() 给播放队列用。 */
    public static final class UnifiedTrack {
        public final String key;
        public final String name;
        public final String singer;
        public final String album;
        public final String cover;
        public final long durationMs;
        public final List<Candidate> candidates;

        UnifiedTrack(String key, String name, String singer, String album, String cover,
                     long durationMs, List<Candidate> candidates) {
            this.key = key;
            this.name = name;
            this.singer = singer;
            this.album = album;
            this.cover = cover;
            this.durationMs = durationMs;
            this.candidates = candidates;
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
            if (candidates.isEmpty()) return new MusicTrack();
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

    // ---------- 首页混排 ----------

    /**
     * 并行拉全部真音乐 T4 站首页：分类按名合并（歌单/榜单/歌手/新碟优先序），
     * 首页歌单按站轮转混排。陆续 onUpdate，单源失败只记 failedSources。
     */
    public static Token loadHome(HomeCallback callback) {
        Token token = new Token();
        List<Site> sites = MusicT4.audioSites();
        if (sites.isEmpty()) {
            postError(token, () -> callback.onError("暂无可用音乐源，请检查订阅配置"));
            return token;
        }
        HomeState state = new HomeState(sites.size());
        for (int i = 0; i < sites.size(); i++) {
            int index = i;
            Site site = sites.get(i);
            EXECUTOR.execute(() -> {
                List<Class> types = new ArrayList<>();
                List<Item> items = new ArrayList<>();
                String failure = null;
                try {
                    Result result = siteCall(site.getKey(), () -> SiteApi.homeContent(site));
                    if (result != null) {
                        if (result.getTypes() != null) types.addAll(result.getTypes());
                        items.addAll(toItems(site, result.getList()));
                    }
                } catch (Exception e) {
                    failure = MusicT4.shortName(site) + "：" + messageOf(e);
                }
                Home snapshot;
                synchronized (state) {
                    state.types.set(index, types);
                    state.items.set(index, items);
                    if (failure != null) state.failures.add(failure);
                    state.done++;
                    snapshot = state.snapshot(sites);
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        return token;
    }

    private static final class HomeState {
        final List<List<Class>> types = new ArrayList<>();
        final List<List<Item>> items = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        int done;

        HomeState(int siteCount) {
            for (int i = 0; i < siteCount; i++) {
                types.add(new ArrayList<>());
                items.add(new ArrayList<>());
            }
        }

        /** 调用方须持有 this 锁。分类合并与混排每次按站点固定序重建，顺序不随到达先后漂移。 */
        Home snapshot(List<Site> sites) {
            Map<String, CategoryBuilder> builders = new LinkedHashMap<>();
            int seq = 0;
            for (int i = 0; i < sites.size(); i++) {
                Site site = sites.get(i);
                for (Class type : types.get(i)) {
                    if (type == null || TextUtils.isEmpty(type.getTypeId())) continue;
                    String typeName = type.getTypeName() == null ? "" : type.getTypeName().trim();
                    if (typeName.isEmpty() || MusicT4.isExcludedName(typeName)) continue;
                    String unifiedName = unifiedCategoryName(typeName);
                    CategoryBuilder builder = builders.get(unifiedName);
                    if (builder == null) {
                        builder = new CategoryBuilder(unifiedName, categoryRank(unifiedName), seq++);
                        builders.put(unifiedName, builder);
                    }
                    builder.sites.putIfAbsent(site.getKey(),
                            new SiteCategory(site.getKey(), MusicT4.shortName(site), type.getTypeId(), typeName));
                }
            }
            List<CategoryBuilder> sorted = new ArrayList<>(builders.values());
            sorted.sort(Comparator.comparingInt((CategoryBuilder b) -> b.rank).thenComparingInt(b -> b.seq));
            List<Category> categories = new ArrayList<>();
            for (CategoryBuilder builder : sorted) {
                categories.add(new Category(builder.name, builder.name, new ArrayList<>(builder.sites.values())));
            }
            return new Home(categories, interleave(items), new ArrayList<>(failures),
                    done, sites.size(), done >= sites.size());
        }
    }

    private static final class CategoryBuilder {
        final String name;
        final int rank;
        final int seq;
        final Map<String, SiteCategory> sites = new LinkedHashMap<>();

        CategoryBuilder(String name, int rank, int seq) {
            this.name = name;
            this.rank = rank;
            this.seq = seq;
        }
    }

    private static String unifiedCategoryName(String typeName) {
        if (typeName.contains("歌单")) return "歌单";
        if (typeName.contains("榜单") || typeName.contains("排行")) return "榜单";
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

    // ---------- 分类混排 ----------

    /**
     * 并行拉统一分类在各站的同一页歌单，轮转混排、带徽标，陆续 onUpdate。
     * category 应取自最新 Home 快照（首页未 complete 时站点映射可能不全）。
     */
    public static Token loadCategory(Category category, int page, CategoryCallback callback) {
        Token token = new Token();
        if (category == null || category.sites.isEmpty()) {
            postError(token, () -> callback.onError("该分类暂无可用来源"));
            return token;
        }
        int requestPage = Math.max(1, page);
        CategoryState state = new CategoryState(category.sites.size());
        for (int i = 0; i < category.sites.size(); i++) {
            int index = i;
            SiteCategory siteCategory = category.sites.get(i);
            EXECUTOR.execute(() -> {
                List<Item> items = new ArrayList<>();
                boolean hasMore = false;
                String failure = null;
                try {
                    Site site = findSite(siteCategory.siteKey);
                    Result result = siteCall(siteCategory.siteKey, () -> SiteApi.categoryContent(
                            siteCategory.siteKey, siteCategory.typeId, String.valueOf(requestPage), false, new HashMap<>()));
                    if (result != null) {
                        items.addAll(toItems(site, siteCategory, result.getList()));
                        hasMore = result.getPageCount() != null && result.getPageCount() > requestPage;
                    }
                } catch (Exception e) {
                    failure = siteCategory.sourceLabel + "：" + messageOf(e);
                }
                CategoryPage snapshot;
                synchronized (state) {
                    state.items.set(index, items);
                    state.hasMore = state.hasMore || hasMore;
                    if (failure != null) state.failures.add(failure);
                    state.done++;
                    snapshot = new CategoryPage(category, requestPage, interleave(state.items), state.hasMore,
                            new ArrayList<>(state.failures), state.done, category.sites.size(),
                            state.done >= category.sites.size());
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        return token;
    }

    private static final class CategoryState {
        final List<List<Item>> items = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        boolean hasMore;
        int done;

        CategoryState(int siteCount) {
            for (int i = 0; i < siteCount; i++) items.add(new ArrayList<>());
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

    /** 同步拉歌单歌曲（后台线程调用）。 */
    public static List<MusicTrack> tracksSync(Item item) throws IOException {
        if (item == null || TextUtils.isEmpty(item.id())) throw new IOException("歌单无效");
        Site site = findSite(item.siteKey);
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

    /**
     * 点分类直接播放：拉分类第一页混排歌单前 limitItems 个，逐个拉详情汇总歌曲队列
     * （单歌单失败跳过）。主线程回调，队列顺序为混排歌单序、歌单内原序。
     */
    public static Token loadCategoryTracks(Category category, int limitItems, TracksCallback callback) {
        Token token = new Token();
        if (category == null || category.sites.isEmpty()) {
            postError(token, () -> callback.onError("该分类暂无可用来源"));
            return token;
        }
        EXECUTOR.execute(() -> {
            try {
                List<List<Item>> perSite = new ArrayList<>();
                for (SiteCategory siteCategory : category.sites) {
                    List<Item> items = new ArrayList<>();
                    try {
                        Site site = findSite(siteCategory.siteKey);
                        Result result = siteCall(siteCategory.siteKey, () -> SiteApi.categoryContent(
                                siteCategory.siteKey, siteCategory.typeId, "1", false, new HashMap<>()));
                        if (result != null) items.addAll(toItems(site, siteCategory, result.getList()));
                    } catch (Exception ignored) {
                        // 单源失败跳过，其余源歌单照常汇总。
                    }
                    perSite.add(items);
                }
                List<Item> mixed = interleave(perSite);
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
     * 统一搜索：并行搜全部真音乐 T4 站（搜索结果展开到歌曲级）+ 洛雪五平台，
     * 同名同歌手合并去重，候选保留来源/音质并按音质排序；陆续 onUpdate，
     * 单源失败只记 failedSources。洛雪未导入/未启用时其候选仍展示但排序垫底，
     * 点歌会先试 T4 候选，全部失败才报洛雪导入提示。
     */
    public static Token search(String keyword, SearchCallback callback) {
        Token token = new Token();
        String query = keyword == null ? "" : keyword.trim();
        if (query.isEmpty()) {
            postError(token, () -> callback.onError("请输入搜索关键词"));
            return token;
        }
        List<Site> sites = MusicT4.audioSites();
        List<MusicPlatforms.Platform> platforms = MusicPlatforms.all();
        SearchState state = new SearchState(sites.size() + platforms.size());
        for (Site site : sites) {
            EXECUTOR.execute(() -> {
                List<Candidate> found = new ArrayList<>();
                String failure = null;
                try {
                    found.addAll(searchSite(site, query));
                } catch (Exception e) {
                    failure = MusicT4.shortName(site) + "：" + messageOf(e);
                }
                SearchResult snapshot;
                synchronized (state) {
                    state.candidates.addAll(found);
                    if (failure != null) state.failures.add(failure);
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
                    found.addAll(searchPlatform(platform, query));
                } catch (Exception e) {
                    failure = platform.name + "：" + messageOf(e);
                }
                SearchResult snapshot;
                synchronized (state) {
                    state.candidates.addAll(found);
                    if (failure != null) state.failures.add(failure);
                    state.done++;
                    snapshot = state.snapshot(query);
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        return token;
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
        final List<String> failures = new ArrayList<>();
        final int total;
        int done;

        SearchState(int total) {
            this.total = total;
        }

        /** 调用方须持有 this 锁。每次按已到达候选全量重合并，增量快照自洽。 */
        SearchResult snapshot(String query) {
            return new SearchResult(query, merge(candidates, query), new ArrayList<>(failures),
                    done, total, done >= total);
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

    private static Site findSite(String siteKey) {
        for (Site site : MusicT4.audioSites()) {
            if (site.getKey().equals(siteKey)) return site;
        }
        return com.fongmi.android.tv.api.config.VodConfig.get().getSite(siteKey == null ? "" : siteKey);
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

    /** 按站点序轮转混排并按 站+id 去重，任一站排前面都不会整段霸屏。 */
    private static List<Item> interleave(List<List<Item>> perSite) {
        List<Item> mixed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int max = 0;
        for (List<Item> items : perSite) max = Math.max(max, items.size());
        for (int i = 0; i < max; i++) {
            for (List<Item> items : perSite) {
                if (i >= items.size()) continue;
                Item item = items.get(i);
                if (seen.add(item.siteKey + "|" + item.id())) mixed.add(item);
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
