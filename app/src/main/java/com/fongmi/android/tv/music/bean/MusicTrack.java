package com.fongmi.android.tv.music.bean;

import java.io.Serializable;
import java.util.ArrayList;

public class MusicTrack implements Serializable {
    public String id = "";
    public String name = "";
    public String singer = "";
    public String album = "";
    public String albumId = "";
    public String cover = "";
    /** 外边歌单封面（点图片进播放时透传）：歌曲封面为空/失效时播放页用它兜底显示。 */
    public String playlistCover = "";
    public long durationMs;
    public String source = "wy";
    /** 酷狗歌曲 hash（洛雪 musicInfo.hash），其它平台为空。 */
    public String hash = "";
    /** 咪咕 copyrightId（洛雪 musicInfo.copyrightId），其它平台为空。 */
    public String copyrightId = "";
    /** T4 模式（羊壳式订阅音频站点）：站点 key，source 为 "t4" 时有效。 */
    public String t4SiteKey = "";
    /** T4 模式：线路名（Flag），playerContent 解析时要用。 */
    public String t4Flag = "";
    /** T4 模式：集链接（Episode url），playerContent 解析时要用。 */
    public String t4EpisodeUrl = "";
    /** T4 全部线路（音质）显示名，与 t4FlagKeys/t4FlagUrls 一一对应，播放页切换音质用。 */
    public ArrayList<String> t4FlagNames = new ArrayList<>();
    public ArrayList<String> t4FlagKeys = new ArrayList<>();
    public ArrayList<String> t4FlagUrls = new ArrayList<>();
    /** playerContent 返回的多音质名（Url values 的 n，如标准/高品质/无损），解析后填充；-1 表示未选过，用上次偏好。 */
    public ArrayList<String> t4QualityNames = new ArrayList<>();
    public int t4QualityIndex = -1;
    /** 已下载到本地的文件绝对路径，非空时离线播放优先播本地文件。 */
    public String localPath = "";
    /** 统一音乐来源徽标短名（小酷/易听/酷听/网易云/QQ音乐…），混排与搜索结果展示用；旧数据为空。 */
    public String sourceLabel = "";
    /** 已知音质提示（如无损FLAC/高品质320K），未知为空，播放页/搜索徽标用；不保证解析后一致。 */
    public String qualityLabel = "";
    /** Apple 30 秒试听地址（source="apple" 时有效）；只是试听，绝不冒充全曲下载。 */
    public String previewUrl = "";
    /** Apple 商店页地址（trackViewUrl），仅试听卡的分享按钮用。 */
    public String appleTrackUrl = "";
    /** Apple explicit 标记（trackExplicitness/collectionExplicitness="explicit"）；成人屏蔽开启时聚合搜索丢弃。 */
    public boolean explicit;
    /**
     * 统一搜索合并出的多源候选（同一首歌在各 T4 站/洛雪平台的 MusicTrack，含自身）。
     * 播放解析按音质排序逐个容灾（MusicUnified.resolveSync）；候选自身的此字段为空防嵌套膨胀。
     * 旧 JSON 反序列化后可能为 null，读取处必须判空（用 {@link #candidates()}）。
     */
    public ArrayList<MusicTrack> unifiedCandidates = new ArrayList<>();

    /** 候选列表（判空版）：无候选时返回只含自身的列表语义由调用方处理，这里只保证非 null。 */
    public ArrayList<MusicTrack> candidates() {
        return unifiedCandidates == null ? new ArrayList<>() : unifiedCandidates;
    }

    /** 深拷贝（列表字段复制新表）；候选只浅拷引用表本身，候选对象共享只读使用。 */
    public MusicTrack copy() {
        MusicTrack track = new MusicTrack();
        track.id = id;
        track.name = name;
        track.singer = singer;
        track.album = album;
        track.albumId = albumId;
        track.cover = cover;
        track.playlistCover = playlistCover;
        track.durationMs = durationMs;
        track.source = source;
        track.hash = hash;
        track.copyrightId = copyrightId;
        track.t4SiteKey = t4SiteKey;
        track.t4Flag = t4Flag;
        track.t4EpisodeUrl = t4EpisodeUrl;
        track.t4FlagNames = t4FlagNames == null ? new ArrayList<>() : new ArrayList<>(t4FlagNames);
        track.t4FlagKeys = t4FlagKeys == null ? new ArrayList<>() : new ArrayList<>(t4FlagKeys);
        track.t4FlagUrls = t4FlagUrls == null ? new ArrayList<>() : new ArrayList<>(t4FlagUrls);
        track.t4QualityNames = t4QualityNames == null ? new ArrayList<>() : new ArrayList<>(t4QualityNames);
        track.t4QualityIndex = t4QualityIndex;
        track.localPath = localPath;
        track.sourceLabel = sourceLabel;
        track.qualityLabel = qualityLabel;
        track.previewUrl = previewUrl;
        track.appleTrackUrl = appleTrackUrl;
        track.explicit = explicit;
        track.unifiedCandidates = new ArrayList<>(candidates());
        return track;
    }

    /** 播放页封面源：优先歌曲封面，没有就用歌单封面，三种样式共用。 */
    public String effectiveCover() {
        if (cover != null && !cover.isEmpty()) return cover;
        return playlistCover == null ? "" : playlistCover;
    }

    public boolean isLocal() {
        return localPath != null && !localPath.isEmpty();
    }

    /** Apple 仅试听：无国内源候选、只有 30 秒 preview；下载必须置灰，不下试听冒充全曲。 */
    public boolean isPreviewOnly() {
        return "apple".equals(source) && previewUrl != null && !previewUrl.isEmpty()
                && candidates().isEmpty() && !isLocal();
    }

    public boolean isT4() {
        return "t4".equals(source) && t4SiteKey != null && !t4SiteKey.isEmpty()
                && t4EpisodeUrl != null && !t4EpisodeUrl.isEmpty();
    }

    public String subtitle() {
        String singerText = singer == null ? "" : singer;
        return album == null || album.isEmpty() ? singerText : singerText + " · " + album;
    }
}
