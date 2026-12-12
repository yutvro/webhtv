package com.fongmi.android.tv.download;

import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * 下载可行性判断（纯逻辑）。
 *
 * <p>只能在拿到解析后的最终直链之后调用（PlayerManager.onParseSuccess 之后），
 * 不要拿未解析的 episodeUrl 来判断——解析型源的 episodeUrl 本来就不是直链。</p>
 * <p>支持 MP4 等 progressive 直链、HLS m3u8 和 DASH mpd（哔哩等音视频分离的源走 DASH，
 * Media3 的 DashDownloader 下清单 + 分片，离线播放按同一清单地址命中缓存）：</p>
 * <ul>
 *   <li>直播、DRM、非 http(s) 协议（thunder://、tvbus://、push:// 等）→ 不支持；</li>
 *   <li>加密 HLS（EXT-X-KEY）→ Media3 下载器会尝试下载密钥，成败取决于密钥地址是否可达，失败时状态置 FAILED。</li>
 * </ul>
 */
public final class DownloadEligibility {

    public enum Result {
        SUPPORTED,
        EMPTY_URL,
        LIVE,
        DRM,
        UNSUPPORTED_SCHEME,
        UNSUPPORTED_FORMAT
    }

    private DownloadEligibility() {
    }

    public static Result check(@Nullable String url, @Nullable String format, boolean hasDrm, boolean isLive) {
        if (isLive) return Result.LIVE;
        if (hasDrm) return Result.DRM;
        if (TextUtils.isEmpty(url)) return Result.EMPTY_URL;
        String lower = url.toLowerCase();
        // data: 内嵌 m3u8 清单（爱奇艺解析返回）可下载：引擎解码清单后下分片。
        if (isDataHls(url)) return Result.SUPPORTED;
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return Result.UNSUPPORTED_SCHEME;
        if (isDash(url, format)) return Result.SUPPORTED;
        if (lower.contains(".m3u8")) return Result.SUPPORTED;
        String formatLower = format == null ? "" : format.toLowerCase();
        if (formatLower.contains("m3u8") || formatLower.contains("hls")) return Result.SUPPORTED;
        if (lower.contains(".mp4") || lower.contains(".mkv") || lower.contains(".mov") || lower.contains(".flv") || lower.contains(".ts") || lower.contains(".webm")) return Result.SUPPORTED;
        if (formatLower.contains("mp4") || formatLower.contains("matroska")) return Result.SUPPORTED;
        return Result.UNSUPPORTED_FORMAT;
    }

    /** data: 内嵌 HLS 清单（data:application/vnd.apple.mpegurl;base64,...）。 */
    public static boolean isDataHls(@Nullable String url) {
        if (url == null) return false;
        String lower = url.toLowerCase();
        if (!lower.startsWith("data:")) return false;
        int comma = lower.indexOf(',');
        if (comma < 0) return false;
        String meta = lower.substring(5, comma);
        return meta.contains("mpegurl");
    }

    public static boolean isHls(@Nullable String url, @Nullable String format) {
        if (isDataHls(url)) return true;
        if (url != null && url.toLowerCase().contains(".m3u8")) return true;
        if (format == null) return false;
        String lower = format.toLowerCase();
        // format 可能是爬虫的 format 字段，也可能是探测到的 mime（如 application/vnd.apple.mpegurl）。
        return lower.contains("m3u8") || lower.contains("hls") || lower.contains("mpegurl");
    }

    /**
     * 是否 DASH（与播放侧 Source.isDash 同口径）。哔哩等源的清单是本地代理地址
     * （如 http://127.0.0.1:9978/proxy/mpd/...），不一定以 .mpd 结尾，所以 /mpd、
     * type=mpd、format=mpd 都算；format 可能是爬虫字段（dash），也可能是探测到的
     * mime（application/dash+xml）。data: 内嵌清单不算可下载（非 http，check 已拦）。
     */
    public static boolean isDash(@Nullable String url, @Nullable String format) {
        if (format != null) {
            String lower = format.toLowerCase();
            if (lower.equals("dash") || lower.equals("mpd") || lower.contains("dash+xml")) return true;
        }
        if (url == null) return false;
        String lower = url.toLowerCase();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        return lower.contains(".mpd") || lower.contains("/mpd") || lower.contains("type=mpd") || lower.contains("format=mpd");
    }

    /**
     * 探测结果：一次 HEAD / Range 嗅探能判定出的下载可行性。
     * <p>conclusive 为 false 表示头和首字节都没给出明确信号（例如 application/octet-stream
     * 且无 Content-Disposition、读不到首字节）——此时 allowed 仍为 true（放行，让 Media3
     * 去试，下不了会干净地进入 FAILED），调用方据此决定要不要再发一次 Range 嗅探。</p>
     */
    public static final class Probed {

        public final boolean allowed;
        public final boolean conclusive;
        @Nullable
        public final String mimeType;

        public Probed(boolean allowed, boolean conclusive, @Nullable String mimeType) {
            this.allowed = allowed;
            this.conclusive = conclusive;
            this.mimeType = mimeType;
        }

        public static Probed allow(@Nullable String mimeType) {
            return new Probed(true, true, mimeType);
        }

        public static Probed reject() {
            return new Probed(false, true, null);
        }

        public static Probed inconclusive() {
            return new Probed(true, false, null);
        }
    }

    private static final String[] MEDIA_EXTENSIONS = {".mp4", ".m3u8", ".mpd", ".mkv", ".mov", ".flv", ".ts", ".webm"};

