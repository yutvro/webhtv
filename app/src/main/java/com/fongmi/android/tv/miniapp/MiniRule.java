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
 * 海阔视界「小程序」规则。字段与海阔导出 JSON 对齐（蛇形/驼峰双兼容）：
 * title/author/version/type/group/icon/url/col_type/class_name/class_url/
 * sort_name/sort_url/area_name/area_url/year_name/year_url（均 &amp; 分隔）/
 * find_rule/searchFind/search_url/detail_find_rule/sdetail_find_rule/
 * detail_col_type/sdetail_col_type/preRule/ua/updateUrl。
 * find/search/detail 规则可为 js: 型或选择器分号型，由 MiniEngine 分发。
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
    public String group = "";
    public String icon = "";
    public String url = "";
    public String colType = "";
    public String className = "";
    public String classUrl = "";
    public String sortName = "";
    public String sortUrl = "";
    public String areaName = "";
    public String areaUrl = "";
    public String yearName = "";
    public String yearUrl = "";
    /** 筛选候选显示名（& 分隔，UI 反射字段）：与 sortName/areaName/yearName 同步，表单可编辑。 */
    public String sort = "";
    public String area = "";
    public String year = "";
    public String findRule = "";
    public String searchFind = "";
    public String searchUrl = "";
    public String detailFindRule = "";
    public String sdetailFindRule = "";
    public String detailColType = "";
    public String sdetailColType = "";
    public String preRule = "";
    public String ua = "";
    public String updateUrl = "";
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
        rule.title = text(object, "title", "name");
        rule.author = text(object, "author");
        rule.version = text(object, "version");
        rule.type = text(object, "type");
        rule.group = text(object, "group");
        rule.icon = text(object, "icon", "pic_url", "img");
        rule.url = text(object, "url", "homeUrl", "home_url");
        rule.colType = text(object, "col_type", "colType");
        rule.className = text(object, "class_name", "className");
        rule.classUrl = text(object, "class_url", "classUrl");
        rule.sortName = text(object, "sort_name", "sortName");
        rule.sortUrl = text(object, "sort_url", "sortUrl");
        rule.areaName = text(object, "area_name", "areaName");
        rule.areaUrl = text(object, "area_url", "areaUrl");
        rule.yearName = text(object, "year_name", "yearName");
        rule.yearUrl = text(object, "year_url", "yearUrl");
        rule.sort = !rule.sortName.isEmpty() ? rule.sortName : text(object, "sort");
        rule.area = !rule.areaName.isEmpty() ? rule.areaName : text(object, "area");
        rule.year = !rule.yearName.isEmpty() ? rule.yearName : text(object, "year");
        rule.findRule = text(object, "find_rule", "findRule");
        rule.searchFind = text(object, "searchFind", "search_find");
        rule.searchUrl = text(object, "search_url", "searchUrl");
        rule.detailFindRule = text(object, "detail_find_rule", "detailFindRule");
        rule.sdetailFindRule = text(object, "sdetail_find_rule", "sdetailFindRule");
        rule.detailColType = text(object, "detail_col_type", "detailColType");
        rule.sdetailColType = text(object, "sdetail_col_type", "sdetailColType");
        rule.preRule = text(object, "preRule", "pre_rule");
        rule.ua = text(object, "ua", "UA", "userAgent", "user_agent");
        rule.updateUrl = text(object, "updateUrl", "update_url");
        rule.source = TextUtils.isEmpty(source) ? SOURCE_LOCAL : source;
        rule.sourceUrl = sourceUrl == null ? "" : sourceUrl;
        rule.updatedAt = System.currentTimeMillis();
        if (TextUtils.isEmpty(rule.title)) return null;
        // 没有任何可执行规则的条目不是小程序规则（订阅里混入的其它条目直接跳过）。
        if (TextUtils.isEmpty(rule.findRule) && TextUtils.isEmpty(rule.searchFind)
                && TextUtils.isEmpty(rule.detailFindRule) && TextUtils.isEmpty(rule.sdetailFindRule)) return null;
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

    private static String text(JsonObject object, String... keys) {
        for (String key : keys) {
            JsonElement element = object.get(key);
            if (element == null || element.isJsonNull()) continue;
            try {
                String value = element.isJsonPrimitive() ? element.getAsString().trim() : element.toString();
                if (!value.isEmpty()) return value;
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    /** 分类列表：class_name 与 class_url 按 &amp; 一一对应，缺 class_url 时用分类名本身。 */
    public List<Category> categories() {
        return pairs(className, classUrl);
    }

    /** 排序筛选（sort_name/sort_url）。 */
    public List<Category> sorts() {
        return pairs(!TextUtils.isEmpty(sortName) ? sortName : sort, sortUrl);
    }

    /** 地区筛选（area_name/area_url）。 */
    public List<Category> areas() {
        return pairs(!TextUtils.isEmpty(areaName) ? areaName : area, areaUrl);
    }

    /** 年份筛选（year_name/year_url）。 */
    public List<Category> years() {
        return pairs(!TextUtils.isEmpty(yearName) ? yearName : year, yearUrl);
    }

    private static List<Category> pairs(String namesText, String valuesText) {
        List<Category> list = new ArrayList<>();
        if (TextUtils.isEmpty(namesText)) return list;
        String[] names = namesText.split("&", -1);
        String[] values = TextUtils.isEmpty(valuesText) ? new String[0] : valuesText.split("&", -1);
        for (int i = 0; i < names.length; i++) {
            String name = names[i].trim();
            if (name.isEmpty()) continue;
            String value = i < values.length ? values[i].trim() : name;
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
     * 成人判定（复用 AdultFilter，不另开后门）：标题/分组/作者/分类名/排序名走视频最严规则，
     * 规则地址走成人域名判定，🔞/18+ 标记额外拦截。样本规则标题带 🔞、分组为成人专区，
     * 屏蔽开启时必须整卡隐藏；分类名含成人词的规则同样整卡隐藏（宁可误杀，与全站一致）。
     */
    public boolean isAdult() {
        if (title.contains("🔞") || group.contains("🔞")) return true;
        if (AdultFilter.matches(title, group, author, className, sortName)) return true;
        return AdultFilter.isAdultUrl(url) || AdultFilter.isAdultUrl(searchUrl);
    }

    /** 屏蔽开启时是否应隐藏本规则。 */
    public boolean isHidden() {
        return AdultFilter.isEnabled() && isAdult();
    }

    public record Category(String name, String value) {
    }
}
