package com.fongmi.android.tv.setting;

import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Vod;
import com.github.catvod.utils.Prefers;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 视频黑名单：用户手动拉黑的影片，在首页/分类/搜索/详情/历史/收藏中隐藏。
 *
 * <p>存储：Prefers JSON 数组（key {@code blacklist_vod}），条目为
 * siteKey + vodId + 片名 + 站名 + 拉黑时间。
 *
 * <p>匹配规则（任一命中即屏蔽）：
 * <ul>
 *   <li>同站同 id：条目与候选的 siteKey、vodId 都非空且相等；</li>
 *   <li>片名跨站：片名规范化（去空格/标点/符号、转小写）后精确相等，
 *       或一方包含另一方（较短一方长度 &lt; 2 时不做包含匹配，避免单字误杀）。</li>
 * </ul>
 */
public class Blacklist {

    private static final String KEY = "blacklist_vod";

    /** 详情被拉黑时返回给 UI 的提示。 */
    public static final String MSG = "已拉黑";

    // 内存缓存：以 Prefers 原始 JSON 为准，外部改动（恢复备份等）会自动失效。
    private static String cachedRaw;
    private static List<Entry> cached;

    public static class Entry {

        private final String siteKey;
        private final String vodId;
        private final String name;
        private final String siteName;
        private final long time;

        public Entry(String siteKey, String vodId, String name, String siteName, long time) {
            this.siteKey = trim(siteKey);
            this.vodId = trim(vodId);
            this.name = trim(name);
            this.siteName = trim(siteName);
            this.time = time;
        }

        public String getSiteKey() {
            return siteKey;
        }

        public String getVodId() {
            return vodId;
        }

        public String getName() {
            return name;
        }

        public String getSiteName() {
            return siteName;
        }