    /**
     * 按探测到的响应头和首字节判定是否可下载（纯函数）。
     * <ul>
     *   <li>明确接受：Content-Type 为 video/*、mpegurl 或 dash+xml；Content-Disposition 的文件名带媒体扩展名；
     *   首字节为 #EXTM3U（HLS）、MPD 清单（DASH）、偏移 4 处为 ftyp（MP4）、EBML 头（MKV/WebM）；</li>
     *   <li>明确拒绝：Content-Type 为 text/html、application/json，
     *   或首字节像 HTML / JSON（说明该 URL 是网页或报错页）；</li>
     *   <li>其余情况放行（{@link Probed#inconclusive()}），Media3 下不了时会进入 FAILED。</li>
     * </ul>
     */
    public static Probed checkProbed(@Nullable String contentType, @Nullable String dispositionFilename, @Nullable byte[] firstBytes) {
        String type = normalizeContentType(contentType);
        if (isRejectedContentType(type)) return Probed.reject();
        if (type.startsWith("video/")) return Probed.allow(type);
        if (type.equals("application/vnd.apple.mpegurl") || type.equals("application/x-mpegurl")) return Probed.allow("application/vnd.apple.mpegurl");
        if (type.equals("application/dash+xml")) return Probed.allow("application/dash+xml");
        String mime = mimeFromFilename(dispositionFilename);
        if (mime != null) return Probed.allow(mime);
        if (firstBytes != null && firstBytes.length > 0) {
            if (looksLikeHtmlOrJson(firstBytes)) return Probed.reject();
            if (startsWith(firstBytes, "#EXTM3U")) return Probed.allow("application/vnd.apple.mpegurl");
            if (looksLikeMpd(firstBytes)) return Probed.allow("application/dash+xml");
            if (firstBytes.length >= 8 && startsWith(firstBytes, 4, "ftyp")) return Probed.allow("video/mp4");
            if (firstBytes.length >= 4 && firstBytes[0] == (byte) 0x1a && firstBytes[1] == (byte) 0x45 && firstBytes[2] == (byte) 0xdf && firstBytes[3] == (byte) 0xa3) {
                // EBML：MKV 或 WebM，mime 不做区分，交给 Media3 嗅探。
                return Probed.allow(null);
            }
        }
        return Probed.inconclusive();
    }

    /** 去掉 Content-Type 里的 ;charset 等参数并转小写。 */
    @NonNull
    private static String normalizeContentType(@Nullable String contentType) {
        if (TextUtils.isEmpty(contentType)) return "";
        int index = contentType.indexOf(';');
        return (index >= 0 ? contentType.substring(0, index) : contentType).trim().toLowerCase();
    }

    private static boolean isRejectedContentType(String type) {
        return type.equals("text/html") || type.equals("application/json");
    }

    /** 文件名带媒体扩展名时返回对应的 mime，否则 null。 */
    @Nullable
    private static String mimeFromFilename(@Nullable String filename) {
        if (TextUtils.isEmpty(filename)) return null;
        String lower = filename.toLowerCase();
        for (String ext : MEDIA_EXTENSIONS) {
            if (lower.endsWith(ext)) return mimeFromExtension(ext);
        }
        return null;
    }

    @Nullable
    private static String mimeFromExtension(String extension) {
        switch (extension) {
            case ".mp4":
                return "video/mp4";
            case ".m3u8":
                return "application/vnd.apple.mpegurl";
            case ".mpd":
                return "application/dash+xml";
            case ".mkv":
                return "video/x-matroska";
            case ".mov":
                return "video/quicktime";
            case ".flv":
                return "video/x-flv";
            case ".ts":
                return "video/mp2t";
            case ".webm":
                return "video/webm";
            default:
                return null;
        }
    }

    private static boolean startsWith(byte[] bytes, String text) {
        return startsWith(bytes, 0, text);
    }

    private static boolean startsWith(byte[] bytes, int offset, String text) {
        if (bytes.length < offset + text.length()) return false;
        for (int i = 0; i < text.length(); i++) {
            if (bytes[offset + i] != (byte) text.charAt(i)) return false;
        }
        return true;
    }

    /** 首字节是否像 DASH 清单（&lt;?xml … &lt;MPD 或直接 &lt;MPD，1KB 内应出现 MPD 根元素）。 */
    private static boolean looksLikeMpd(byte[] bytes) {
        String head = new String(bytes, 0, bytes.length, java.nio.charset.StandardCharsets.US_ASCII);
        return head.contains("<MPD") || head.contains(":MPD");
    }

    /** 首字节是否像 HTML（<html / <!doctype / <head）或 JSON（{ / [）。 */
    private static boolean looksLikeHtmlOrJson(byte[] bytes) {
        int i = 0;
        while (i < bytes.length && (bytes[i] == ' ' || bytes[i] == '\t' || bytes[i] == '\r' || bytes[i] == '\n')) i++;
        if (i >= bytes.length) return false;
        byte first = bytes[i];
        if (first == '{' || first == '[') return true;
        if (first != '<') return false;
        String head = new String(bytes, i, Math.min(16, bytes.length - i), java.nio.charset.StandardCharsets.US_ASCII).toLowerCase();
        return head.startsWith("<html") || head.startsWith("<!doctype") || head.startsWith("<head");
    }

    @NonNull
    public static String reasonKey(Result result) {
        switch (result) {
            case LIVE:
                return "live";
            case DRM:
                return "drm";
            case EMPTY_URL:
                return "empty";
            case UNSUPPORTED_SCHEME:
                return "scheme";
            case UNSUPPORTED_FORMAT:
            default:
                return "format";
        }
    }
}
