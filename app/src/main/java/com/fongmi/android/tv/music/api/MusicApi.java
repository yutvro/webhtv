package com.fongmi.android.tv.music.api;

import com.fongmi.android.tv.music.bean.MusicAlbum;
import com.fongmi.android.tv.music.bean.MusicArtist;
import com.fongmi.android.tv.music.bean.MusicChart;
import com.fongmi.android.tv.music.bean.MusicLyric;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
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

    /** 歌手列表；没有可靠公开接口的平台保留默认抛错，界面显示中文提示。 */
    default List<MusicArtist> artists() throws IOException {
        throw new IOException("该平台暂不支持歌手");
    }

    /** 歌手热门歌曲。 */
    default List<MusicTrack> artistTracks(String artistId) throws IOException {
        throw new IOException("该平台暂不支持歌手");
    }

    /** 新碟列表；没有可靠公开接口的平台保留默认抛错，界面显示中文提示。 */
    default List<MusicAlbum> newAlbums() throws IOException {
        throw new IOException("该平台暂不支持新碟");
    }

    /** 专辑歌曲。 */
    default List<MusicTrack> albumTracks(String albumId) throws IOException {
        throw new IOException("该平台暂不支持新碟");
    }
}
