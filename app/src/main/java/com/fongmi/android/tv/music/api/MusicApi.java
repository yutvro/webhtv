package com.fongmi.android.tv.music.api;

import com.fongmi.android.tv.music.bean.MusicChart;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicLyric;
import com.fongmi.android.tv.music.bean.MusicTrack;

import java.io.IOException;
import java.util.List;

/** 音乐元数据接口；播放地址由洛雪音源单独解析。 */
public interface MusicApi {
    List<MusicTrack> search(String keyword) throws IOException;
    List<MusicPlaylist> playlists() throws IOException;
    List<MusicChart> charts() throws IOException;
    List<MusicTrack> playlistTracks(String playlistId) throws IOException;
    List<MusicLyric> lyrics(String songId) throws IOException;
}
