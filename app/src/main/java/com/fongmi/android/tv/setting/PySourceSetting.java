package com.fongmi.android.tv.setting;

import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Style;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.google.gson.annotations.SerializedName;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.Comparator;

/**
 * PY 源导入：启用的 .py 脚本组成独立的「脚本源」，不混入当前配置源的站点列表；
 * 在站点弹窗顶部切换 配置源/脚本源，脚本源内是它自己的站点。
 * 站点 type=3 且 api 含 .py，BaseLoader 据此走 PyLoader/Chaquopy；
 * 搜索/收藏/黑名单/下载/成人过滤全部走普通站点路径，不做旁路。
 * 持久化在外部存储 TV/PySource/registry.json，本地脚本复制到 TV/PySource/<id>/ 下。
 */
public class PySourceSetting {

    private static final String DIR = "TV/PySource";
    private static final String REGISTRY = "registry.json";
    private static final String PREFIX = "__py_";
    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024;

    public static Registry load() {
        try {
            String text = Path.read(registryFile());
            if (TextUtils.isEmpty(text)) return new Registry();
            Registry registry = App.gson().fromJson(text, Registry.class);
            return registry == null ? new Registry() : registry.normalize();
        } catch (Throwable e) {
            SpiderDebug.log("py-source", "load failed error=%s", e.toString());
            return new Registry();
        }
    }

    public static boolean isPySite(Site site) {
        return site != null && site.getKey() != null && site.getKey().startsWith(PREFIX);
    }

    public static int count() {
        return (int) load().getItems().stream().filter(Item::isEnabled).count();
    }

    /** 脚本源的站点（仅已启用），与配置源站点分开存放、单独切换。 */
    public static List<Site> sites() {
        return load().sites();
    }

    /** 当前是否在脚本源（持久化，重启保留；无启用脚本时 VodConfig 自动回配置源）。 */
    public static boolean isSourceActive() {
        return Prefers.getBoolean("py_source_active", false);
    }

    public static void setSourceActive(boolean active) {
        Prefers.put("py_source_active", active);
    }

