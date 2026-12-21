package com.fongmi.android.tv.miniapp;

import android.text.TextUtils;

import com.fongmi.android.tv.setting.AdultFilter;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 海阔视界「小程序」规则（第一版只跑 js: + fetch + setResult 型）。
 * 字段与海阔导出 JSON 对齐：title/author/version/type/url/col_type/
 * class_name/class_url（&amp; 分隔）/find_rule/searchFind/search_url/
 * detail_find_rule/group/ua。
 */
public class MiniRule {

    public static final String SOURCE_LOCAL = "local";
    public static final String SOURCE_PASTE = "paste";
    public static final String SOURCE_SUBSCRIPTION = "subscription";

    /** 本地唯一 id：订阅规则按订阅链接+标题，本地/粘贴按标题+作者，重复导入覆盖更新。 */
    public String id = "";
    public String title = "";
    public String author = "";
    public String version = "";
    public String type = "";
    public String url = "";
    public String colType = "";
    public String className = "";
    public String classUrl = "";
    public String findRule = "";
    public String searchFind = "";
    public String searchUrl = "";
    public String detailFindRule = "";
    public String group = "";
    public String ua = "";
    /** 导入来源：local / paste / subscription。 */
    public String source = SOURCE_LOCAL;
    /** 订阅链接（source=subscription 时有效），打开小程序页/手动更新时按此拉取。 */
    public String sourceUrl = "";
    public long updatedAt;

    public MiniRule() {
    }

    public static MiniRule fromJson(JsonObject object, String source, String sourceUrl) {
        if (object == null) return null;
        MiniRule rule = new MiniRule();
        rule.title = text(object, "title");
        rule.author = text(object, "author");
        rule.version = text(object, "version");
        rule.type = text(object, "type");
        rule.url = text(object, "url");
        rule.colType = text(object, "col_type");
        rule.className = text(object, "class_name");
        rule.classUrl = text(object, "class_url");
        rule.findRule = text(object, "find_rule");
        rule.searchFind = text(object, "searchFind");
        rule.searchUrl = text(object, "search_url");
        rule.detailFindRule = text(object, "detail_find_rule");
        if (TextUtils.isEmpty(rule.detailFindRule)) rule.detailFindRule = text(object, "sdetail_find_rule");
        rule.group = text(object, "group");
        rule.ua = text(object, "ua");
        rule.source = TextUtils.isEmpty(source) ? SOURCE_LOCAL : source;
        rule.sourceUrl = sourceUrl == null ? "" : sourceUrl;
        rule.updatedAt = System.currentTimeMillis();
        if (TextUtils.isEmpty(rule.title)) return null;
        // 没有任何可执行规则的条目不是小程序规则（订阅里混入的其它条目直接跳过）。
        if (TextUtils.isEmpty(rule.findRule) && TextUtils.isEmpty(rule.searchFind)
                && TextUtils.isEmpty(rule.detailFindRule)) return null;
        rule.id = makeId(rule);
        return rule;
    }

    private static String makeId(MiniRule rule) {
        String base = SOURCE_SUBSCRIPTION.equals(rule.source)
                ? rule.sourceUrl + "|" + rule.title
                : rule.title + "|" + rule.author;
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(base.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder("mini_");
            for (byte value : digest) builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return builder.toString();
        } catch (Exception e) {
            return "mini_" + Math.abs(base.hashCode());
        }
    }

    private static String text(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) return "";
        try {
            return element.isJsonPrimitive() ? element.getAsString().trim() : element.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 分类列表：class_name 与 class_url 按 &amp; 一一对应，缺 class_url 时用分类名本身。 */
    public List<Category> categories() {
        List<Category> list = new ArrayList<>();
        if (TextUtils.isEmpty(className)) return list;
        String[] names = className.split("&", -1);
        String[] urls = TextUtils.isEmpty(classUrl) ? new String[0] : classUrl.split("&", -1);
        for (int i = 0; i < names.length; i++) {
            String name = names[i].trim();
            if (name.isEmpty()) continue;
            String value = i < urls.length ? urls[i].trim() : name;
            list.add(new Category(name, value));
        }
        return list;
    }

    public String displayMeta() {
        List<String> parts = new ArrayList<>();
        if (!TextUtils.isEmpty(author)) parts.add(author);
        if (!TextUtils.isEmpty(version)) parts.add("v" + version);
        if (!TextUtils.isEmpty(group)) parts.add(group);
        if (SOURCE_SUBSCRIPTION.equals(source)) parts.add("订阅");
        else if (SOURCE_PASTE.equals(source)) parts.add("粘贴导入");
        else parts.add("本地导入");
        return TextUtils.join(" · ", parts);
    }

    /**
     * 成人判定（复用 AdultFilter，不另开后门）：标题/分组/作者/分类名走视频最严规则，
     * 规则地址走成人域名判定，🔞/18+ 标记额外拦截。样本规则标题带 🔞、分组为成人专区，
     * 屏蔽开启时必须整卡隐藏；分类名含成人词的规则同样整卡隐藏（宁可误杀，与全站一致）。
     */
    public boolean isAdult() {
        if (title.contains("🔞") || group.contains("🔞")) return true;
        if (AdultFilter.matches(title, group, author, className)) return true;
        return AdultFilter.isAdultUrl(url) || AdultFilter.isAdultUrl(searchUrl);
    }

    /** 屏蔽开启时是否应隐藏本规则。 */
    public boolean isHidden() {
        return AdultFilter.isEnabled() && isAdult();
    }

    public record Category(String name, String value) {
    }
}
