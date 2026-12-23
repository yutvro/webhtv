package com.fongmi.android.tv.music;

import android.text.TextUtils;

import com.fongmi.android.tv.music.bean.MusicTrack;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 音乐五入口（每日推荐/歌单/排行榜/歌手/已下载）的真实封面映射（手机 + TV 共用）：
 * 入口图不是图标/色块，而是从已加载的真实数据里挑一张代表封面——
 * 排行榜取榜单项封面、歌单取歌单项封面、每日推荐取热歌封面、
 * 歌手取歌手项封面（首页混排通常没有歌手项时先用一首热歌封面，进过歌手分类后
 * 由 {@link #fromCategory} 换成真实歌手图）、已下载取本地已下载歌曲封面。
 * 五张尽量互不重复（同一封面不占两个入口）；挑不到的入口返回空 Cover，
 * UI 保留原彩色占位底 + 音符，等数据到达/进过对应分类后再换上真实封面。
 * 数据全部来自已成人过滤的 MusicUnified 首页/分类快照与本地下载列表，
 * 这里只做挑选，不发任何新请求。
 */
public final class MusicEntryCovers {

    /** 一张入口封面：name 供加载失败时的文字占位与无障碍描述，url 为空表示暂无封面。 */
    public static final class Cover {
        public static final Cover EMPTY = new Cover("", "");

        public final String name;
        public final String url;

        public Cover(String name, String url) {
            this.name = name == null ? "" : name;
            this.url = url == null ? "" : url.trim();
        }

        public boolean isEmpty() {
            return url.isEmpty();
        }
    }

    public final Cover daily;
    public final Cover playlist;
    public final Cover chart;
    public final Cover artist;

    private MusicEntryCovers(Cover daily, Cover playlist, Cover chart, Cover artist) {
        this.daily = daily;
        this.playlist = playlist;
        this.chart = chart;
        this.artist = artist;
    }

    public static MusicEntryCovers empty() {
        return new MusicEntryCovers(Cover.EMPTY, Cover.EMPTY, Cover.EMPTY, Cover.EMPTY);
    }

    /**
     * 从首页快照挑四入口封面（已下载另走 {@link #downloaded}）。
     *
     * @param items     首页混排项（歌单/榜单，洛雪项带 kind，T4 项按名称判榜单）
     * @param hotCovers 热歌封面（按榜单名次序，调用方从 hotTracks/hotPlayable 转出）
     */
    public static MusicEntryCovers fromHome(List<MusicUnified.Item> items, List<Cover> hotCovers) {
        // 自带停用过滤：调用方传旧缓存时，停用源的歌单/榜单封面也不上入口。
        List<MusicUnified.Item> safeItems = MusicUnified.pruneDisabledItems(items);
        List<Cover> safeHot = hotCovers == null ? new ArrayList<>() : hotCovers;
        Set<String> used = new HashSet<>();
        // 语义最明确的先挑：榜单、歌单；每日推荐固定取热歌榜首（点入口播的也是它），
        // 无榜单项时排行榜再从热歌里补一张，歌手最后取歌手项或热歌。
        Cover chart = firstItem(safeItems, used, MusicEntryCovers::isChart);
        Cover playlist = firstItem(safeItems, used, MusicEntryCovers::isPlaylist);
        Cover daily = firstCover(safeHot, used);
        if (daily.isEmpty()) daily = firstItem(safeItems, used, item -> true);
        if (chart.isEmpty()) chart = firstCover(safeHot, used);
        Cover artist = firstItem(safeItems, used, MusicEntryCovers::isArtist);
        if (artist.isEmpty()) artist = firstCover(safeHot, used);
        return new MusicEntryCovers(daily, playlist, chart, artist);
    }

    /**
     * 进过某分类后用该分类第一张真实封面覆盖对应入口
     * （歌单分类→歌单入口、榜单分类→排行榜入口、歌手分类→歌手入口），
     * 歌手入口靠这条拿到真实歌手图。分类名不对应三入口时返回 null。
     *
     * @return 入口键 "playlist"/"chart"/"artist"，不对应返回 null
     */
    public static String entryKeyForCategory(String categoryName) {
        if (TextUtils.isEmpty(categoryName)) return null;
        if (categoryName.contains("歌手")) return "artist";
        if (categoryName.contains("榜") || categoryName.contains("排行")) return "chart";
        if (categoryName.contains("歌单")) return "playlist";
        return null;
    }

    /** 分类页第一张带封面的已启用项（该分类的代表封面）；没有返回空 Cover。 */
    public static Cover fromCategory(List<MusicUnified.Item> items) {
        if (items != null) {
            for (MusicUnified.Item item : MusicUnified.pruneDisabledItems(items)) {
                if (item != null && !TextUtils.isEmpty(item.cover())) {
                    return new Cover(item.name(), item.cover());
                }
            }
        }
        return Cover.EMPTY;
    }

    /** 已下载入口封面：本地已下载列表里第一首带封面的歌（歌曲封面优先、歌单封面兜底）。 */
    public static Cover downloaded(List<MusicTrack> tracks) {
        if (tracks != null) {
            for (MusicTrack track : tracks) {
                if (track != null && !TextUtils.isEmpty(track.effectiveCover())) {
                    return new Cover(track.name, track.effectiveCover());
                }
            }
        }
        return Cover.EMPTY;
    }

    // ---------- 挑选工具（挑中即登记 used，保证五入口封面互不重复） ----------

    private interface ItemPredicate {
        boolean test(MusicUnified.Item item);
    }

    private static Cover firstItem(List<MusicUnified.Item> items, Set<String> used,
                                   ItemPredicate predicate) {
        for (MusicUnified.Item item : items) {
            if (item == null || TextUtils.isEmpty(item.cover())) continue;
            if (!predicate.test(item)) continue;
            if (used.add(item.cover().trim())) return new Cover(item.name(), item.cover());
        }
        return Cover.EMPTY;
    }

    private static Cover firstCover(List<Cover> covers, Set<String> used) {
        for (Cover cover : covers) {
            if (cover == null || cover.isEmpty()) continue;
            if (used.add(cover.url)) return cover;
        }
        return Cover.EMPTY;
    }

    private static boolean isChart(MusicUnified.Item item) {
        if (MusicUnified.KIND_CHART.equals(item.kind)) return true;
        String name = item.name();
        return name != null && (name.contains("榜") || name.contains("排行"));
    }

    private static boolean isPlaylist(MusicUnified.Item item) {
        if (MusicUnified.KIND_PLAYLIST.equals(item.kind)) return true;
        // T4 首页项 kind 统一为 t4，只能按名称排除榜单/歌手后当歌单。
        if (!MusicUnified.KIND_T4.equals(item.kind) || isChart(item)) return false;
        String name = item.name();
        return name == null || !name.contains("歌手");
    }

    private static boolean isArtist(MusicUnified.Item item) {
        return MusicUnified.KIND_ARTIST.equals(item.kind);
    }
}
