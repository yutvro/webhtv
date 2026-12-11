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

    public String subtitle() {
        return album == null || album.isEmpty() ? singer : singer + " · " + album;
    }
}
