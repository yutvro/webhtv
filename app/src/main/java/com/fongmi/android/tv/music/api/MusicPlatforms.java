package com.fongmi.android.tv.music.api;

import com.github.catvod.utils.Prefers;

import java.util.Arrays;
import java.util.List;

/**
 * 音乐平台注册表：网易云 / QQ音乐 / 酷我 / 酷狗 / 咪咕。
 * UI 层通过 all() 展示平台列表、currentApi() 取当前平台客户端；
 * 当前平台持久化在 Prefers（key "music_platform"，默认网易云）。
 */
public final class MusicPlatforms {

    private static final String KEY_PLATFORM = "music_platform";
    private static final String DEFAULT_ID = "wy";

    private static final List<Platform> PLATFORMS = Arrays.asList(
            new Platform("wy", "网易云"),
            new Platform("tx", "QQ音乐"),
            new Platform("kw", "酷我"),
            new Platform("kg", "酷狗"),
            new Platform("mg", "咪咕")
    );

    private MusicPlatforms() {
    }

    public static final class Platform {
        public final String id;
        public final String name;

        public Platform(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    public static List<Platform> all() {
        return PLATFORMS;
    }

    /** 按 id 取客户端，未知 id 回退网易云。 */
    public static MusicApi api(String id) {
        if (id == null) return new NeteaseApi();
        switch (id) {
            case "tx":
                return new QQApi();
            case "kw":
                return new KuwoApi();
            case "kg":
                return new KugouApi();
            case "mg":
                return new MiguApi();
            case "wy":
            default:
                return new NeteaseApi();
        }
    }

    public static String currentId() {
        String id = Prefers.getString(KEY_PLATFORM, DEFAULT_ID);
        return isKnown(id) ? id : DEFAULT_ID;
    }

    public static void setCurrentId(String id) {
        Prefers.put(KEY_PLATFORM, isKnown(id) ? id : DEFAULT_ID);
    }

    public static MusicApi currentApi() {
        return api(currentId());
    }

    public static String nameOf(String id) {
        for (Platform platform : PLATFORMS) if (platform.id.equals(id)) return platform.name;
        return "网易云";
    }

    private static boolean isKnown(String id) {
        if (id == null) return false;
        for (Platform platform : PLATFORMS) if (platform.id.equals(id)) return true;
        return false;
    }
}