    /**
     * 通过链接导入。同链接已存在时更新其名称/ext（key 不变，历史/收藏不断）。
     *
     * @return true 表示更新了已有条目，false 表示新增
     */
    public static boolean importUrl(String url, String name, String ext) {
        String value = url == null ? "" : url.trim();
        if (!isPyUrl(value)) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_url_invalid));
        Registry registry = load();
        for (Item item : registry.getItems()) {
            if (value.equals(item.getUrl())) {
                item.setName(resolveName(name, defaultNameFromUrl(value)));
                item.setExt(ext);
                save(registry);
                return true;
            }
        }
        Item item = newItem();
        item.setUrl(value);
        item.setName(resolveName(name, defaultNameFromUrl(value)));
        item.setExt(ext);
        item.setEnabled(true);
        registry.getItems().add(item);
        save(registry);
        return false;
    }

    /** 选择本地 .py 文件导入：复制一份到 TV/PySource/<id>/，原文件删除不影响站点。 */
    public static Item importFile(File source, String name, String ext) {
        if (source == null || !source.isFile()) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_file_invalid));
        if (!source.getName().toLowerCase(Locale.ROOT).endsWith(".py")) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_file_invalid));
        if (source.length() == 0 || source.length() > MAX_FILE_SIZE) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_file_invalid));
        ensureFileAccess();
        Item item = newItem();
        String fileName = sanitizeFileName(source.getName());
        File target = new File(new File(dir(), item.getId()), fileName);
        Path.copy(source, target);
        if (!target.isFile() || !Arrays.equals(Path.readToByte(source), Path.readToByte(target))) {
            deleteFiles(item.getId());
            throw new IllegalStateException(App.get().getString(R.string.setting_py_source_save_failed));
        }
        item.setFile(fileName);
        item.setSource(source.getAbsolutePath());
        item.setEnabled(true);
        item.setName(resolveName(name, stripPyExtension(source.getName())));
        item.setExt(ext);
        Registry registry = load();
        registry.getItems().add(item);
        try {
            save(registry);
        } catch (RuntimeException e) {
            deleteFiles(item.getId());
            throw e;
        }
        return item;
    }

    /** 改名/改 ext（链接型还可改链接）；key 保持不变。 */
    public static void update(String id, String name, String url, String ext) {
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_not_found));
        if (item.isUrl()) {
            String value = url == null ? "" : url.trim();
            if (!isPyUrl(value)) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_url_invalid));
            for (Item other : registry.getItems()) {
                if (other != item && value.equals(other.getUrl())) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_url_exists));
            }
            item.setUrl(value);
        }
        item.setName(resolveName(name, item.isUrl() ? defaultNameFromUrl(item.getUrl()) : stripPyExtension(item.getFile())));
        item.setExt(ext);
        save(registry);
    }

    /** 删除条目；本地型只删自己 id 目录下的副本，绝不碰其它条目/源文件。 */
    public static void delete(String id) {
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) return;
        registry.getItems().remove(item);
        save(registry);
        if (!item.isUrl()) deleteFiles(item.getId());
    }


    /** 脚本管理默认本地目录：Download/影视/默认本地目录 */
    public static File defaultDir() {
        File dir = Path.root("Download/影视/默认本地目录");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static List<File> scriptDirs() {
        List<File> dirs = new ArrayList<>();
        dirs.add(defaultDir());
        for (String folder : load().getFolders()) {
            File dir = new File(folder);
            if (dir.isDirectory() && !dirs.contains(dir)) dirs.add(dir);
        }
        return dirs;
    }

    public static void addFolder(File folder) {
        if (folder == null || !folder.isDirectory()) throw new IllegalArgumentException(App.get().getString(R.string.script_folder_invalid));
        Registry registry = load();
        String path = folder.getAbsolutePath();
        if (!registry.getFolders().contains(path)) registry.getFolders().add(path);
        save(registry);
    }

    /** 扫描默认目录+添加文件夹 + 已导入条目，合并成脚本卡片列表。 */
    public static List<ScriptEntry> listScripts() {
        Registry registry = load();
        List<ScriptEntry> entries = new ArrayList<>();
        Set<String> matchedSources = new HashSet<>();
        for (File dir : scriptDirs()) {
            File[] files = dir.listFiles();
            if (files == null) continue;
            Arrays.sort(files, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
            for (File file : files) {
                if (!file.isFile()) continue;
                String type = scriptType(file.getName());
                if (type == null) continue;
                Item item = null;
                for (Item candidate : registry.getItems()) {
                    if (file.getAbsolutePath().equals(candidate.getSource())) { item = candidate; break; }
                }
                if (item != null) matchedSources.add(item.getId());
                entries.add(new ScriptEntry(file.getName(), file.getAbsolutePath(), type,
                        item != null && item.isEnabled(), item == null ? null : item.getId()));
            }
        }
        for (Item item : registry.getItems()) {
            if (matchedSources.contains(item.getId())) continue;
            String label = item.isUrl() ? item.getUrl() : item.getFile();
            entries.add(new ScriptEntry(item.getName() + "[py]", label, "PY", item.isEnabled(), item.getId()));
        }
        return entries;
    }

    public static String scriptType(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".py")) return "PY";
        if (lower.endsWith(".js")) return "JS";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "HTML";
        return null;
    }

    /** 勾选启用/停用：已导入条目改 enabled；扫描到的 .py 首次勾选即导入并启用。 */
    public static void setScriptEnabled(ScriptEntry entry, boolean enabled) {
        if (entry == null) return;
        if (!"PY".equals(entry.getType())) throw new IllegalArgumentException(App.get().getString(R.string.script_type_unsupported));
        if (entry.getItemId() != null) {
            Registry registry = load();
            Item item = registry.find(entry.getItemId());
            if (item == null) return;
            item.setEnabled(enabled);
            save(registry);
        } else if (enabled) {
            importFile(new File(entry.getPath()), null, null);
        }
    }

    /** 长按删除：已导入条目删 registry+副本；纯扫描文件删原文件（只限脚本目录内）。 */
    public static void deleteScript(ScriptEntry entry) {
        if (entry == null) return;
        if (entry.getItemId() != null) { delete(entry.getItemId()); return; }
        try {
            File target = new File(entry.getPath()).getCanonicalFile();
            for (File dir : scriptDirs()) {
                String root = dir.getCanonicalPath();
                if (target.getCanonicalPath().startsWith(root + File.separator) && target.isFile()) { target.delete(); return; }
            }
        } catch (Throwable e) {
            SpiderDebug.log("py-source", "delete script failed error=%s", e.toString());
        }
    }


    /** 文件夹作为一个源整体启用：里面全部 .py 各生成站点混入列表；停用则整组停用。 */
    public static void setFolderEnabled(File folder, boolean enabled) {
        if (folder == null || !folder.isDirectory()) throw new IllegalArgumentException(App.get().getString(R.string.script_folder_invalid));
        String group = folder.getAbsolutePath();
        if (!enabled) {
            Registry registry = load();
            boolean changed = false;
            for (Item item : registry.getItems()) if (group.equals(item.getGroup()) && item.isEnabled()) { item.setEnabled(false); changed = true; }
            if (changed) save(registry);
            return;
        }
        File[] files = folder.listFiles();
        if (files == null) return;
        Arrays.sort(files, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        for (File file : files) {
            if (!file.isFile() || !"PY".equals(scriptType(file.getName()))) continue;
            try {
                Item existing = null;
                for (Item item : load().getItems()) if (file.getAbsolutePath().equals(item.getSource())) { existing = item; break; }
                if (existing != null) {
                    Registry registry = load();
                    Item item = registry.find(existing.getId());
                    if (item != null) { item.setEnabled(true); item.setGroup(group); save(registry); }
                } else {
                    Item item = importFile(file, null, null);
                    Registry registry = load();
                    Item saved = registry.find(item.getId());
                    if (saved != null) { saved.setGroup(group); save(registry); }
                }
            } catch (Throwable e) {
                // 单个脚本导入失败只跳过该文件，不中断整组其余文件
                SpiderDebug.log("py-source", "folder import skipped file=%s error=%s", file.getAbsolutePath(), e.toString());
            }
        }
    }

    public static boolean isFolderEnabled(File folder) {
        if (folder == null || !folder.isDirectory()) return false;
        File[] files = folder.listFiles();
        if (files == null) return false;
        String group = folder.getAbsolutePath();
        List<Item> items = load().getItems();
        boolean any = false;
        for (File file : files) {
            if (!file.isFile() || !"PY".equals(scriptType(file.getName()))) continue;
            any = true;
            Item matched = null;
            for (Item item : items) if (file.getAbsolutePath().equals(item.getSource())) { matched = item; break; }
            // 组内全部脚本都已导入（属本组）且 enabled 才算启用，半启用不显示勾选
            if (matched == null || !group.equals(matched.getGroup()) || !matched.isEnabled()) return false;
        }
        return any;
    }

    public static int folderScriptCount(File folder) {
        if (folder == null || !folder.isDirectory()) return 0;
        File[] files = folder.listFiles();
        if (files == null) return 0;
        int count = 0;
        for (File file : files) if (file.isFile() && scriptType(file.getName()) != null) count++;
        return count;
    }

    public static class ScriptEntry {
        private final String name;
        private final String path;
        private final String type;
        private final boolean enabled;
        private final String itemId;
        public ScriptEntry(String name, String path, String type, boolean enabled, String itemId) {
            this.name = name; this.path = path; this.type = type; this.enabled = enabled; this.itemId = itemId;
        }
        public String getName() { return name; }
        public String getPath() { return path; }
        public String getType() { return type; }
        public boolean isEnabled() { return enabled; }
        public String getItemId() { return itemId; }
    }

    public static boolean isPyUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        try {
            Uri uri = Uri.parse(url.trim());
            String scheme = uri.getScheme();
            String path = uri.getPath();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || TextUtils.isEmpty(path)) return false;
            return path.toLowerCase(Locale.ROOT).endsWith(".py");
        } catch (Throwable e) {
            return false;
        }
    }

    public static String defaultNameFromUrl(String url) {
        try {
            String segment = Uri.parse(url.trim()).getLastPathSegment();
            if (!TextUtils.isEmpty(segment)) return stripPyExtension(segment);
        } catch (Throwable ignored) {
        }
        return "PY";
    }

    private static Item newItem() {
        Item item = new Item();
        item.setId("py_" + System.currentTimeMillis() + "_" + Long.toHexString(System.nanoTime()));
        item.setKey(PREFIX + item.getId());
        return item;
    }

    private static String resolveName(String name, String fallback) {
        String value = name == null ? "" : name.trim();
        return value.isEmpty() ? fallback : value;
    }

    private static String stripPyExtension(String fileName) {
        String value = fileName == null ? "" : fileName.trim();
        if (value.toLowerCase(Locale.ROOT).endsWith(".py")) value = value.substring(0, value.length() - 3);
        return value.isEmpty() ? "PY" : value;
    }

    private static String sanitizeFileName(String fileName) {
        String value = fileName == null ? "spider.py" : fileName.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        if (!value.toLowerCase(Locale.ROOT).endsWith(".py")) value = value + ".py";
        return value;
    }

    private static void save(Registry registry) {
        ensureFileAccess();
        File file = registryFile();
        String text = App.gson().toJson(registry.normalize());
        Path.write(file, text.getBytes(StandardCharsets.UTF_8));
        if (!file.isFile() || !TextUtils.equals(Path.read(file), text)) throw new IllegalStateException(App.get().getString(R.string.setting_py_source_save_failed));
    }

    private static void ensureFileAccess() {
        if (!Setting.hasFileAccess()) throw new IllegalStateException(App.get().getString(R.string.setting_py_source_permission_required));
    }

    public static File dir() {
        File dir = Path.root(DIR);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static File registryFile() {
        return new File(dir(), REGISTRY);
    }

    private static void deleteFiles(String id) {
        if (TextUtils.isEmpty(id)) return;
        try {
            File root = dir().getCanonicalFile();
            File target = new File(root, id).getCanonicalFile();
            String rootPath = root.getCanonicalPath();
            String targetPath = target.getCanonicalPath();
            // 只删 TV/PySource/<id> 自身目录，拒绝根目录本身与目录外路径。
            if (targetPath.equals(rootPath) || !targetPath.startsWith(rootPath + File.separator)) return;
            Path.clear(target);
        } catch (Throwable e) {
            SpiderDebug.log("py-source", "delete files failed id=%s error=%s", id, e.toString());
        }
    }

    public static class Registry {

        @SerializedName("items")
        private List<Item> items;
        @SerializedName("folders")
        private List<String> folders;

        public Registry normalize() {
            if (items == null) items = new ArrayList<>();
            items.removeIf(Objects::isNull);
            Set<String> ids = new HashSet<>();
            List<Item> unique = new ArrayList<>();
            for (Item item : items) {
                item.normalize();
                if (!item.isValid()) continue;
                if (!ids.add(item.getId())) continue;
                unique.add(item);
            }
            items = unique;
            return this;
        }

        public List<String> getFolders() {
            if (folders == null) folders = new ArrayList<>();
            return folders;
        }

        public List<Item> getItems() {
            if (items == null) items = new ArrayList<>();
            return items;
        }

        public Item find(String id) {
            for (Item item : getItems()) if (item.getId().equals(id)) return item;
            return null;
        }

        public List<Site> sites() {
            return getItems().stream().filter(Item::isEnabled).map(Item::site).filter(site -> !site.isEmpty()).toList();
        }
    }

    public static class Item {

        @SerializedName("id")
        private String id;
        @SerializedName("key")
        private String key;
        @SerializedName("name")
        private String name;
        @SerializedName("url")
        private String url;
        @SerializedName("file")
        private String file;
        @SerializedName("ext")
        private String ext;
        @SerializedName("enabled")
        private Boolean enabled;
        @SerializedName("source")
        private String source;
        @SerializedName("group")
        private String group;

        public void normalize() {
            if (TextUtils.isEmpty(id)) id = "py_" + Math.abs(Objects.hash(getUrl(), getFile(), getName()));
            if (TextUtils.isEmpty(key)) key = PREFIX + id;
        }

        public boolean isValid() {
            return isUrl() ? isPyUrl(getUrl()) : getFile().toLowerCase(Locale.ROOT).endsWith(".py");
        }

        public boolean isUrl() {
            return !TextUtils.isEmpty(url);
        }

        public Site site() {
            normalize();
            Site site = new Site();
            site.setKey(getKey());
            site.setName(getName());
            site.setType(3);
            // 本地型 api 用副本的绝对路径（含 .py，PyLoader 直接读文件），不依赖本地服务器。
            site.setApi(isUrl() ? getUrl() : new File(new File(dir(), getId()), getFile()).getAbsolutePath());
            site.setExt(getExt());
            site.setHide(0);
            site.setSearchable(1);
            site.setChangeable(1);
            site.setQuickSearch(1);
            site.setStyle(Style.rect());
            return site;
        }

        public String getId() {
            return TextUtils.isEmpty(id) ? "" : id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getKey() {
            return TextUtils.isEmpty(key) ? PREFIX + getId() : key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public String getName() {
            if (!TextUtils.isEmpty(name)) return name.trim();
            return isUrl() ? defaultNameFromUrl(getUrl()) : stripPyExtension(getFile());
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getUrl() {
            return TextUtils.isEmpty(url) ? "" : url.trim();
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getFile() {
            return TextUtils.isEmpty(file) ? "" : file.trim();
        }

        public void setFile(String file) {
            this.file = file;
        }

        public boolean isEnabled() { return enabled == null || enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getSource() { return TextUtils.isEmpty(source) ? "" : source.trim(); }
        public void setSource(String source) { this.source = source; }
        public String getGroup() { return TextUtils.isEmpty(group) ? "" : group.trim(); }
        public void setGroup(String group) { this.group = group; }

        public String getExt() {
            return TextUtils.isEmpty(ext) ? "" : ext.trim();
        }

        public void setExt(String ext) {
            this.ext = ext == null ? "" : ext.trim();
        }
    }
}
