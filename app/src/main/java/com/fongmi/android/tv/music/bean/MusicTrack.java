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

    /** 播放页封面源：优先歌曲封面，没有就用歌单封面，三种样式共用。 */
    public String effectiveCover() {
        if (cover != null && !cover.isEmpty()) return cover;
        return playlistCover == null ? "" : playlistCover;
    }

    public boolean isLocal() {
        return localPath != null && !localPath.isEmpty();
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
