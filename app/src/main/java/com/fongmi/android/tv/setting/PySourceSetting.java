package com.fongmi.android.tv.setting;

import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Style;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Path;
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

/**
 * PY 源导入：把用户导入的 .py 脚本（链接或本地文件）作为真 Site 注入站点列表。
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

    public static int count() {
        return load().getItems().size();
    }

    /** 注入到站点列表尾部；同 key 先移除，避免配置里已有同名站点时重复。 */
    public static void inject(List<Site> sites) {
        if (sites == null) return;
        List<Site> items = load().sites();
        if (items.isEmpty()) return;
        for (Site site : items) sites.remove(site);
        sites.addAll(items);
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

        public List<Item> getItems() {
            if (items == null) items = new ArrayList<>();
            return items;
        }

        public Item find(String id) {
            for (Item item : getItems()) if (item.getId().equals(id)) return item;
            return null;
        }

        public List<Site> sites() {
            return getItems().stream().map(Item::site).filter(site -> !site.isEmpty()).toList();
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

        public String getExt() {
            return TextUtils.isEmpty(ext) ? "" : ext.trim();
        }

        public void setExt(String ext) {
            this.ext = ext == null ? "" : ext.trim();
        }
    }
}
