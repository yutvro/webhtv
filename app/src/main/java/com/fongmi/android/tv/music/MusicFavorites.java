package com.fongmi.android.tv.music;

import android.text.TextUtils;

import com.fongmi.android.tv.music.bean.MusicTrack;
import com.github.catvod.utils.Prefers;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/** 收藏歌曲存取：JSON 存在 Prefers，按 source+id 判重。 */
public final class MusicFavorites {

    private static final String KEY = "music_favorites";
    private static final Type LIST_TYPE = new TypeToken<List<MusicTrack>>() {
    }.getType();

    private MusicFavorites() {
    }

    /**
     * 收藏列表（展示用）：成人屏蔽开启时 explicit 条目整条不展示
     * （标题不上屏、点不进播放页），但存储原样保留，关屏蔽后恢复；
     * 内部读写走 rawAll()，收藏/取消收藏不会把被隐藏条目顺手删掉。
     */
    public static synchronized List<MusicTrack> all() {
        List<MusicTrack> list = rawAll();
        list.removeIf(MusicUnified::isAdultBlockedStoredTrack);
        return list;
    }

    /** 存储原样读取（只清旧版无可播源 Apple 条目，与既有口径一致）。 */
    private static synchronized List<MusicTrack> rawAll() {
        String json = Prefers.getString(KEY, "");
        if (TextUtils.isEmpty(json)) return new ArrayList<>();
        try {
            List<MusicTrack> list = new Gson().fromJson(json, LIST_TYPE);
            if (list == null) return new ArrayList<>();
            // 旧版存下的无可播源 Apple 条目不展示（存储不主动清，
            // 下次收藏写入时随过滤后的列表一并清除）。
            list.removeIf(track -> track == null || track.isAppleOnly());
            return list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static synchronized boolean isFavorite(MusicTrack track) {
        if (track == null) return false;
        for (MusicTrack item : rawAll()) if (same(item, track)) return true;
        return false;
    }

    /** 切换收藏状态，返回切换后是否已收藏。 */
    public static synchronized boolean toggle(MusicTrack track) {
        if (track == null || track.isAppleOnly()) return false;
        List<MusicTrack> list = rawAll();
        for (int i = 0; i < list.size(); i++) {
            if (same(list.get(i), track)) {
                list.remove(i);
                save(list);
                return false;
            }
        }
        // 成人屏蔽开启时 explicit 歌不新增收藏（已收藏的上面可正常取消，
        // 隐藏条目不因一次切换被删）；关屏蔽后照常可收藏。
        if (MusicUnified.isAdultBlockedStoredTrack(track)) return false;
        list.add(0, track);
        save(list);
        return true;
    }

    private static boolean same(MusicTrack a, MusicTrack b) {
        return a != null && b != null
                && TextUtils.equals(a.source, b.source)
                && TextUtils.equals(a.id, b.id);
    }

    private static void save(List<MusicTrack> list) {
        Prefers.put(KEY, new Gson().toJson(list));
    }
}