        public long getTime() {
            return time;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof Entry other)) return false;
            return time == other.time
                    && siteKey.equals(other.siteKey)
                    && vodId.equals(other.vodId)
                    && name.equals(other.name)
                    && siteName.equals(other.siteName);
        }

        @Override
        public int hashCode() {
            return Objects.hash(siteKey, vodId, name, siteName, time);
        }
    }

    /** 拉黑一部影片（取其站点/id/片名/站名）。返回 true 表示新增，false 表示已在黑名单或信息不足。 */
    public static synchronized boolean add(Vod vod) {
        if (vod == null) return false;
        return add(vod.getSiteKey(), vod.getId(), vod.getName(), vod.getSiteName());
    }

    /** 拉黑一部影片。siteKey+vodId 与片名至少有一组可用，否则不入黑名单。 */
    public static synchronized boolean add(String siteKey, String vodId, String name, String siteName) {
        List<Entry> list = load();
        if (!addInternal(list, siteKey, vodId, name, siteName)) return false;
        save(list);
        return true;
    }

    /** 批量拉黑，返回实际新增数（已在黑名单/重复/信息不足的不计）。 */
    public static synchronized int addAll(List<Vod> vods) {
        if (vods == null || vods.isEmpty()) return 0;
        List<Entry> list = load();
        int added = 0;
        for (Vod vod : vods) {
            if (vod == null) continue;
            if (addInternal(list, vod.getSiteKey(), vod.getId(), vod.getName(), vod.getSiteName())) added++;
        }
        if (added > 0) save(list);
        return added;
    }

    public static boolean isBlocked(Vod vod) {
        if (vod == null) return false;
        return isBlocked(vod.getSiteKey(), vod.getId(), vod.getName());
    }

    public static synchronized boolean isBlocked(String siteKey, String vodId, String name) {
        List<Entry> list = load();
        if (list.isEmpty()) return false;
        return matchesAny(list, trim(siteKey), trim(vodId), normalize(name));
    }

    /**
     * 从 Result 中移除黑名单影片并原样返回。
     * 列表型 Result（首页/分类/搜索）只删命中项；详情型 Result（单部影片且带线路/播放地址）
     * 本身命中时清空 list 并 setMsg({@link #MSG})，UI 按空详情+提示处理，不会打开播放。
     */
    public static Result filter(Result result) {
        return filter(result, "");
    }

    /**
     * 同 {@link #filter(Result)}，但额外传入 Result 所属站点 key：
     * 首页/分类/详情的 Vod 通常没挂 Site，同站同 id 匹配靠这个参数补齐。
     */
    public static synchronized Result filter(Result result, String siteKey) {
        if (result == null) return result;
        List<Entry> list = load();
        if (list.isEmpty() || result.getList().isEmpty()) return result;
        String key = trim(siteKey);
        List<Vod> kept = new ArrayList<>();
        Vod removedDetail = null;
        boolean single = result.getList().size() == 1;
        for (Vod vod : result.getList()) {
            if (vod == null) continue;
            String vodKey = vod.getSiteKey().isEmpty() ? key : vod.getSiteKey();
            if (matchesAny(list, vodKey, vod.getId(), normalize(vod.getName()))) {
                if (single && isDetail(vod)) removedDetail = vod;
                continue;
            }
            kept.add(vod);
        }
        if (kept.size() == result.getList().size()) return result;
        result.setList(kept);
        if (removedDetail != null && kept.isEmpty()) result.setMsg(MSG);
        return result;
    }

    /** 全部黑名单条目，按拉黑时间倒序（新拉黑的在前）。返回副本，可自由修改。 */
    public static synchronized List<Entry> all() {
        List<Entry> list = new ArrayList<>(load());
        list.sort(Comparator.comparingLong(Entry::getTime).reversed());
        return list;
    }

    /** 移除一条（传 {@link #all()} 里的条目即可）。返回 true 表示确实删掉了一条。 */
    public static synchronized boolean remove(Entry entry) {
        if (entry == null) return false;
        List<Entry> list = load();
        Entry target = null;
        for (Entry item : list) {
            if (item.equals(entry)) {
                target = item;
                break;
            }
        }
        if (target == null) {
            // 手工构造的 Entry（时间对不上等）：按同站同 id、或同名同站兜底找一条。
            String norm = normalize(entry.getName());
            for (Entry item : list) {
                boolean sameId = !entry.getSiteKey().isEmpty() && !entry.getVodId().isEmpty()
                        && entry.getSiteKey().equals(item.getSiteKey())
                        && entry.getVodId().equals(item.getVodId());
                boolean sameName = !norm.isEmpty() && norm.equals(normalize(item.getName()))
                        && (entry.getSiteKey().isEmpty() || entry.getSiteKey().equals(item.getSiteKey()));
                if (sameId || sameName) {
                    target = item;
                    break;
                }
            }
        }
        if (target == null) return false;
        list.remove(target);
        save(list);
        return true;
    }

    public static synchronized void clear() {
        cachedRaw = "";
        cached = new ArrayList<>();
        Prefers.remove(KEY);
    }

    public static synchronized int count() {
        return load().size();
    }

    // ---- 内部实现 ----

    private static boolean addInternal(List<Entry> list, String siteKey, String vodId, String name, String siteName) {
        String key = trim(siteKey);
        String id = trim(vodId);
        String title = trim(name);
        boolean hasId = !key.isEmpty() && !id.isEmpty();
        if (!hasId && normalize(title).isEmpty()) return false;
        // 已被现有条目覆盖（同站同 id 或片名精确命中）就不重复入列，跨站同名靠片名规则已屏蔽。
        for (Entry item : list) {
            if (hasId && key.equals(item.getSiteKey()) && id.equals(item.getVodId())) return false;
            String norm = normalize(title);
            if (!norm.isEmpty() && norm.equals(normalize(item.getName()))) return false;
        }
        list.add(new Entry(key, id, title, siteName, System.currentTimeMillis()));
        return true;
    }

    private static boolean matchesAny(List<Entry> list, String siteKey, String vodId, String normName) {
        for (Entry item : list) {
            if (!siteKey.isEmpty() && !vodId.isEmpty()
                    && siteKey.equals(item.getSiteKey()) && vodId.equals(item.getVodId())) return true;
            if (normName.isEmpty()) continue;
            String entryName = normalize(item.getName());
            if (entryName.isEmpty()) continue;
            if (entryName.equals(normName)) return true;
            int shorter = Math.min(entryName.length(), normName.length());
            if (shorter >= 2 && (normName.contains(entryName) || entryName.contains(normName))) return true;
        }
        return false;
    }

    /** 详情型 Vod：带播放线路或播放地址，区别于列表里的海报项。 */
    private static boolean isDetail(Vod vod) {
        return !vod.getFlags().isEmpty() || !vod.getPlayUrl().isEmpty() || !vod.getPlayFrom().isEmpty();
    }

    /** 片名规范化：转小写，只留文字与数字（去掉空格、标点、符号）。 */
    private static String normalize(String name) {
        if (name == null) return "";
        String lower = name.toLowerCase(Locale.ROOT);
        StringBuilder builder = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) builder.append(c);
        }
        return builder.toString();
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /** 读取黑名单（带缓存）。调用方都在 synchronized 方法内，返回的是可变工作副本的本体，改完须 save。 */
    private static List<Entry> load() {
        String raw = Prefers.getString(KEY, "");
        if (cached != null && raw.equals(cachedRaw)) return cached;
        List<Entry> list = new ArrayList<>();
        if (!raw.isEmpty()) {
            try {
                JSONArray array = new JSONArray(raw);
                for (int i = 0; i < array.length(); i++) {
                    JSONObject object = array.optJSONObject(i);
                    if (object == null) continue;
                    Entry entry = new Entry(
                            object.optString("siteKey"),
                            object.optString("vodId"),
                            object.optString("name"),
                            object.optString("siteName"),
                            object.optLong("time"));
                    boolean hasId = !entry.getSiteKey().isEmpty() && !entry.getVodId().isEmpty();
                    if (hasId || !normalize(entry.getName()).isEmpty()) list.add(entry);
                }
            } catch (Exception ignored) {
                // JSON 损坏时按空黑名单处理，下次写入会覆盖。
                list = new ArrayList<>();
            }
        }
        cachedRaw = raw;
        cached = list;
        return cached;
    }

    private static void save(List<Entry> list) {
        JSONArray array = new JSONArray();
        for (Entry item : list) {
            JSONObject object = new JSONObject();
            try {
                object.put("siteKey", item.getSiteKey());
                object.put("vodId", item.getVodId());
                object.put("name", item.getName());
                object.put("siteName", item.getSiteName());
                object.put("time", item.getTime());
            } catch (Exception ignored) {
            }
            array.put(object);
        }
        String raw = array.toString();
        cachedRaw = raw;
        cached = list;
        Prefers.put(KEY, raw);
    }
}
