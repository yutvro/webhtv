package com.fongmi.android.tv.miniapp;

import android.text.TextUtils;

import com.fongmi.android.tv.setting.AdultFilter;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Locale;

/**
 * setResult(items) / 选择器规则的一条结果：{title, img/pic_url, desc, url, col_type, extra}。
 * url 形态：详情页 http 地址 / lazy:// 懒解析令牌（$().lazyRule 产物）/
 * 直链媒体（可带 #isVideo=true# 嗅探标记或 video:// 前缀，解析时剥离并置 {@link #video}）/
 * toast:// 提示 / hiker://empty 占位。
 */
public class MiniItem {

    public String title = "";
    public String img = "";
    public String desc = "";
    public String url = "";
    public String colType = "";
    /** 规则 extra 对象的原始 JSON（headers 等透传给播放/UI 层用）。 */
    public String extra = "";
    /** url 带 #isVideo# 标记或 video:// 前缀：嗅探/直链播放，不再走详情规则。 */
    public boolean video;

    public MiniItem() {
    }

    public static MiniItem fromJson(JsonObject object) {
        if (object == null) return null;
        MiniItem item = new MiniItem();
        item.title = clean(text(object, "title", "name"));
        item.img = text(object, "img", "pic_url", "pic", "picUrl", "cover");
        item.desc = clean(text(object, "desc", "description", "remark", "remarks"));
        item.url = text(object, "url", "link", "href");
        item.colType = text(object, "col_type", "colType");
        JsonElement extra = object.get("extra");
        if (extra != null && !extra.isJsonNull()) item.extra = extra.toString();
        item.normalizeUrl();
        if (TextUtils.isEmpty(item.title) && TextUtils.isEmpty(item.url)) return null;
        return item;
    }

    /** 剥离嗅探标记：video:// 前缀、#isVideo=true# 后缀（可带其它 # 参数）。 */
    public void normalizeUrl() {
        if (url == null) {
            url = "";
            return;
        }
        url = url.trim();
        if (url.toLowerCase(Locale.ROOT).startsWith("video://")) {
            video = true;
            url = url.substring("video://".length());
        }
        int mark = url.indexOf("#isVideo");
        if (mark >= 0) {
            video = true;
            url = url.substring(0, mark);
        }
    }

    private static String text(JsonObject object, String... keys) {
        for (String key : keys) {
            JsonElement element = object.get(key);
            if (element == null || element.isJsonNull() || !element.isJsonPrimitive()) continue;
            String value = element.getAsString().trim();
            if (!value.isEmpty()) return value;
        }
        return "";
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

    private String type() {
        return colType == null ? "" : colType.toLowerCase(Locale.ROOT).trim();
    }

    /**
     * col_type 布局列数（海阔常用样式映射，供 UI 层排版）：
     * movie_1/pic_1/card_pic_1/text_1/icon_1=1，*_2=2，*_3=3，*_4=4，text_5=5；
     * movie_1_vertical_pic_blur 等带后缀的按前缀数字；rich_text/line/input/search=1。
     */
    public int columns() {
        String type = type();
        for (String prefix : new String[]{"movie_", "pic_", "card_pic_", "text_center_",
                "text_", "icon_round_", "icon_small_", "icon_", "avatar_"}) {
            if (type.startsWith(prefix)) {
                String rest = type.substring(prefix.length());
                if (!rest.isEmpty() && Character.isDigit(rest.charAt(0))) {
                    return Math.max(1, Math.min(6, rest.charAt(0) - '0'));
                }
            }
        }
        if (type.equals("flex_button") || type.equals("scroll_button")) return 0; // 流式按钮，不定列
        return 1;
    }

    /** 竖版封面（movie_2_vertical_pic 等）。 */
    public boolean isVerticalPic() {
        return type().contains("vertical_pic");
    }

    /** 卡片样式（card_pic_*）。 */
    public boolean isCard() {
        return type().startsWith("card_");
    }

    /** 图标/头像按钮类（icon_ 前缀/avatar/scroll_button/flex_button）。 */
    public boolean isButton() {
        String type = type();
        return type.startsWith("icon_") || type.startsWith("avatar")
                || type.equals("scroll_button") || type.equals("flex_button");
    }

    /** 输入框/搜索框占位（UI 未接时按纯文本展示）。 */
    public boolean isInput() {
        String type = type();
        return type.equals("input") || type.equals("search");
    }

    /** 分隔线/空白占位。 */
    public boolean isLine() {
        String type = type();
        return type.startsWith("line") || type.equals("blank_block") || type.equals("big_blank_block");
    }

    /** 纯文本条目（分组标题/简介/线路名/分隔线/输入框）：只展示，不可点。 */
    public boolean isText() {
        String type = type();
        return type.startsWith("text_") || type.startsWith("text_center_") || type.equals("rich_text")
                || isLine() || isInput()
                || url.isEmpty() || url.startsWith("hiker://empty");
    }

    /** 选集按钮类条目（详情页 text_2~text_5 且带可播 url）。 */
    public boolean isEpisode() {
        String type = type();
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

    /** 直链媒体：可直接进播放器，不再走详情规则（#isVideo# 标记亦算）。 */
    public boolean isMedia() {
        if (video && isHttp()) return true;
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
