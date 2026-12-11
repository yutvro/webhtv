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

    public String subtitle() {
        return album == null || album.isEmpty() ? singer : singer + " · " + album;
    }
}
