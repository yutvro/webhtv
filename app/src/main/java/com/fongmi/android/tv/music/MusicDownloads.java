package com.fongmi.android.tv.music;

import android.text.TextUtils;

import com.fongmi.android.tv.music.bean.MusicTrack;
import com.github.catvod.utils.Path;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 已下载音乐记录：文件在 Path.tv()/music/，元数据（歌名/歌手/封面/来源）
 * 存在同目录 downloads.json。旧版本下载的无记录文件靠扫描目录补列
 * （文件名「歌手 - 歌名.扩展名」解析）。列表项的 localPath 指向本地文件，
 * MusicService 见 localPath 优先离线播放。
 */
public final class MusicDownloads {

    private static final String RECORD_NAME = "downloads.json";
    private static final String[] AUDIO_EXTS = {"mp3", "flac", "m4a", "aac", "ogg", "wav", "opus"};
    private static final Type LIST_TYPE = new TypeToken<List<MusicTrack>>() {
    }.getType();

    private MusicDownloads() {
    }

    public static File dir() {
        File dir = new File(Path.tv(), "music");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /** 下载完成（或已存在）时写入记录，按文件路径判重，最新在前。 */
    public static synchronized void record(MusicTrack track, File file) {
        if (track == null || file == null) return;
        MusicTrack item = copy(track);
        item.localPath = file.getAbsolutePath();
        List<MusicTrack> list = readRecords();
        list.removeIf(old -> TextUtils.equals(old.localPath, item.localPath));
        list.add(0, item);
        writeRecords(list);
    }

    /**
     * 全部已下载（展示用）：记录在前（文件还在的），无记录的旧文件扫描补列。
     * 成人屏蔽开启时 explicit 条目整条不展示（标题/封面都不上屏、点不开），
     * 但文件与 downloads.json 记录原样保留，关屏蔽后恢复可见可播；
     * 入口封面/已下载判定同走本列表，explicit 封面不会借入口露出。
     */
    public static synchronized List<MusicTrack> all() {
        List<MusicTrack> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (MusicTrack item : readRecords()) {
            if (item == null || TextUtils.isEmpty(item.localPath)) continue;
            File file = new File(item.localPath);
            if (!file.exists() || file.length() <= 0) continue;
            if (TextUtils.isEmpty(item.id)) item.id = "local:" + item.localPath;
            if (TextUtils.isEmpty(item.source)) item.source = "local";
            seen.add(file.getAbsolutePath());
            if (!MusicUnified.isAdultBlockedStoredTrack(item)) result.add(item);
        }
        File[] files = dir().listFiles();
        if (files != null) {
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
            for (File file : files) {
                if (!file.isFile() || file.length() <= 0 || seen.contains(file.getAbsolutePath())) continue;
                if (!isAudio(file.getName())) continue;
                MusicTrack scanned = fromFile(file);
                if (!MusicUnified.isAdultBlockedStoredTrack(scanned)) result.add(scanned);
            }
        }
        return result;
    }

    /** 删除一条已下载：删文件并删记录，返回是否删掉文件。 */
    public static synchronized boolean remove(MusicTrack track) {
        if (track == null || TextUtils.isEmpty(track.localPath)) return false;
        File file = new File(track.localPath);
        boolean deleted = !file.exists() || file.delete();
        List<MusicTrack> list = readRecords();
        if (list.removeIf(old -> TextUtils.equals(old.localPath, track.localPath))) writeRecords(list);
        return deleted;
    }

    public static long sizeOf(MusicTrack track) {
        if (track == null || TextUtils.isEmpty(track.localPath)) return 0;
        File file = new File(track.localPath);
        return file.exists() ? file.length() : 0;
    }

    public static String formatSize(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(java.util.Locale.US, "%.0f KB", kb);
        return String.format(java.util.Locale.US, "%.1f MB", kb / 1024.0);
    }

    private static MusicTrack fromFile(File file) {
        MusicTrack track = new MusicTrack();
        String base = file.getName();
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        int sep = base.indexOf(" - ");
        if (sep > 0) {
            track.singer = base.substring(0, sep).trim();
            track.name = base.substring(sep + 3).trim();
        } else {
            track.name = base;
        }
        if (TextUtils.isEmpty(track.name)) track.name = base;
        track.id = "local:" + file.getAbsolutePath();
        track.source = "local";
        track.localPath = file.getAbsolutePath();
        return track;
    }

    private static boolean isAudio(String name) {
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        for (String ext : AUDIO_EXTS) if (lower.endsWith("." + ext)) return true;
        return false;
    }

    private static MusicTrack copy(MusicTrack track) {
        MusicTrack item = new MusicTrack();
        item.id = track.id;
        item.name = track.name;
        item.singer = track.singer;
        item.album = track.album;
        item.albumId = track.albumId;
        item.cover = track.cover;
        item.playlistCover = track.playlistCover;
        item.durationMs = track.durationMs;
        item.source = track.source;
        item.hash = track.hash;
        item.copyrightId = track.copyrightId;
        item.t4SiteKey = track.t4SiteKey;
        item.t4Flag = track.t4Flag;
        item.t4EpisodeUrl = track.t4EpisodeUrl;
        item.t4QualityIndex = track.t4QualityIndex;
        if (track.t4QualityNames != null) item.t4QualityNames = new java.util.ArrayList<>(track.t4QualityNames);
        if (track.t4FlagNames != null) item.t4FlagNames = new java.util.ArrayList<>(track.t4FlagNames);
        if (track.t4FlagKeys != null) item.t4FlagKeys = new java.util.ArrayList<>(track.t4FlagKeys);
        if (track.t4FlagUrls != null) item.t4FlagUrls = new java.util.ArrayList<>(track.t4FlagUrls);
        item.sourceLabel = track.sourceLabel;
        item.qualityLabel = track.qualityLabel;
        // explicit 标记必须随记录保存：只靠歌名/专辑标记会漏掉 Apple 字段
        // 标 explicit、歌名干净的版本，屏蔽开启后已下载列表仍会露出。
        item.explicit = track.explicit;
        return item;
    }

    private static List<MusicTrack> readRecords() {
        File file = new File(dir(), RECORD_NAME);
        if (!file.exists() || file.length() <= 0) return new ArrayList<>();
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[(int) Math.min(file.length(), 4 * 1024 * 1024)];
            int read = 0;
            while (read < bytes.length) {
                int n = input.read(bytes, read, bytes.length - read);
                if (n < 0) break;
                read += n;
            }
            List<MusicTrack> list = new Gson().fromJson(new String(bytes, 0, read, StandardCharsets.UTF_8), LIST_TYPE);
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private static void writeRecords(List<MusicTrack> list) {
        File file = new File(dir(), RECORD_NAME);
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(new Gson().toJson(list).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }
}
