package com.fongmi.android.tv.miniapp;

import android.text.TextUtils;

import com.github.catvod.net.OkHttp;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import okhttp3.Response;

/**
 * 小程序规则导入导出：zip/hkzip 包、链接、统一文本入口（JSON/云口令/明文口令/
 * 链接/base64），以及导出 json/zip/hkzip 与云口令分享。
 *
 * <p>zip/hkzip 包结构照海阔：包内 {@code rule.json}（单规则对象或规则数组）；
 * 无 rule.json 时退而解析包内全部 .json，.txt 里的口令也一并识别。
 * 导出同理：单条写对象、多条写数组，hkzip 与 zip 内容一致仅扩展名不同。
 * 入库统一走 {@link MiniStore#importRules}，成人过滤不绕过（隐藏逻辑不变）。
 */
public final class MiniImportExport {

    public static final String SOURCE_ZIP = "zip";
    public static final String SOURCE_LINK = "link";
    public static final String SOURCE_CLOUD = "cloud";

    private static final int MAX_ZIP_ENTRIES = 200;
    private static final int MAX_ENTRY_BYTES = 8 * 1024 * 1024;

    private MiniImportExport() {
    }

    // ---------- 统一文本入口 ----------

    /**
     * 统一导入入口：自动识别 JSON / 云口令 / 明文口令 / 规则链接 / 普通链接 /
     * base64 规则。返回入库条数；网络类须在后台线程调用。
     */
    public static int importAny(String text) throws IOException {
        return importAny(text, "");
    }

    public static int importAny(String text, String password) throws IOException {
        if (TextUtils.isEmpty(text)) throw new IOException("内容为空");
        MiniCloud.Detected detected = MiniCloud.detect(text);
        switch (detected.kind) {
            case CLOUD_TOKEN: {
                String json = MiniCloud.fetch(detected.token, password);
                int count = MiniStore.importRules(MiniStore.parse(json, SOURCE_CLOUD, detected.token));
                MiniStore.recordCloudSource(detected.token);
                return count;
            }
            case PLAIN_RULE: {
                String json = MiniCloud.decodePlain(detected.token);
                return MiniStore.importRules(MiniStore.parse(json, MiniRule.SOURCE_PASTE, ""));
            }
            case RULE_URL:
            case LINK:
                return importFromLink(detected.token);
            case JSON:
                return MiniStore.importRules(MiniStore.parse(detected.token, MiniRule.SOURCE_PASTE, ""));
            default: {
                // 纯 base64 规则也接受（云端正文直接粘贴的情形）。
                String decoded = MiniCloud.tryBase64(text.trim());
                if (MiniCloud.looksLikeRuleJson(decoded)) {
                    return MiniStore.importRules(MiniStore.parse(decoded, MiniRule.SOURCE_PASTE, ""));
                }
                throw new IOException("没有识别到小程序规则（支持 JSON / 云口令 / 明文口令 / 链接）");
            }
        }
    }

    // ---------- 链接导入 ----------

