package com.fongmi.android.tv.player;

import android.text.TextUtils;
import android.util.Base64;

import com.fongmi.android.tv.App;
import com.github.catvod.crawler.SpiderDebug;

import java.io.File;
import java.io.FileOutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * data: URI 内嵌清单处理。
 *
 * <p>爱奇艺等线路经解析服务返回的不是 http 直链，而是
 * {@code data:application/vnd.apple.mpegurl;base64,....}（base64 内嵌 m3u8 清单，
 * OK影视就是拿这个播的）。ExoPlayer 的 DefaultMediaSourceFactory 靠 Uri/mimeType
 * 推断内容类型，data: Uri 推不出 HLS，会误判成 progressive 导致无音视频轨；
 * MPV/IJK 更是直接拿不到清单。所以统一在播放前解码落盘成缓存 .m3u8 文件，
 * 以 file:// + application/x-mpegURL 播放，请求头（含解析返回的 UA）原样保留，
 * 分片请求仍走带头的 http 数据源。</p>
 */
public final class DataManifest {

    private DataManifest() {
    }

    /** 是否 data: 内嵌 HLS 清单（mpegurl mime，或 base64 解码后以 #EXTM3U 开头）。 */
    public static boolean isDataHls(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("data:")) return false;
        int comma = url.indexOf(',');
        if (comma < 0) return false;
        String meta = lower.substring(5, comma);
        if (meta.contains("mpegurl") || meta.contains("x-mpegurl")) return true;
        // mime 写得不规范时兜底：解码看内容是不是清单。
        String text = decode(url);
        return text != null && text.trim().startsWith("#EXTM3U");
    }

    /** 是否 data: 内嵌媒体（HLS/DASH 清单），解析成功判定用，避免被当页面地址丢弃。 */
    public static boolean isDataMedia(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("data:")) return false;
        int comma = url.indexOf(',');
        if (comma < 0) return false;
        String meta = lower.substring(5, comma);
        if (meta.contains("mpegurl") || meta.contains("dash+xml") || meta.startsWith("video/") || meta.startsWith("audio/")) return true;
        return isDataHls(url);
    }

    /** 解码 data: URI 文本（base64 或 URL 编码），失败返回 null。 */
    public static String decode(String url) {
        if (TextUtils.isEmpty(url)) return null;
        int comma = url.indexOf(',');
        if (comma < 0) return null;
        String meta = url.substring(0, comma).toLowerCase(Locale.ROOT);
        String payload = url.substring(comma + 1).trim();
        try {
            if (meta.contains(";base64")) {
                return new String(Base64.decode(payload, Base64.DEFAULT), StandardCharsets.UTF_8);
            }
            return URLDecoder.decode(payload, StandardCharsets.UTF_8.name());
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 把 data: HLS 清单解码写到缓存文件，返回 file:// 地址；不是 data 清单或失败返回 null。
     * 文件名按内容 md5，同一清单复用；清单内分片为绝对 URL 时可直接播，
     * 相对分片在 file:// 下解析不到（解析服务给的清单一般是绝对地址）。
     */
    public static String materializeHls(String url) {
        if (!isDataHls(url)) return null;
        String text = decode(url);
        if (TextUtils.isEmpty(text) || !text.contains("#EXTM3U")) return null;
        try {
            File dir = new File(App.get().getCacheDir(), "data-hls");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File file = new File(dir, md5(text) + ".m3u8");
            if (!file.exists() || file.length() != text.getBytes(StandardCharsets.UTF_8).length) {
                File tmp = new File(dir, file.getName() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
                if (file.exists()) file.delete();
                if (!tmp.renameTo(file)) return null;
            }
            if (SpiderDebug.isEnabled()) SpiderDebug.log("player", "data mpegurl materialized bytes=%d file=%s", text.length(), file.getName());
            return file.toURI().toString();
        } catch (Throwable e) {
            SpiderDebug.log("player", "data mpegurl materialize failed: %s", e.getClass().getSimpleName());
            return null;
        }
    }

    private static String md5(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Throwable e) {
            return String.valueOf(text.hashCode());
        }
    }
}
