package com.fongmi.android.tv.music;

import android.text.TextUtils;

import com.fongmi.android.tv.music.bean.MusicTrack;
import com.github.catvod.utils.Prefers;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/** 最近播放记录：JSON 存在 Prefers，按 source+id 去重，最新在前，上限 100 首。 */
public final class MusicRecent {

    private static final String KEY = "music_recent";
    private static final int MAX = 100;
    private static final Type LIST_TYPE = new TypeToken<List<MusicTrack>>() {
    }.getType();

    private MusicRecent() {
    }

    public static synchronized void record(MusicTrack track) {
        if (track == null || TextUtils.isEmpty(track.id) || track.isAppleOnly()) return;
        // 成人屏蔽开启时 explicit 歌不记最近（旧队列切到也不进列表）；
        // 已有记录原样保留、关屏蔽后恢复，不因记录新歌被顺手清掉。
        if (MusicUnified.isAdultBlockedStoredTrack(track)) return;
        List<MusicTrack> list = rawAll();
        for (int i = 0; i < list.size(); i++) {
            if (same(list.get(i), track)) {
                list.remove(i);
                break;
            }
        }
        list.add(0, track);
        while (list.size() > MAX) list.remove(list.size() - 1);
        Prefers.put(KEY, new Gson().toJson(list));
    }

    /**
     * 最近列表（展示用）：成人屏蔽开启时 explicit 条目整条不展示，
     * 存储原样保留，关屏蔽后恢复；内部读写走 rawAll()。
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
            // 下次记录写入时随过滤后的列表一并清除）。
            list.removeIf(track -> track == null || track.isAppleOnly());
            return list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static synchronized void clear() {
        Prefers.put(KEY, "");
    }

    private static boolean same(MusicTrack a, MusicTrack b) {
        return a != null && b != null
                && TextUtils.equals(a.source, b.source)
                && TextUtils.equals(a.id, b.id);
    }
}
