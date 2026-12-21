package com.fongmi.android.tv.miniapp;

import android.text.TextUtils;

import com.fongmi.android.tv.setting.AdultFilter;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Locale;

/**
 * setResult(items) 的一条结果：{title, img/pic_url, desc, url, col_type}。
 * url 形态：详情页 http 地址 / lazy:// 懒解析令牌（$().lazyRule 产物）/
 * 直链媒体 / toast:// 提示 / hiker://empty 占位。
 */
public class MiniItem {

    public String title = "";
    public String img = "";
    public String desc = "";
    public String url = "";
    public String colType = "";

    public MiniItem() {
    }

    public static MiniItem fromJson(JsonObject object) {
        if (object == null) return null;
        MiniItem item = new MiniItem();
        item.title = clean(text(object, "title"));
        item.img = text(object, "img");
        if (TextUtils.isEmpty(item.img)) item.img = text(object, "pic_url");
        if (TextUtils.isEmpty(item.img)) item.img = text(object, "pic");
        item.desc = clean(text(object, "desc"));
        item.url = text(object, "url");
        item.colType = text(object, "col_type");
        if (TextUtils.isEmpty(item.title) && TextUtils.isEmpty(item.url)) return null;
        return item;
    }

    private static String text(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) return "";
        try {
            return element.isJsonPrimitive() ? element.getAsString().trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** 标题/简介里常带 HTML 标签与实体，展示前剥掉。 */
    private static String clean(String value) {
        if (value == null) return "";
        return value.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("<[^>]+>", "")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .trim();
    }

    /** 纯文本条目（分组标题/简介/线路名）：只展示，不可点。 */
    public boolean isText() {
        String type = colType.toLowerCase(Locale.ROOT);
        return type.startsWith("text_") || type.equals("rich_text") || type.startsWith("line")
                || url.isEmpty() || url.startsWith("hiker://empty");
    }

    /** 选集按钮类条目（详情页 text_2~text_5 且带可播 url）。 */
    public boolean isEpisode() {
        String type = colType.toLowerCase(Locale.ROOT);
        return (isLazy() || isMedia()) && (type.startsWith("text_") || type.isEmpty());
    }

    public boolean isLazy() {
        return url.startsWith(MiniEngine.LAZY_PREFIX);
    }

    public boolean isToast() {
        return url.startsWith("toast://");
    }

    public String toastText() {
        return isToast() ? url.substring("toast://".length()) : "";
    }

    /** 直链媒体：可直接进播放器，不再走详情规则。 */
    public boolean isMedia() {
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        String path = lower;
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        return path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".mkv")
                || path.endsWith(".flv") || path.endsWith(".ts") || path.endsWith(".mpd")
                || lower.contains(".m3u8") || lower.contains(".mp4");
    }

    public boolean isHttp() {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    /**
     * 内容成人判定（复用 AdultFilter）：标题走最严规则，简介按 remarks 规则
     * （单字泛词豁免，避免主演名误杀），封面/地址只查成人域名。
     */
    public boolean isAdult() {
        if (title.contains("🔞")) return true;
        if (AdultFilter.matches(title)) return true;
        if (AdultFilter.matchesRemarks(desc)) return true;
        return AdultFilter.isAdultUrl(img) || (isHttp() && AdultFilter.isAdultUrl(url));
    }

    public boolean isHidden() {
        return AdultFilter.isEnabled() && isAdult();
    }
}
