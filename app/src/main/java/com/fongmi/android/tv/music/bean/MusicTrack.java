package com.fongmi.android.tv.music.bean;

import java.io.Serializable;

public class MusicTrack implements Serializable {
    public String id = "";
    public String name = "";
    public String singer = "";
    public String album = "";
    public String albumId = "";
    public String cover = "";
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

    public boolean isT4() {
        return "t4".equals(source) && t4SiteKey != null && !t4SiteKey.isEmpty()
                && t4EpisodeUrl != null && !t4EpisodeUrl.isEmpty();
    }

    public String subtitle() {
        String singerText = singer == null ? "" : singer;
        return album == null || album.isEmpty() ? singerText : singerText + " · " + album;
    }
}
