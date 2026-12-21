package com.fongmi.android.tv.miniapp;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Prefers;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 小程序规则的本地存储与导入：本地文件 / 粘贴 JSON / 订阅链接。
 * 规则（含订阅链接）存 Prefers，重启保留；订阅在打开小程序页（过期时）
 * 与手动「更新订阅」时重新拉取，拉取失败保留旧规则。云口令第一版不做。
 */
public final class MiniStore {

    private static final String KEY_RULES = "mini_app_rules";
    private static final String KEY_SUB_REFRESHED_AT = "mini_app_sub_refreshed_at";
    /** 订阅自动刷新间隔：打开小程序页时距上次刷新超过此时长才拉取。 */
    public static final long SUB_REFRESH_INTERVAL_MS = 60 * 60 * 1000L;

    private MiniStore() {
    }

    public static synchronized List<MiniRule> all() {
        String json = Prefers.getString(KEY_RULES, "");
        if (TextUtils.isEmpty(json)) return new ArrayList<>();
        try {
            Type type = new TypeToken<List<MiniRule>>() {
            }.getType();
            List<MiniRule> list = App.gson().fromJson(json, type);
            List<MiniRule> result = new ArrayList<>();
            if (list != null) for (MiniRule rule : list) if (rule != null && !TextUtils.isEmpty(rule.title)) result.add(rule);
            return result;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** 当前屏蔽设置下可见的规则（成人规则在屏蔽开启时整卡隐藏）。 */
    public static List<MiniRule> visible() {
        List<MiniRule> result = new ArrayList<>();
        for (MiniRule rule : all()) if (!rule.isHidden()) result.add(rule);
        return result;
    }

    public static MiniRule find(String id) {
        if (TextUtils.isEmpty(id)) return null;
        for (MiniRule rule : all()) if (id.equals(rule.id)) return rule;
        return null;
    }

    private static synchronized void save(List<MiniRule> rules) {
        Prefers.put(KEY_RULES, App.gson().toJson(rules));
    }

    /**
     * 解析导入文本：单个规则对象、规则数组，或 {rules:[...]} / {data:[...]} 包裹。
     * 返回解析出的规则（未入库）；解析不出任何规则时抛 IOException 给明确提示。
     */
    public static List<MiniRule> parse(String text, String source, String sourceUrl) throws IOException {
        if (TextUtils.isEmpty(text)) throw new IOException("内容为空");
        String trimmed = text.trim();
        // 海阔分享口令/云口令不是 JSON，第一版明确提示不做，避免误报导入失败原因。
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            throw new IOException("不是规则 JSON（云口令第一版暂不支持，请粘贴 JSON 或用订阅链接）");
        }
        JsonElement root;
        try {
            root = JsonParser.parseString(trimmed);
        } catch (Exception e) {
            throw new IOException("JSON 解析失败，请确认粘贴的是完整规则");
        }
        List<MiniRule> rules = new ArrayList<>();
        collect(root, source, sourceUrl, rules);
        if (rules.isEmpty()) throw new IOException("没有找到小程序规则（需要 title 和 find_rule 等字段）");
        return rules;
    }

    private static void collect(JsonElement element, String source, String sourceUrl, List<MiniRule> out) {
        if (element == null || element.isJsonNull()) return;
        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) collect(child, source, sourceUrl, out);
            return;
        }
        if (!element.isJsonObject()) return;
        JsonObject object = element.getAsJsonObject();
        MiniRule rule = MiniRule.fromJson(object, source, sourceUrl);
        if (rule != null) {
            out.add(rule);
            return;
        }
        for (String key : new String[]{"rules", "data", "list", "items"}) {
            JsonElement child = object.get(key);
            if (child != null && (child.isJsonArray() || child.isJsonObject())) collect(child, source, sourceUrl, out);
        }
    }

    /** 入库（同 id 覆盖更新），返回实际导入条数。 */
    public static synchronized int importRules(List<MiniRule> incoming) {
        if (incoming == null || incoming.isEmpty()) return 0;
        Map<String, MiniRule> map = new LinkedHashMap<>();
        for (MiniRule rule : all()) map.put(rule.id, rule);
        for (MiniRule rule : incoming) map.put(rule.id, rule);
        save(new ArrayList<>(map.values()));
        return incoming.size();
    }

    public static synchronized void delete(String id) {
        List<MiniRule> list = all();
        list.removeIf(rule -> rule.id != null && rule.id.equals(id));
        save(list);
    }

    public static boolean hasSubscription() {
        for (MiniRule rule : all()) if (MiniRule.SOURCE_SUBSCRIPTION.equals(rule.source)) return true;
        return false;
    }

    public static boolean subscriptionStale() {
        if (!hasSubscription()) return false;
        long last = 0;
        try {
            last = Long.parseLong(Prefers.getString(KEY_SUB_REFRESHED_AT, "0"));
        } catch (Exception ignored) {
        }
        return System.currentTimeMillis() - last > SUB_REFRESH_INTERVAL_MS;
    }

    /**
     * 刷新全部订阅：逐个订阅链接拉取，成功则以新规则替换该链接的旧规则，
     * 失败保留旧规则。返回成功刷新的订阅个数；须在后台线程调用。
     */
    public static synchronized int refreshSubscriptions() {
        List<String> urls = new ArrayList<>();
        for (MiniRule rule : all()) {
            if (MiniRule.SOURCE_SUBSCRIPTION.equals(rule.source) && !TextUtils.isEmpty(rule.sourceUrl)
                    && !urls.contains(rule.sourceUrl)) urls.add(rule.sourceUrl);
        }
        int refreshed = 0;
        for (String url : urls) {
            try {
                String text = OkHttp.string(url, 15000);
                List<MiniRule> incoming = parse(text, MiniRule.SOURCE_SUBSCRIPTION, url);
                List<MiniRule> list = all();
                list.removeIf(rule -> MiniRule.SOURCE_SUBSCRIPTION.equals(rule.source) && url.equals(rule.sourceUrl));
                Map<String, MiniRule> map = new LinkedHashMap<>();
                for (MiniRule rule : list) map.put(rule.id, rule);
                for (MiniRule rule : incoming) map.put(rule.id, rule);
                save(new ArrayList<>(map.values()));
                refreshed++;
            } catch (Exception ignored) {
                // 单个订阅拉取/解析失败保留旧规则，不影响其它订阅。
            }
        }
        if (refreshed > 0) Prefers.put(KEY_SUB_REFRESHED_AT, String.valueOf(System.currentTimeMillis()));
        return refreshed;
    }

    /** 按订阅链接首次导入：拉取并入库，返回条数；须在后台线程调用。 */
    public static int importSubscription(String url) throws IOException {
        String text = OkHttp.string(url, 15000);
        if (TextUtils.isEmpty(text)) throw new IOException("订阅链接没有返回内容");
        return importRules(parse(text, MiniRule.SOURCE_SUBSCRIPTION, url));
    }
}