    /**
     * 链接导入：拉取后按内容分发——zip/hkzip 包、JSON、云口令文本、base64。
     * 须在后台线程调用。订阅语义（定期刷新）请用 MiniStore.importSubscription。
     */
    public static int importFromLink(String url) throws IOException {
        if (TextUtils.isEmpty(url) || !url.startsWith("http")) throw new IOException("链接无效");
        byte[] bytes;
        try (Response response = OkHttp.newCall(OkHttp.client(20000), url).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("链接拉取失败 HTTP " + response.code());
            }
            bytes = response.body().bytes();
        }
        if (bytes.length == 0) throw new IOException("链接没有返回内容");
        if (isZip(bytes)) return importZip(bytes, SOURCE_LINK, url);
        String text = new String(bytes, StandardCharsets.UTF_8);
        MiniCloud.Detected detected = MiniCloud.detect(text);
        if (detected.kind == MiniCloud.Kind.CLOUD_TOKEN || detected.kind == MiniCloud.Kind.PLAIN_RULE) {
            return importAny(text);
        }
        String decoded = MiniCloud.decodeCloudBody(text);
        String json = TextUtils.isEmpty(decoded) ? text : decoded;
        return MiniStore.importRules(MiniStore.parse(json, SOURCE_LINK, url));
    }

    static boolean isZip(byte[] bytes) {
        return bytes != null && bytes.length > 4
                && bytes[0] == 'P' && bytes[1] == 'K' && bytes[2] == 3 && bytes[3] == 4;
    }

    // ---------- zip / hkzip 导入 ----------

    public static int importZip(byte[] bytes) throws IOException {
        return importZip(bytes, SOURCE_ZIP, "");
    }

    public static int importZip(InputStream input) throws IOException {
        return importZip(readAll(input), SOURCE_ZIP, "");
    }

    public static int importZip(File file) throws IOException {
        try (InputStream input = new java.io.FileInputStream(file)) {
            return importZip(readAll(input), SOURCE_ZIP, file.getName());
        }
    }

    static int importZip(byte[] bytes, String source, String sourceUrl) throws IOException {
        Map<String, String> entries = unzipTextEntries(bytes);
        if (entries.isEmpty()) throw new IOException("压缩包里没有可读文件");
        List<MiniRule> rules = new ArrayList<>();
        // 优先 rule.json（海阔包结构），其余 .json 次之，.txt 口令最后。
        List<String> names = new ArrayList<>(entries.keySet());
        names.sort((a, b) -> Integer.compare(entryPriority(a), entryPriority(b)));
        IOException last = null;
        for (String name : names) {
            String content = entries.get(name);
            try {
                if (name.toLowerCase().endsWith(".txt")) {
                    MiniCloud.Detected detected = MiniCloud.detect(content);
                    if (detected.kind == MiniCloud.Kind.CLOUD_TOKEN) {
                        rules.addAll(MiniStore.parse(MiniCloud.fetch(detected.token, ""), SOURCE_CLOUD, detected.token));
                    } else if (detected.kind == MiniCloud.Kind.PLAIN_RULE) {
                        rules.addAll(MiniStore.parse(MiniCloud.decodePlain(detected.token), source, sourceUrl));
                    }
                } else {
                    rules.addAll(MiniStore.parse(content, source, sourceUrl));
                }
            } catch (IOException e) {
                last = e;
            }
        }
        if (rules.isEmpty()) {
            throw last != null ? last : new IOException("压缩包里没有小程序规则（需要 rule.json）");
        }
        // 同 id 去重后入库（包内重复条目只留最后一份）。
        Map<String, MiniRule> map = new LinkedHashMap<>();
        for (MiniRule rule : rules) map.put(rule.id, rule);
        return MiniStore.importRules(new ArrayList<>(map.values()));
    }

    private static int entryPriority(String name) {
        String lower = name.toLowerCase();
        if (lower.equals("rule.json") || lower.endsWith("/rule.json")) return 0;
        if (lower.endsWith(".json")) return 1;
        if (lower.endsWith(".txt")) return 2;
        return 3;
    }

    /** 解出包内文本条目（.json/.txt），带条目数与单文件大小上限防 zip 炸弹。 */
    static Map<String, String> unzipTextEntries(byte[] bytes) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            int count = 0;
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > MAX_ZIP_ENTRIES) throw new IOException("压缩包文件过多");
                String name = entry.getName();
                String lower = name.toLowerCase();
                if (entry.isDirectory() || !(lower.endsWith(".json") || lower.endsWith(".txt"))) continue;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                while ((read = zip.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    if (out.size() > MAX_ENTRY_BYTES) throw new IOException("压缩包内文件过大：" + name);
                }
                entries.put(name, out.toString(StandardCharsets.UTF_8.name()));
            }
        }
        return entries;
    }

    // ---------- 导出 ----------

    /**
     * 规则 → 海阔导出 JSON 对象：已知字段 + 入库时保留的扩展字段
     * （updateUrl 等，见 MiniStore.extrasOf），扩展字段不覆盖已知字段。
     */
    public static JsonObject ruleToJson(MiniRule rule) {
        JsonObject object = new JsonObject();
        JsonObject extras = MiniStore.extrasOf(rule.id);
        if (extras != null) {
            for (Map.Entry<String, JsonElement> entry : extras.entrySet()) {
                object.add(entry.getKey(), entry.getValue());
            }
        }
        put(object, "title", rule.title);
        put(object, "author", rule.author);
        put(object, "version", rule.version);
        put(object, "type", rule.type);
        put(object, "url", rule.url);
        put(object, "col_type", rule.colType);
        put(object, "class_name", rule.className);
        put(object, "class_url", rule.classUrl);
        put(object, "find_rule", rule.findRule);
        put(object, "searchFind", rule.searchFind);
        put(object, "search_url", rule.searchUrl);
        put(object, "detail_find_rule", rule.detailFindRule);
        put(object, "sdetail_find_rule", rule.sdetailFindRule);
        put(object, "detail_col_type", rule.detailColType);
        put(object, "sdetail_col_type", rule.sdetailColType);
        put(object, "sort_name", rule.sortName);
        put(object, "sort_url", rule.sortUrl);
        put(object, "area_name", rule.areaName);
        put(object, "area_url", rule.areaUrl);
        put(object, "year_name", rule.yearName);
        put(object, "year_url", rule.yearUrl);
        put(object, "icon", rule.icon);
        put(object, "preRule", rule.preRule);
        put(object, "group", MiniStore.groupOf(rule));
        put(object, "ua", rule.ua);
        String updateUrl = MiniStore.updateUrlOf(rule.id);
        if (TextUtils.isEmpty(updateUrl)) updateUrl = rule.updateUrl;
        if (!TextUtils.isEmpty(updateUrl)) object.addProperty("updateUrl", updateUrl);
        return object;
    }

    private static void put(JsonObject object, String key, String value) {
        if (!TextUtils.isEmpty(value)) object.addProperty(key, value);
    }

    /** 导出 JSON 文本：单条为对象，多条为数组。 */
    public static String exportJson(List<MiniRule> rules) {
        if (rules == null || rules.isEmpty()) return "[]";
        JsonElement element;
        if (rules.size() == 1) {
            element = ruleToJson(rules.get(0));
        } else {
            JsonArray array = new JsonArray();
            for (MiniRule rule : rules) array.add(ruleToJson(rule));
            element = array;
        }
        return new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(element);
    }

    public static String exportJson(MiniRule rule) {
        List<MiniRule> list = new ArrayList<>();
        if (rule != null) list.add(rule);
        return exportJson(list);
    }

    /** 导出 zip/hkzip 包字节（包内 rule.json）。 */
    public static byte[] exportZip(List<MiniRule> rules) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("rule.json"));
            zip.write(exportJson(rules).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    /** 导出到文件，format 取 json / zip / hkzip，返回写出的文件。 */
    public static File exportToFile(List<MiniRule> rules, String format, File dir) throws IOException {
        if (rules == null || rules.isEmpty()) throw new IOException("没有可导出的规则");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("导出目录创建失败");
        String base = rules.size() == 1 ? sanitize(rules.get(0).title) : "小程序规则" + rules.size() + "条";
        String ext = "json".equals(format) ? "json" : ("hkzip".equals(format) ? "hkzip" : "zip");
        File file = new File(dir, base + "." + ext);
        byte[] bytes = "json".equals(ext)
                ? exportJson(rules).getBytes(StandardCharsets.UTF_8)
                : exportZip(rules);
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(bytes);
        }
        MiniStore.recordLedger("export", ext + " " + rules.size() + "条 → " + file.getName());
        return file;
    }

    static String sanitize(String name) {
        String clean = TextUtils.isEmpty(name) ? "小程序规则" : name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return clean.isEmpty() ? "小程序规则" : clean;
    }

    // ---------- 云口令分享 ----------

    /**
     * 生成云口令分享：选通道上传（规则 JSON 的 base64），返回口令文本。
     * 须在后台线程调用；通道不支持上传时抛 IOException。
     */
    public static String shareCloud(List<MiniRule> rules, int channelId, String password) throws IOException {
        if (rules == null || rules.isEmpty()) throw new IOException("没有可分享的规则");
        String token = MiniCloud.upload(channelId, exportJson(rules), password);
        MiniStore.recordLedger("share", MiniCloud.channelName(channelId) + " " + rules.size() + "条");
        return token;
    }

    /** 生成明文口令分享（小程序￥home_rule￥base64），不经云端。 */
    public static String sharePlain(List<MiniRule> rules) {
        return MiniCloud.plainToken(exportJson(rules));
    }

    /** 解析任意规则 JSON 文本为 JsonElement（UI 预览/编辑用，失败返回 null）。 */
    public static JsonElement tryParseJson(String text) {
        try {
            return JsonParser.parseString(text);
        } catch (Exception e) {
            return null;
        }
    }

    static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) > 0) out.write(buffer, 0, read);
        return out.toByteArray();
    }

}
