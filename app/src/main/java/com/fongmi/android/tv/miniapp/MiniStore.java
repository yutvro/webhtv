package com.fongmi.android.tv.miniapp;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 小程序规则的本地存储与管理：规则本体、订阅、分组、收藏、搜索历史、
 * 扩展字段（updateUrl 等）、云口令来源、历史账本。
 *
 * <p>全部存 Prefers（坏文件自动备份到 files/miniapp/），重启保留。
 * 导入形态：本地文件 / 粘贴 JSON / 明文口令 / base64 / 订阅链接走本类，
 * zip/hkzip / 链接 / 云口令走 {@link MiniImportExport} 与 {@link MiniCloud}，
 * 入库统一经 {@link #importRules}（同 id 覆盖）。成人过滤不绕过：
 * {@link #visible()} 仍按 MiniRule.isHidden() 整卡隐藏，自定义分组存
 * 旁路表不改规则原 group，避免改名洗掉成人分组标记。
 */
public final class MiniStore {

    private static final String KEY_RULES = "mini_app_rules";
    private static final String KEY_SUB_REFRESHED_AT = "mini_app_sub_refreshed_at";
    private static final String KEY_SUBSCRIPTIONS = "mini_app_subscriptions";
    private static final String KEY_GROUPS = "mini_app_groups";
    private static final String KEY_GROUP_OF = "mini_app_group_of";
    private static final String KEY_FAVORITES = "mini_app_favorites";
    private static final String KEY_SEARCH_HISTORY = "mini_app_search_history";
    private static final String KEY_RECENT = "mini_app_recent";
    private static final String KEY_EXTRAS = "mini_app_extras";
    private static final String KEY_CLOUD_SOURCES = "mini_app_cloud_sources";
    private static final String KEY_LEDGER = "mini_app_ledger";
    /** 订阅自动刷新间隔：打开小程序页时距上次刷新超过此时长才拉取。 */
    public static final long SUB_REFRESH_INTERVAL_MS = 60 * 60 * 1000L;
    private static final int MAX_SEARCH_HISTORY = 50;
    private static final int MAX_RECENT = 30;
    private static final int MAX_LEDGER = 200;
    private static final String[] KNOWN_KEYS = {
            "title", "author", "version", "type", "url", "col_type", "class_name",
            "class_url", "find_rule", "searchFind", "search_url", "detail_find_rule",
            "sdetail_find_rule", "group", "ua"};

    /** parse() 暂存的扩展字段，importRules 入库时落盘（未入库不污染存储）。 */
    private static final Map<String, JsonObject> PENDING_EXTRAS = new HashMap<>();
    /** 订阅刷新进行中标记：刷新联网不持类锁，靠它防并发重复刷新。 */
    private static final AtomicBoolean REFRESHING_SUBSCRIPTIONS = new AtomicBoolean(false);

    private MiniStore() {
    }

    /** 一条订阅记录（订阅管理页用）。 */
    public static class Subscription {
        public String url = "";
        public String name = "";
        public long addedAt;
        public long lastCheckedAt;
        public long lastSuccessAt;
        public String lastError = "";
        public int ruleCount;
        public boolean autoCheck = true;

        public Subscription() {
        }
    }

    /** 历史账本一条（导入/刷新/删除/导出/分享/更新/坏文件备份）。 */
    public static class LedgerEntry {
        public long time;
        public String action = "";
        public String detail = "";

        public LedgerEntry() {
        }
    }

    /** 检查更新结果；hasUpdate 为 false 时 message 说明原因（已最新/无更新源等）。 */
    public static class UpdateResult {
        public String ruleId = "";
        public String title = "";
        public String installedVersion = "";
        public String latestVersion = "";
        public boolean hasUpdate;
        public String message = "";
        public transient MiniRule incoming;
        transient String incomingParsedId = "";
    }

    // ---------- 规则本体 ----------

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
            backupCorrupt(json);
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
     * 解析导入文本：单个规则对象、规则数组、{rules|data|list|items} 包裹，
     * 以及明文口令与 base64 规则（离线可解）。云口令需联网，
     * 请走 MiniImportExport.importAny。返回规则（未入库）。
     */
    public static List<MiniRule> parse(String text, String source, String sourceUrl) throws IOException {
        if (TextUtils.isEmpty(text)) throw new IOException("内容为空");
        String trimmed = text.trim();
        MiniCloud.Detected detected = MiniCloud.detect(trimmed);
        if (detected.kind == MiniCloud.Kind.PLAIN_RULE) {
            return parse(MiniCloud.decodePlain(detected.token), source, sourceUrl);
        }
        if (detected.kind == MiniCloud.Kind.CLOUD_TOKEN) {
            throw new IOException("这是云口令，请用云口令导入（需联网拉取）");
        }
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            String decoded = MiniCloud.tryBase64(trimmed);
            if (MiniCloud.looksLikeRuleJson(decoded)) return parse(decoded, source, sourceUrl);
            throw new IOException("不是规则 JSON（支持粘贴 JSON / 明文口令 / 云口令 / 订阅链接）");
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
            JsonObject extras = extrasOf(object);
            synchronized (PENDING_EXTRAS) {
                if (extras.size() > 0) PENDING_EXTRAS.put(rule.id, extras);
                else PENDING_EXTRAS.remove(rule.id);
            }
            return;
        }
        for (String key : new String[]{"rules", "data", "list", "items"}) {
            JsonElement child = object.get(key);
            if (child != null && (child.isJsonArray() || child.isJsonObject())) collect(child, source, sourceUrl, out);
        }
    }

    private static JsonObject extrasOf(JsonObject object) {
        JsonObject extras = new JsonObject();
        Set<String> known = new HashSet<>();
        for (String key : KNOWN_KEYS) known.add(key);
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            if (!known.contains(entry.getKey())) extras.add(entry.getKey(), entry.getValue());
        }
        return extras;
    }

    /** 入库（同 id 覆盖更新），返回实际导入条数。 */
    public static synchronized int importRules(List<MiniRule> incoming) {
        if (incoming == null || incoming.isEmpty()) return 0;
        Map<String, MiniRule> map = new LinkedHashMap<>();
        for (MiniRule rule : all()) map.put(rule.id, rule);
        for (MiniRule rule : incoming) map.put(rule.id, rule);
        save(new ArrayList<>(map.values()));
        Map<String, JsonObject> extras = extrasMap();
        synchronized (PENDING_EXTRAS) {
            for (MiniRule rule : incoming) {
                JsonObject pending = PENDING_EXTRAS.remove(rule.id);
                if (pending != null) extras.put(rule.id, pending);
            }
        }
        saveExtras(extras);
        recordLedger("import", incoming.size() + "条");
        return incoming.size();
    }

    public static synchronized void delete(String id) {
        deleteBatch(singleton(id));
    }

    /** 批量删除，返回实际删除条数；连带清分组/收藏/最近/扩展字段/云来源。 */
    public static synchronized int deleteBatch(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        Set<String> targets = new HashSet<>(ids);
        List<MiniRule> list = all();
        int before = list.size();
        list.removeIf(rule -> targets.contains(rule.id));
        int removed = before - list.size();
        if (removed == 0) return 0;
        save(list);
        Map<String, String> groupOf = stringMap(KEY_GROUP_OF);
        groupOf.keySet().removeAll(targets);
        saveStringMap(KEY_GROUP_OF, groupOf);
        List<String> favorites = stringList(KEY_FAVORITES);
        favorites.removeAll(targets);
        saveStringList(KEY_FAVORITES, favorites);
        List<String> recent = stringList(KEY_RECENT);
        recent.removeAll(targets);
        saveStringList(KEY_RECENT, recent);
        Map<String, JsonObject> extras = extrasMap();
        extras.keySet().removeAll(targets);
        saveExtras(extras);
        Map<String, String> cloud = stringMap(KEY_CLOUD_SOURCES);
        cloud.keySet().removeAll(targets);
        saveStringMap(KEY_CLOUD_SOURCES, cloud);
        recordLedger("delete", removed + "条");
        return removed;
    }

    /** 删除某分组下全部规则（按 groupOf 口径），返回删除条数。 */
    public static synchronized int deleteByGroup(String group) {
        List<String> ids = new ArrayList<>();
        for (MiniRule rule : all()) if (group != null && group.equals(groupOf(rule))) ids.add(rule.id);
        return deleteBatch(ids);
    }

    /** 清空全部规则（订阅记录保留），返回删除条数。 */
    public static synchronized int clearAll() {
        List<String> ids = new ArrayList<>();
        for (MiniRule rule : all()) ids.add(rule.id);
        return deleteBatch(ids);
    }

    private static List<String> singleton(String value) {
        List<String> list = new ArrayList<>();
        if (!TextUtils.isEmpty(value)) list.add(value);
        return list;
    }

    /**
     * 编辑规则保存：按 id 原地替换（改标题不换 id，收藏/分组不丢），
     * 校验标题与至少一条可执行规则。规则不存在时按新增入库。
     */
    public static synchronized boolean saveEdited(MiniRule edited) {
        return saveEdited(edited, null);
    }

    public static synchronized boolean saveEdited(MiniRule edited, JsonObject extras) {
        if (edited == null || TextUtils.isEmpty(edited.title)) return false;
        if (TextUtils.isEmpty(edited.findRule) && TextUtils.isEmpty(edited.searchFind)
                && TextUtils.isEmpty(edited.detailFindRule)
                && TextUtils.isEmpty(edited.sdetailFindRule)) return false;
        if (TextUtils.isEmpty(edited.id)) {
            MiniRule probe = MiniRule.fromJson(MiniImportExport.ruleToJson(edited), edited.source, edited.sourceUrl);
            if (probe == null) return false;
            edited.id = probe.id;
        }
        edited.updatedAt = System.currentTimeMillis();
        List<MiniRule> list = all();
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (edited.id.equals(list.get(i).id)) {
                list.set(i, edited);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(edited);
        save(list);
        if (extras != null) {
            Map<String, JsonObject> map = extrasMap();
            if (extras.size() > 0) map.put(edited.id, extras);
            else map.remove(edited.id);
            saveExtras(map);
        }
        recordLedger("edit", edited.title);
        return true;
    }

    // ---------- 扩展字段 / 云来源 ----------

    public static JsonObject extrasOf(String ruleId) {
        JsonObject extras = extrasMap().get(ruleId);
        return extras == null ? null : extras.deepCopy();
    }

    /** 规则的更新地址（扩展字段 updateUrl/update_url），无则空串。 */
    public static String updateUrlOf(String ruleId) {
        JsonObject extras = extrasMap().get(ruleId);
        if (extras == null) return "";
        for (String key : new String[]{"updateUrl", "update_url", "updateurl"}) {
            JsonElement element = extras.get(key);
            if (element != null && element.isJsonPrimitive()) {
                String value = element.getAsString().trim();
                if (!value.isEmpty()) return value;
            }
        }
        return "";
    }

    public static synchronized void setUpdateUrl(String ruleId, String url) {
        Map<String, JsonObject> map = extrasMap();
        JsonObject extras = map.get(ruleId);
        if (extras == null) extras = new JsonObject();
        if (TextUtils.isEmpty(url)) extras.remove("updateUrl");
        else extras.addProperty("updateUrl", url.trim());
        if (extras.size() > 0) map.put(ruleId, extras);
        else map.remove(ruleId);
        saveExtras(map);
    }

    /** 云口令导入后把口令记到对应规则上，供检查更新回源。 */
    public static synchronized void recordCloudSource(String token) {
        Map<String, String> cloud = stringMap(KEY_CLOUD_SOURCES);
        for (MiniRule rule : all()) {
            if (MiniImportExport.SOURCE_CLOUD.equals(rule.source) && token.equals(rule.sourceUrl)) {
                cloud.put(rule.id, token);
            }
        }
        saveStringMap(KEY_CLOUD_SOURCES, cloud);
    }

    public static String cloudSourceOf(String ruleId) {
        String token = stringMap(KEY_CLOUD_SOURCES).get(ruleId);
        return token == null ? "" : token;
    }

    private static Map<String, JsonObject> extrasMap() {
        String json = Prefers.getString(KEY_EXTRAS, "");
        if (TextUtils.isEmpty(json)) return new LinkedHashMap<>();
        try {
            Type type = new TypeToken<Map<String, JsonObject>>() {
            }.getType();
            Map<String, JsonObject> map = App.gson().fromJson(json, type);
            return map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
        } catch (Exception e) {
            backupCorrupt(json);
            return new LinkedHashMap<>();
        }
    }

    private static void saveExtras(Map<String, JsonObject> map) {
        Prefers.put(KEY_EXTRAS, App.gson().toJson(map));
    }

    // ---------- 分组 ----------

    /** 规则的展示分组：自定义分组优先，否则规则自带 group。 */
    public static String groupOf(MiniRule rule) {
        if (rule == null) return "";
        String custom = stringMap(KEY_GROUP_OF).get(rule.id);
        return TextUtils.isEmpty(custom) ? nullToEmpty(rule.group) : custom;
    }

    /** 全部分组名：自定义分组 + 规则自带分组（去重保序）。 */
    public static List<String> groups() {
        List<String> result = new ArrayList<>(stringList(KEY_GROUPS));
        for (MiniRule rule : all()) {
            String group = groupOf(rule);
            if (!TextUtils.isEmpty(group) && !result.contains(group)) result.add(group);
        }
        return result;
    }

    public static synchronized boolean addGroup(String name) {
        if (TextUtils.isEmpty(name)) return false;
        List<String> groups = stringList(KEY_GROUPS);
        String trimmed = name.trim();
        if (groups.contains(trimmed)) return false;
        groups.add(trimmed);
        saveStringList(KEY_GROUPS, groups);
        return true;
    }

    /** 删除自定义分组：组内规则回到自带分组，不删规则。 */
    public static synchronized void removeGroup(String name) {
        List<String> groups = stringList(KEY_GROUPS);
        groups.remove(name);
        saveStringList(KEY_GROUPS, groups);
        Map<String, String> groupOf = stringMap(KEY_GROUP_OF);
        if (name != null) groupOf.values().removeIf(name::equals);
        saveStringMap(KEY_GROUP_OF, groupOf);
    }

    public static synchronized void renameGroup(String oldName, String newName) {
        if (TextUtils.isEmpty(oldName) || TextUtils.isEmpty(newName)) return;
        List<String> groups = stringList(KEY_GROUPS);
        int index = groups.indexOf(oldName);
        if (index >= 0) groups.set(index, newName.trim());
        else if (!groups.contains(newName.trim())) groups.add(newName.trim());
        saveStringList(KEY_GROUPS, groups);
        Map<String, String> groupOf = stringMap(KEY_GROUP_OF);
        for (Map.Entry<String, String> entry : groupOf.entrySet()) {
            if (oldName.equals(entry.getValue())) entry.setValue(newName.trim());
        }
        saveStringMap(KEY_GROUP_OF, groupOf);
    }

    /** 把规则放入自定义分组（group 为空则移出，回到自带分组）。 */
    public static synchronized void setRuleGroup(String ruleId, String group) {
        Map<String, String> groupOf = stringMap(KEY_GROUP_OF);
        if (TextUtils.isEmpty(group)) groupOf.remove(ruleId);
        else {
            groupOf.put(ruleId, group.trim());
            addGroup(group.trim());
        }
        saveStringMap(KEY_GROUP_OF, groupOf);
    }

    public static List<MiniRule> rulesInGroup(String group) {
        List<MiniRule> result = new ArrayList<>();
        for (MiniRule rule : visible()) if (group != null && group.equals(groupOf(rule))) result.add(rule);
        return result;
    }

    public static List<MiniRule> ungrouped() {
        List<MiniRule> result = new ArrayList<>();
        for (MiniRule rule : visible()) if (TextUtils.isEmpty(groupOf(rule))) result.add(rule);
        return result;
    }

    // ---------- 收藏 / 最近 / 搜索历史 ----------

    public static boolean isFavorite(String ruleId) {
        return stringList(KEY_FAVORITES).contains(ruleId);
    }

    /** 切换收藏，返回切换后是否已收藏。 */
    public static synchronized boolean toggleFavorite(String ruleId) {
        List<String> favorites = stringList(KEY_FAVORITES);
        boolean now;
        if (favorites.contains(ruleId)) {
            favorites.remove(ruleId);
            now = false;
        } else {
            favorites.add(0, ruleId);
            now = true;
        }
        saveStringList(KEY_FAVORITES, favorites);
        return now;
    }

    public static List<MiniRule> favorites() {
        List<MiniRule> result = new ArrayList<>();
        for (String id : stringList(KEY_FAVORITES)) {
            MiniRule rule = find(id);
            if (rule != null && !rule.isHidden()) result.add(rule);
        }
        return result;
    }

    public static synchronized void recordRuleOpened(String ruleId) {
        if (TextUtils.isEmpty(ruleId)) return;
        List<String> recent = stringList(KEY_RECENT);
        recent.remove(ruleId);
        recent.add(0, ruleId);
        while (recent.size() > MAX_RECENT) recent.remove(recent.size() - 1);
        saveStringList(KEY_RECENT, recent);
    }

    public static List<MiniRule> recentRules() {
        List<MiniRule> result = new ArrayList<>();
        for (String id : stringList(KEY_RECENT)) {
            MiniRule rule = find(id);
            if (rule != null && !rule.isHidden()) result.add(rule);
        }
        return result;
    }

    public static synchronized void addSearchHistory(String keyword) {
        if (TextUtils.isEmpty(keyword)) return;
        List<String> history = stringList(KEY_SEARCH_HISTORY);
        history.remove(keyword.trim());
        history.add(0, keyword.trim());
        while (history.size() > MAX_SEARCH_HISTORY) history.remove(history.size() - 1);
        saveStringList(KEY_SEARCH_HISTORY, history);
    }

    public static List<String> searchHistory() {
        return stringList(KEY_SEARCH_HISTORY);
    }

    public static synchronized void removeSearchHistory(String keyword) {
        List<String> history = stringList(KEY_SEARCH_HISTORY);
        history.remove(keyword);
        saveStringList(KEY_SEARCH_HISTORY, history);
    }

    public static synchronized void clearSearchHistory() {
        saveStringList(KEY_SEARCH_HISTORY, new ArrayList<>());
    }

    // ---------- 订阅管理 ----------

    public static synchronized List<Subscription> subscriptions() {
        String json = Prefers.getString(KEY_SUBSCRIPTIONS, "");
        if (TextUtils.isEmpty(json)) return new ArrayList<>();
        try {
            Type type = new TypeToken<List<Subscription>>() {
            }.getType();
            List<Subscription> list = App.gson().fromJson(json, type);
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            backupCorrupt(json);
            return new ArrayList<>();
        }
    }

    private static synchronized void saveSubscriptions(List<Subscription> list) {
        Prefers.put(KEY_SUBSCRIPTIONS, App.gson().toJson(list));
    }

    static String normalizeUrl(String url) {
        String normalized = url == null ? "" : url.trim();
        while (normalized.endsWith("/") && normalized.length() > "https://".length()) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /** 登记订阅（防重：同链接只留一条），返回是否新增。 */
    public static synchronized boolean addSubscription(String url, String name) {
        String normalized = normalizeUrl(url);
        if (TextUtils.isEmpty(normalized)) return false;
        List<Subscription> list = subscriptions();
        for (Subscription sub : list) if (normalized.equals(normalizeUrl(sub.url))) return false;
        Subscription sub = new Subscription();
        sub.url = normalized;
        sub.name = name == null ? "" : name.trim();
        sub.addedAt = System.currentTimeMillis();
        list.add(sub);
        saveSubscriptions(list);
        recordLedger("subscription-add", normalized);
        return true;
    }

    /** 移除订阅；deleteRules 为 true 时连带删除该订阅导入的规则。 */
    public static synchronized void removeSubscription(String url, boolean deleteRules) {
        String normalized = normalizeUrl(url);
        List<Subscription> list = subscriptions();
        list.removeIf(sub -> normalized.equals(normalizeUrl(sub.url)));
        saveSubscriptions(list);
        if (deleteRules) {
            List<String> ids = new ArrayList<>();
            for (MiniRule rule : all()) {
                if (MiniRule.SOURCE_SUBSCRIPTION.equals(rule.source)
                        && normalized.equals(normalizeUrl(rule.sourceUrl))) ids.add(rule.id);
            }
            deleteBatch(ids);
        }
        recordLedger("subscription-remove", normalized);
    }

    public static synchronized void setSubscriptionAutoCheck(String url, boolean autoCheck) {
        String normalized = normalizeUrl(url);
        List<Subscription> list = subscriptions();
        for (Subscription sub : list) if (normalized.equals(normalizeUrl(sub.url))) sub.autoCheck = autoCheck;
        saveSubscriptions(list);
    }

    public static boolean hasSubscription() {
        if (!subscriptions().isEmpty()) return true;
        for (MiniRule rule : all()) if (MiniRule.SOURCE_SUBSCRIPTION.equals(rule.source)) return true;
        return false;
    }

    /** 是否有到期需自动检查的订阅（开启自动检查且距上次检查超间隔）。 */
    public static boolean subscriptionStale() {
        long now = System.currentTimeMillis();
        for (Subscription sub : subscriptions()) {
            if (sub.autoCheck && now - sub.lastCheckedAt > SUB_REFRESH_INTERVAL_MS) return true;
        }
        if (!subscriptions().isEmpty()) return false;
        // 旧数据无订阅登记时沿用全局刷新时间判断。
        if (!hasSubscription()) return false;
        long last = 0;
        try {
            last = Long.parseLong(Prefers.getString(KEY_SUB_REFRESHED_AT, "0"));
        } catch (Exception ignored) {
        }
        return now - last > SUB_REFRESH_INTERVAL_MS;
    }

    /** 按订阅链接首次导入：登记订阅 + 拉取入库，返回条数；须在后台线程调用。 */
    public static int importSubscription(String url) throws IOException {
        String normalized = normalizeUrl(url);
        addSubscription(normalized, "");
        String text = OkHttp.string(normalized, 15000);
        if (TextUtils.isEmpty(text)) {
            updateSubscriptionStats(normalized, false, 0, "订阅链接没有返回内容");
            throw new IOException("订阅链接没有返回内容");
        }
        try {
            int count = importRules(parse(text, MiniRule.SOURCE_SUBSCRIPTION, normalized));
            updateSubscriptionStats(normalized, true, count, "");
            return count;
        } catch (IOException e) {
            updateSubscriptionStats(normalized, false, 0, e.getMessage());
            throw e;
        }
    }

    /**
     * 刷新全部订阅：逐个拉取，成功以新规则替换该链接旧规则，失败保留旧规则。
     * 返回成功个数；须在后台线程调用。
     */
    public static int refreshSubscriptions() {
        return refreshSubscriptions(false);
    }

    /** 只刷新到期且开启自动检查的订阅（打开小程序页时调用）。 */
    public static int refreshDueSubscriptions() {
        return refreshSubscriptions(true);
    }

    /**
     * 刷新订阅：联网拉取与解析在锁外（后台线程）进行，只在合并入库时短暂持类锁。
     * 旧版整段 synchronized 持锁联网，主线程打开小程序页读规则会被堵到 ANR。
     */
    private static int refreshSubscriptions(boolean dueOnly) {
        if (!REFRESHING_SUBSCRIPTIONS.compareAndSet(false, true)) return 0;
        try {
            return refreshSubscriptionsInner(dueOnly);
        } finally {
            REFRESHING_SUBSCRIPTIONS.set(false);
        }
    }

    private static int refreshSubscriptionsInner(boolean dueOnly) {
        long now = System.currentTimeMillis();
        Map<String, Boolean> targets = new LinkedHashMap<>();
        for (Subscription sub : subscriptions()) {
            if (dueOnly && (!sub.autoCheck || now - sub.lastCheckedAt <= SUB_REFRESH_INTERVAL_MS)) continue;
            targets.put(normalizeUrl(sub.url), Boolean.TRUE);
        }
        if (!dueOnly) {
            // 登记表之外的旧订阅规则也一并刷新，不丢数据。
            for (MiniRule rule : all()) {
                if (MiniRule.SOURCE_SUBSCRIPTION.equals(rule.source) && !TextUtils.isEmpty(rule.sourceUrl)) {
                    targets.put(normalizeUrl(rule.sourceUrl), Boolean.TRUE);
                }
            }
        }
        int refreshed = 0;
        for (String url : targets.keySet()) {
            try {
                String text = OkHttp.string(url, 15000);
                if (TextUtils.isEmpty(text)) throw new IOException("订阅链接没有返回内容");
                List<MiniRule> incoming = parse(text, MiniRule.SOURCE_SUBSCRIPTION, url);
                // 合并入库短暂持锁，防止与主线程导入/删除交错丢数据；联网已在锁外完成。
                synchronized (MiniStore.class) {
                    List<MiniRule> list = all();
                    list.removeIf(rule -> MiniRule.SOURCE_SUBSCRIPTION.equals(rule.source)
                            && url.equals(normalizeUrl(rule.sourceUrl)));
                    Map<String, MiniRule> map = new LinkedHashMap<>();
                    for (MiniRule rule : list) map.put(rule.id, rule);
                    for (MiniRule rule : incoming) map.put(rule.id, rule);
                    save(new ArrayList<>(map.values()));
                    Map<String, JsonObject> extras = extrasMap();
                    synchronized (PENDING_EXTRAS) {
                        for (MiniRule rule : incoming) {
                            JsonObject pending = PENDING_EXTRAS.remove(rule.id);
                            if (pending != null) extras.put(rule.id, pending);
                        }
                    }
                    saveExtras(extras);
                }
                updateSubscriptionStats(url, true, incoming.size(), "");
                refreshed++;
            } catch (Exception e) {
                updateSubscriptionStats(url, false, 0, e.getMessage());
            }
        }
        if (refreshed > 0) {
            Prefers.put(KEY_SUB_REFRESHED_AT, String.valueOf(System.currentTimeMillis()));
            recordLedger("subscription-refresh", refreshed + "个订阅");
        }
        return refreshed;
    }

    private static synchronized void updateSubscriptionStats(String url, boolean success, int count, String error) {
        List<Subscription> list = subscriptions();
        boolean found = false;
        for (Subscription sub : list) {
            if (!normalizeUrl(url).equals(normalizeUrl(sub.url))) continue;
            found = true;
            sub.lastCheckedAt = System.currentTimeMillis();
            if (success) {
                sub.lastSuccessAt = sub.lastCheckedAt;
                sub.ruleCount = count;
                sub.lastError = "";
            } else {
                sub.lastError = error == null ? "刷新失败" : error;
            }
        }
        if (!found) {
            Subscription sub = new Subscription();
            sub.url = normalizeUrl(url);
            sub.addedAt = System.currentTimeMillis();
            sub.lastCheckedAt = sub.addedAt;
            if (success) {
                sub.lastSuccessAt = sub.addedAt;
                sub.ruleCount = count;
            } else {
                sub.lastError = error == null ? "刷新失败" : error;
            }
            list.add(sub);
        }
        saveSubscriptions(list);
    }

    // ---------- 检查更新 ----------

    /**
     * 检查单条规则更新：来源优先级 updateUrl > 云口令来源 > 订阅/链接来源。
     * 版本不高于已装时 hasUpdate=false 并给出提示；须在后台线程调用。
     */
    public static UpdateResult checkUpdate(MiniRule rule) {
        UpdateResult result = new UpdateResult();
        if (rule == null) {
            result.message = "规则不存在";
            return result;
        }
        result.ruleId = rule.id;
        result.title = rule.title;
        result.installedVersion = nullToEmpty(rule.version);
        result.latestVersion = result.installedVersion;
        try {
            List<MiniRule> incoming = fetchUpdateCandidates(rule);
            MiniRule match = null;
            for (MiniRule candidate : incoming) {
                if (candidate.title.equals(rule.title)
                        && (TextUtils.isEmpty(rule.author) || rule.author.equals(candidate.author))) {
                    match = candidate;
                    break;
                }
            }
            if (match == null && incoming.size() == 1) match = incoming.get(0);
            if (match == null) {
                result.message = "更新源里没有找到这条规则";
                return result;
            }
            result.incoming = match;
            result.incomingParsedId = match.id;
            result.latestVersion = nullToEmpty(match.version);
            if (TextUtils.isEmpty(result.latestVersion)) {
                result.message = "更新源未标注版本，无法判断是否更新";
            } else if (compareVersion(result.latestVersion, result.installedVersion) > 0) {
                result.hasUpdate = true;
                result.message = "有新版本 v" + result.latestVersion + "（已装 v" + result.installedVersion + "）";
            } else {
                result.message = "已是最新版本 v" + result.installedVersion
                        + "（更新源 v" + result.latestVersion + "，不高于已装）";
            }
        } catch (Exception e) {
            result.message = "检查更新失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
        return result;
    }

    private static List<MiniRule> fetchUpdateCandidates(MiniRule rule) throws IOException {
        String updateUrl = updateUrlOf(rule.id);
        if (!TextUtils.isEmpty(updateUrl)) {
            MiniCloud.Detected detected = MiniCloud.detect(updateUrl);
            if (detected.kind == MiniCloud.Kind.CLOUD_TOKEN) {
                return parse(MiniCloud.fetch(detected.token, ""), MiniImportExport.SOURCE_CLOUD, detected.token);
            }
            String text = OkHttp.string(updateUrl, 15000);
            if (TextUtils.isEmpty(text)) throw new IOException("更新地址没有返回内容");
            String decoded = MiniCloud.decodeCloudBody(text);
            return parse(TextUtils.isEmpty(decoded) ? text : decoded, rule.source, rule.sourceUrl);
        }
        String cloud = cloudSourceOf(rule.id);
        if (!TextUtils.isEmpty(cloud)) {
            return parse(MiniCloud.fetch(cloud, ""), MiniImportExport.SOURCE_CLOUD, cloud);
        }
        if (!TextUtils.isEmpty(rule.sourceUrl) && rule.sourceUrl.startsWith("http")) {
            String text = OkHttp.string(rule.sourceUrl, 15000);
            if (TextUtils.isEmpty(text)) throw new IOException("来源链接没有返回内容");
            String decoded = MiniCloud.decodeCloudBody(text);
            return parse(TextUtils.isEmpty(decoded) ? text : decoded, rule.source, rule.sourceUrl);
        }
        throw new IOException("这条规则没有更新源（无 updateUrl / 云口令来源 / 订阅链接）");
    }

    /** 应用检查更新结果：新规则强制沿用旧 id，收藏/分组/扩展字段不丢。 */
    public static synchronized boolean applyUpdate(UpdateResult result) {
        if (result == null || result.incoming == null || !result.hasUpdate) return false;
        MiniRule incoming = result.incoming;
        incoming.id = result.ruleId;
        incoming.updatedAt = System.currentTimeMillis();
        List<MiniRule> list = all();
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (result.ruleId.equals(list.get(i).id)) {
                list.set(i, incoming);
                replaced = true;
                break;
            }
        }
        if (!replaced) return false;
        save(list);
        Map<String, JsonObject> extras = extrasMap();
        synchronized (PENDING_EXTRAS) {
            JsonObject pending = PENDING_EXTRAS.remove(result.incomingParsedId);
            if (pending != null) extras.put(result.ruleId, pending);
        }
        saveExtras(extras);
        recordLedger("update", result.title + " v" + result.installedVersion + " → v" + result.latestVersion);
        return true;
    }

    /** 批量检查全部可见规则更新（逐条联网，须在后台线程调用）。 */
    public static List<UpdateResult> checkAllUpdates() {
        List<UpdateResult> results = new ArrayList<>();
        for (MiniRule rule : visible()) results.add(checkUpdate(rule));
        return results;
    }

    /**
     * 版本比对：按数字段逐段比较（1.10 > 1.9，v 前缀与后缀忽略），
     * 无数字时退回字符串比较。返回 >0 表示 a 更新。
     */
    public static int compareVersion(String a, String b) {
        List<Long> left = versionParts(a);
        List<Long> right = versionParts(b);
        if (left.isEmpty() && right.isEmpty()) {
            return nullToEmpty(a).compareToIgnoreCase(nullToEmpty(b));
        }
        int size = Math.max(left.size(), right.size());
        for (int i = 0; i < size; i++) {
            long x = i < left.size() ? left.get(i) : 0;
            long y = i < right.size() ? right.get(i) : 0;
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }

    private static List<Long> versionParts(String version) {
        List<Long> parts = new ArrayList<>();
        if (TextUtils.isEmpty(version)) return parts;
        for (String segment : version.split("[^0-9]+")) {
            if (segment.isEmpty()) continue;
            try {
                parts.add(Long.parseLong(segment));
            } catch (NumberFormatException ignored) {
            }
        }
        return parts;
    }

    // ---------- 账本 / 坏文件备份 ----------

    public static synchronized void recordLedger(String action, String detail) {
        List<LedgerEntry> ledger = ledger();
        LedgerEntry entry = new LedgerEntry();
        entry.time = System.currentTimeMillis();
        entry.action = action;
        entry.detail = detail == null ? "" : detail;
        ledger.add(0, entry);
        while (ledger.size() > MAX_LEDGER) ledger.remove(ledger.size() - 1);
        Prefers.put(KEY_LEDGER, App.gson().toJson(ledger));
    }

    public static synchronized List<LedgerEntry> ledger() {
        String json = Prefers.getString(KEY_LEDGER, "");
        if (TextUtils.isEmpty(json)) return new ArrayList<>();
        try {
            Type type = new TypeToken<List<LedgerEntry>>() {
            }.getType();
            List<LedgerEntry> list = App.gson().fromJson(json, type);
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static synchronized void clearLedger() {
        Prefers.put(KEY_LEDGER, "[]");
    }

    /**
     * 存储 JSON 损坏时把原文备份到 files/miniapp/corrupt-<hash>.json
     * （同内容只备份一份），避免坏数据被下一次保存直接覆盖丢失。
     */
    static synchronized void backupCorrupt(String json) {
        if (TextUtils.isEmpty(json)) return;
        try {
            File dir = new File(Path.files(), "miniapp");
            if (!dir.exists() && !dir.mkdirs()) return;
            File file = new File(dir, "corrupt-" + Integer.toHexString(json.hashCode()) + ".json");
            if (file.exists()) return;
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(json.getBytes(StandardCharsets.UTF_8));
            }
            recordLedger("corrupt-backup", file.getName());
        } catch (Exception ignored) {
            // 备份失败不阻塞主流程，规则列表仍按空返回。
        }
    }

    /** 手动备份当前全部规则到 files/miniapp/backup-<时间>.json，返回文件（失败 null）。 */
    public static synchronized File backupRules() {
        try {
            File dir = new File(Path.files(), "miniapp");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File file = new File(dir, "backup-" + System.currentTimeMillis() + ".json");
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(MiniImportExport.exportJson(all()).getBytes(StandardCharsets.UTF_8));
            }
            recordLedger("backup", file.getName());
            return file;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- 剪贴板识别（UI 便捷入口） ----------

    /** 剪贴板文本识别：云口令/明文口令/规则链接/JSON/链接，见 MiniCloud.detect。 */
    public static MiniCloud.Detected detectClipboard(String text) {
        return MiniCloud.detect(text);
    }

    // ---------- Prefers 小工具 ----------

    private static List<String> stringList(String key) {
        String json = Prefers.getString(key, "");
        if (TextUtils.isEmpty(json)) return new ArrayList<>();
        try {
            Type type = new TypeToken<List<String>>() {
            }.getType();
            List<String> list = App.gson().fromJson(json, type);
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (Exception e) {
            backupCorrupt(json);
            return new ArrayList<>();
        }
    }

    private static void saveStringList(String key, List<String> list) {
        Prefers.put(key, App.gson().toJson(list));
    }

    private static Map<String, String> stringMap(String key) {
        String json = Prefers.getString(key, "");
        if (TextUtils.isEmpty(json)) return new LinkedHashMap<>();
        try {
            Type type = new TypeToken<Map<String, String>>() {
            }.getType();
            Map<String, String> map = App.gson().fromJson(json, type);
            return map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
        } catch (Exception e) {
            backupCorrupt(json);
            return new LinkedHashMap<>();
        }
    }

    private static void saveStringMap(String key, Map<String, String> map) {
        Prefers.put(key, App.gson().toJson(map));
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }
}
