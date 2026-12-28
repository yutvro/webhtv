package com.fongmi.android.tv.setting;

import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Style;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.setting.script.ScriptArchive;
import com.fongmi.android.tv.setting.script.Localizer;
import com.fongmi.android.tv.setting.script.ScriptDownloader;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 脚本管理登记层（手机版脚本管理四页签共用）：启用的脚本组成独立的「脚本源」，
 * 不混入当前配置源的站点列表；在站点弹窗顶部切换 配置源/脚本源。
 * 类型：PY/JS 走 type=3 蜘蛛链（api 含 .py 走 PyLoader，含 .js 走 JsLoader/QuickJS，
 * drpy 引擎型 api 同样是 .js、规则放 ext）；HTML 走 WebHome（api=csp_Builtin，
 * homePage 指向页面）；URL 型是源接口（配置地址），不生成站点，由接口管理加载。
 * 搜索/收藏/黑名单/下载/成人过滤全部走普通站点路径，不做旁路、不绕过成人过滤。
 * 持久化在外部存储 TV/PySource/registry.json，本地脚本复制到 TV/PySource/<id>/ 下。
 * 旧 registry（只有 PY 条目）字段缺省自动补齐，向后兼容。
 */
public class PySourceSetting {

    private static final String DIR = "TV/PySource";
    private static final String REGISTRY = "registry.json";
    private static final String PREFIX = "__py_";
    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024;
    private static final long MAX_DOWNLOAD_SIZE = 50L * 1024 * 1024;
    public static final String SCRIPT_INTERFACE_ID = "__script_source__";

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
        return (int) load().getItems().stream().filter(Item::isSiteEnabled).count();
    }

    /** 脚本源的站点（仅已启用且未下线的 PY/JS/HTML），与配置源站点分开存放、单独切换。 */
    public static List<Site> sites() {
        Registry registry = load();
        // 站点管理里对配置源站点的启停/排序在这里回放：VodConfig 每次加载配置后
        // 调 sites() 取脚本站点，此时配置源站点已就绪，顺带应用持久化偏好。
        try {
            applyConfigSitePrefs(registry, VodConfig.getUrl(), VodConfig.get().getConfigSites());
        } catch (Throwable e) {
            SpiderDebug.log("py-source", "apply config site prefs failed error=%s", e.toString());
        }
        List<Site> sites = registry.sites();
        if (sites.stream().anyMatch(Site::hasHomePage)) {
            try {
                Server.get().start();
            } catch (Throwable ignored) {
            }
        }
        return sites;
    }

    /** 当前是否在脚本源（持久化，重启保留；无启用脚本时 VodConfig 自动回配置源）。 */
    public static boolean isSourceActive() {
        return Prefers.getBoolean("py_source_active", false);
    }

    public static void setSourceActive(boolean active) {
        Prefers.put("py_source_active", active);
    }

    // ---------------------------------------------------------------- 导入

    /**
     * 通过链接导入 PY。同链接已存在时更新其名称/ext（key 不变，历史/收藏不断）。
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
                item.setType("PY");
                registry.getDiscarded().remove(value);
                save(registry);
                return true;
            }
        }
        Item item = newItem();
        item.setType("PY");
        item.setUrl(value);
        item.setName(resolveName(name, defaultNameFromUrl(value)));
        item.setExt(ext);
        item.setEnabled(true);
        registry.getItems().add(item);
        registry.getDiscarded().remove(value);
        save(registry);
        return false;
    }

    /**
     * +URL 表单登记：按地址后缀分类，.py/.js/.html 登记为脚本，
     * 其余 http(s) 地址登记为 URL 型源接口。proxy 记录是否走应用代理
     * （本地化下载时生效；蜘蛛/配置加载走全局代理规则）。
     */
    public static Item addUrl(String name, String url, boolean proxy) {
        String value = url == null ? "" : url.trim();
        if (!isHttpUrl(value)) throw new IllegalArgumentException("请输入 http/https 地址");
        String type = typeFromName(urlPath(value));
        if (type == null) type = "URL";
        Registry registry = load();
        for (Item item : registry.getItems()) {
            if (value.equals(item.getUrl())) {
                if (!TextUtils.isEmpty(name)) item.setName(name.trim());
                item.setProxy(proxy);
                item.setOffline(false);
                registry.getDiscarded().remove(value);
                save(registry);
                return item;
            }
        }
        Item item = newItem();
        item.setType(type);
        item.setUrl(value);
        item.setName(resolveName(name, defaultNameFromUrl(value)));
        item.setProxy(proxy);
        item.setEnabled(true);
        registry.getItems().add(item);
        registry.getDiscarded().remove(value);
        save(registry);
        return item;
    }

    /** 选择本地 .py 文件导入：复制一份到 TV/PySource/<id>/，原文件删除不影响站点。 */
    public static Item importFile(File source, String name, String ext) {
        if (source == null || !source.isFile() || !"PY".equals(scriptType(source.getName()))) {
            throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_file_invalid));
        }
        Item item = importLocal(source, name, "PY", null, null);
        if (!TextUtils.isEmpty(ext)) {
            Registry registry = load();
            Item saved = registry.find(item.getId());
            if (saved != null) {
                saved.setExt(ext);
                save(registry);
                item.setExt(ext);
            }
        }
        return item;
    }

    /**
     * 导入任意脚本文件：.py/.js/.html 登记为脚本，.json 登记为本地源接口，
     * .zip 解压后把包内脚本/接口逐个登记（整组 group=包名）；本地化整包
     * zip 整包还原。同步文件操作（整包解压可能耗时），调用方放后台线程。
     *
     * @return 新增登记条数
     */
    public static int importAny(File source) {
        if (source == null || !source.isFile()) throw new IllegalArgumentException("请选择有效文件");
        // 本地化整包 zip（含清单）整包还原到本地化目录并登记，保留 origin
        // 可更新/体检，不走拆文件登记（拆开会断掉包内相对引用）
        if (ScriptArchive.isArchive(source.getName()) && Localizer.isLocalizedZip(source)) {
            try {
                Localizer.ImportResult result = Localizer.importPackageZip(source);
                registerLocalized(result.name, result.configFile, result.origin, false);
                return 1;
            } catch (Exception e) {
                throw new IllegalStateException(e.getMessage() == null ? "本地化整包导入失败" : e.getMessage());
            }
        }
        if (ScriptArchive.isArchive(source.getName())) return importArchive(source, null);
        String type = typeFromName(source.getName());
        if (type == null) throw new IllegalArgumentException("只支持 .py/.js/.html/.json/.zip 文件");
        importLocal(source, null, type, null, null);
        return 1;
    }

    /** zip 导入：找包内脚本/接口文件逐个登记，单个失败跳过不中断整包。 */
    public static int importArchive(File zip, String origin) {
        return importArchive(zip, origin, stripExtension(zip.getName()));
    }

    private static int importArchive(File zip, String origin, String groupName) {
        ensureFileAccess();
        File temp = new File(dir(), "tmp_" + System.currentTimeMillis());
        try {
            List<File> files = ScriptArchive.extract(zip, temp);
            if (files.isEmpty()) throw new IllegalArgumentException("压缩包内没有 .py/.js/.html/.json 文件");
            String group = "zip:" + groupName;
            int count = 0;
            for (File file : files) {
                String type = typeFromName(file.getName());
                if (type == null) continue;
                try {
                    importLocal(file, null, type, group, origin);
                    count++;
                } catch (Throwable e) {
                    SpiderDebug.log("py-source", "archive import skipped file=%s error=%s", file.getName(), e.toString());
                }
            }
            if (count == 0) throw new IllegalStateException(App.get().getString(R.string.setting_py_source_save_failed));
            return count;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage() == null ? "压缩包导入失败" : e.getMessage());
        } finally {
            Path.clear(temp);
        }
    }

    private static Item importLocal(File source, String name, String type, String group, String origin) {
        if (source == null || !source.isFile() || source.length() == 0 || source.length() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_file_invalid));
        }
        ensureFileAccess();
        Item item = newItem();
        String fileName = sanitizeFileName(source.getName(), type);
        File target = new File(new File(dir(), item.getId()), fileName);
        Path.copy(source, target);
        if (!target.isFile() || !Arrays.equals(Path.readToByte(source), Path.readToByte(target))) {
            deleteFiles(item.getId());
            throw new IllegalStateException(App.get().getString(R.string.setting_py_source_save_failed));
        }
        item.setType(type);
        item.setFile(fileName);
        item.setSource(source.getAbsolutePath());
        item.setGroup(group);
        item.setOrigin(origin);
        item.setEnabled(true);
        item.setName(resolveName(name, stripExtension(source.getName())));
        Registry registry = load();
        registry.getItems().add(item);
        registry.getDiscarded().remove(source.getAbsolutePath());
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
            if ("PY".equals(item.getType()) && !isPyUrl(value)) {
                throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_url_invalid));
            }
            if (!isHttpUrl(value)) throw new IllegalArgumentException("请输入 http/https 地址");
            for (Item other : registry.getItems()) {
                if (other != item && value.equals(other.getUrl())) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_url_exists));
            }
            item.setUrl(value);
            String type = typeFromName(urlPath(value));
            item.setType(type == null ? "URL" : type);
        }
        item.setName(resolveName(name, item.isUrl() ? defaultNameFromUrl(item.getUrl()) : stripExtension(item.getFile())));
        item.setExt(ext);
        save(registry);
    }

    /** 删除条目；本地型只删自己 id 目录下的副本，绝不碰其它条目/源文件。 */
    public static void delete(String id) {
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) return;
        // 本地化包先取互斥锁再动登记：包正在更新/体检/导出/回滚时拒绝
        // 删除且登记原样保留，不出现登记已删、包还在（或反之）的半状态
        Localizer.PackageLock packageLock = null;
        if (!TextUtils.isEmpty(item.getLocalPath())) {
            File parent = new File(item.getLocalPath()).getParentFile();
            if (parent != null && Localizer.hasManifest(parent)) {
                try {
                    packageLock = Localizer.lockPackage(parent);
                } catch (IOException e) {
                    throw new IllegalStateException(e.getMessage());
                }
            }
        }
        try {
            deleteLocked(registry, item);
        } finally {
            if (packageLock != null) packageLock.close();
        }
    }

    private static void deleteLocked(Registry registry, Item item) {
        registry.getItems().remove(item);
        // 删的是当前接口/回退目标时清掉登记，避免残留 id 指向已删包
        if (item.getId().equals(registry.getCurrentInterface())) {
            registry.setCurrentInterface("");
        }
        if (!TextUtils.isEmpty(item.getLocalPath())
                && ("file://" + item.getLocalPath()).equals(registry.getPreviousConfigUrl())) {
            registry.setPreviousConfigUrl("");
            registry.setPreviousConfigName("");
        }
        save(registry);
        if (!item.isUrl()) deleteFiles(item.getId());
        deleteLocalizedPackage(item, registry);
    }

    // ---------------------------------------------------------------- 本地化

    /**
     * 本地化一个远程条目：把远程脚本/接口文件下载成本地包并登记，
     * 成功后原远程条目停用（避免同名站点重复）。zip 地址整包登记。
     * 同步网络操作，调用方放后台线程。
     *
     * @return 新增登记条数
     */
    public static int localize(String id) throws Exception {
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_not_found));
        if (!item.isUrl()) throw new IllegalArgumentException("该条目已经是本地文件");
        if ("URL".equals(item.getType())) {
            // 已有同源本地包时原地更新它（身份绑 origin，改别名不换包）
            Localizer.Result result = Localizer.localize(item.getDisplayName(), item.getUrl(),
                    item.isProxy(), null, localizedDirForOrigin(item.getUrl()));
            registerLocalized(item.getDisplayName(), result.configFile, item.getUrl(), item.isProxy());
            return result.files;
        }
        int count = downloadAndRegister(item.getName(), item.getUrl(), item.isProxy());
        Registry after = load();
        Item remote = after.find(id);
        if (remote != null) {
            remote.setEnabled(false);
            save(after);
        }
        return count;
    }

    /**
     * 按单个文件本地化（当前源站点的 api/ext/homePage 远程文件）：
     * 即使后缀是 .json/.txt 也只下载该文件登记，不按源接口整包解析依赖。
     * 成功后原远程条目停用。同步网络操作，调用方放后台线程。
     */
    public static int localizeFile(String id) throws Exception {
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_not_found));
        if (!item.isUrl()) throw new IllegalArgumentException("该条目已经是本地文件");
        int count = downloadAndRegister(item.getName(), item.getUrl(), item.isProxy());
        Registry after = load();
        Item remote = after.find(id);
        if (remote != null) {
            remote.setEnabled(false);
            save(after);
        }
        return count;
    }

    /** 本地化一个新地址：先登记为远程条目再下载成本地包。同步网络操作。 */
    public static int localizeUrl(String name, String url, boolean proxy) throws Exception {
        Item item = addUrl(name, url, proxy);
        return localize(item.getId());
    }

    /** 登记本地化包：本地接口条目指向包内 config，远程同源条目停用防重复。 */
    public static Item registerLocalized(String name, String configFile, String originUrl, boolean proxy) {
        ensureFileAccess();
        File config = new File(configFile);
        if (!config.isFile()) throw new IllegalArgumentException("本地化包不存在");
        Registry registry = load();
        Item target = null;
        for (Item item : registry.getItems()) {
            if (!TextUtils.isEmpty(originUrl) && originUrl.equals(item.getOrigin())
                    && !TextUtils.isEmpty(item.getLocalPath())) { target = item; break; }
        }
        if (target == null && TextUtils.isEmpty(originUrl)) {
            for (Item item : registry.getItems()) {
                if (config.getAbsolutePath().equals(item.getLocalPath())) { target = item; break; }
            }
        }
        boolean isNew = target == null;
        if (isNew) {
            target = newItem();
            registry.getItems().add(target);
        }
        target.setType("URL");
        // 更新已有包不覆盖名称/别名：改别名后更新仍是同一个包，
        // 显示名只在新建登记时取本次传入名
        if (isNew || TextUtils.isEmpty(target.getName())) {
            target.setName(resolveName(name, stripExtension(config.getParentFile() == null ? config.getName() : config.getParentFile().getName())));
        }
        target.setFile(config.getName());
        target.setLocalPath(config.getAbsolutePath());
        target.setUrl("");
        target.setOrigin(originUrl);
        target.setGroup("localize");
        target.setProxy(proxy);
        target.setEnabled(true);
        target.setOffline(false);
        for (Item item : registry.getItems()) {
            if (item != target && !TextUtils.isEmpty(originUrl) && originUrl.equals(item.getUrl())) item.setEnabled(false);
        }
        save(registry);
        return target;
    }

    /** 已本地化条目（本地包带清单），供更新/体检。 */
    public static List<Item> localizedItems() {
        List<Item> items = new ArrayList<>();
        for (Item item : load().getItems()) {
            if (!TextUtils.isEmpty(item.getLocalPath())
                    && Localizer.hasManifest(new File(item.getLocalPath()).getParentFile())) items.add(item);
        }
        return items;
    }

    /** 增量更新本地化包（只下变化文件，引擎内复用未变文件）。同步网络操作。 */
    public static int updateLocalized(String id) throws Exception {
        Item item = findItem(id);
        if (item == null || TextUtils.isEmpty(item.getOrigin())) throw new IllegalArgumentException("没有原始接口地址，无法更新");
        // 传登记的包目录：身份绑 origin/包目录，别名怎么改都更新同一个包
        File preferred = TextUtils.isEmpty(item.getLocalPath()) ? null
                : new File(item.getLocalPath()).getParentFile();
        Localizer.Result result = Localizer.localize(item.getDisplayName(), item.getOrigin(),
                item.isProxy(), null, preferred);
        registerLocalized(item.getDisplayName(), result.configFile, item.getOrigin(), item.isProxy());
        return result.files;
    }

    /** 本地包体检补全：按清单查缺失/校验不符并补下。同步网络操作。 */
    public static Localizer.RepairResult checkLocalized(String id) throws Exception {
        Item item = findItem(id);
        if (item == null || TextUtils.isEmpty(item.getLocalPath())) throw new IllegalArgumentException("不是本地化包");
        return Localizer.checkAndRepair(new File(item.getLocalPath()).getParentFile(), item.isProxy(), null);
    }

    /** 已登记的同源本地包目录（无则 null），供本地化原地更新。 */
    private static File localizedDirForOrigin(String origin) {
        if (TextUtils.isEmpty(origin)) return null;
        for (Item item : load().getItems()) {
            if (origin.equals(item.getOrigin()) && !TextUtils.isEmpty(item.getLocalPath())) {
                File parent = new File(item.getLocalPath()).getParentFile();
                if (parent != null && Localizer.hasManifest(parent)) return parent;
            }
        }
        return null;
    }

    private static void deleteLocalizedPackage(Item item, Registry registryAfterRemoval) {
        try {
            if (item == null || TextUtils.isEmpty(item.getLocalPath())) return;
            File parent = new File(item.getLocalPath()).getCanonicalFile().getParentFile();
            if (parent == null) return;
            // 历史同名冲突可能两个条目指向同一包目录：还有其它条目指向它
            // 时只删本条目登记，绝不连带删掉另一个源的包
            for (Item other : registryAfterRemoval.getItems()) {
                if (TextUtils.isEmpty(other.getLocalPath())) continue;
                File otherParent = new File(other.getLocalPath()).getCanonicalFile().getParentFile();
                if (parent.equals(otherParent)) {
                    SpiderDebug.log("py-source", "localized package shared, keep files dir=%s", parent.getAbsolutePath());
                    return;
                }
            }
            // 只删带清单的包目录本身与它的 .backup，守卫在 Localizer.deletePackage
            Localizer.deletePackage(parent);
        } catch (Throwable e) {
            SpiderDebug.log("py-source", "delete localized package failed error=%s", e.toString());
        }
    }

    /** 本地化包目录（config 所在目录），不是本地化包返回 null。 */
    public static File localizedPackageDir(String id) {
        Item item = findItem(id);
        if (item == null || TextUtils.isEmpty(item.getLocalPath())) return null;
        File parent = new File(item.getLocalPath()).getParentFile();
        return parent != null && Localizer.hasManifest(parent) ? parent : null;
    }

    /** 导出本地化整包 zip 到 Download/影视/导出/。同步文件操作，放后台线程。 */
    public static File exportLocalized(String id) throws Exception {
        File dir = localizedPackageDir(id);
        if (dir == null) throw new IllegalArgumentException("不是本地化包");
        return Localizer.exportPackage(dir);
    }

    /** 回滚本地化包到上一版备份（与当前包互换）。同步文件操作，放后台线程。 */
    public static void rollbackLocalized(String id) throws Exception {
        File dir = localizedPackageDir(id);
        if (dir == null) throw new IllegalArgumentException("不是本地化包");
        Localizer.rollback(dir);
    }

    /**
     * 该本地化条目是否为当前接口：以实际加载的配置为准（VodConfig 当前
     * config 地址就是该包 config 且未激活脚本源），不看登记的
     * currentInterfaceId——用户从设置切到其它源后 ✓ 应消失、可重新设为当前，
     * 登记 id 只作删除清理/回退记录。
     */
    public static boolean isLocalizedCurrent(String id) {
        Item item = findItem(id);
        if (item == null || TextUtils.isEmpty(item.getLocalPath())) return false;
        return isActualConfigUrl("file://" + item.getLocalPath());
    }

    /** 地址是否为实际当前配置（脚本源激活时当前源是脚本，不是配置包）。 */
    private static boolean isActualConfigUrl(String url) {
        if (TextUtils.isEmpty(url) || !url.equals(safeConfigUrl())) return false;
        try {
            return !VodConfig.get().isScriptSource();
        } catch (Throwable e) {
            return true;
        }
    }

    // ---------------------------------------------------------------- 编辑条目/代码

    /** 编辑条目用的站点 JSON 全文（照 OK：key/name/type/api/ext/proxy/searchable/changeable/quickSearch）。 */
    public static String entryJson(String id) {
        Item item = findItem(id);
        if (item == null) return "{}";
        JsonObject object = new JsonObject();
        object.addProperty("key", item.getKey());
        object.addProperty("name", item.getDisplayName());
        object.addProperty("type", "URL".equals(item.getType()) ? 0 : 3);
        String api;
        if (item.isUrl()) api = item.getUrl();
        else if (!TextUtils.isEmpty(item.getLocalPath())) api = "file://" + item.getLocalPath();
        else if ("HTML".equals(item.getType())) api = "csp_Builtin";
        else api = "file://" + new File(new File(dir(), item.getId()), item.getFile()).getAbsolutePath();
        object.addProperty("api", api);
        object.addProperty("ext", item.getExt());
        object.addProperty("proxy", item.isProxy() ? "1" : "");
        object.addProperty("searchable", item.getSearchable());
        object.addProperty("changeable", item.getChangeable());
        object.addProperty("quickSearch", item.getQuickSearch());
        return new com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(object);
    }

    /**
     * 保存编辑条目 JSON：校验合法性后写回登记。api 改成远程地址则变远程条目，
     * 改成本地路径则指向该文件；成人内容不拦截保存，但加载时仍被成人过滤隐藏，不绕过。
     */
    public static void applyEntryJson(String id, String json) {
        JsonObject object;
        try {
            object = JsonParser.parseString(json == null ? "" : json).getAsJsonObject();
        } catch (Throwable e) {
            throw new IllegalArgumentException("代码不是有效的 JSON");
        }
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_not_found));
        String key = stringOf(object, "key");
        if (!TextUtils.isEmpty(key)) {
            for (Item other : registry.getItems()) {
                if (other != item && key.equals(other.getKey())) throw new IllegalArgumentException("key 已被其它条目使用");
            }
            item.setKey(key);
        }
        String name = stringOf(object, "name");
        if (!TextUtils.isEmpty(name)) { item.setName(name); item.setAlias(""); }
        if (object.has("ext")) item.setExt(object.get("ext").isJsonPrimitive() ? object.get("ext").getAsString() : object.get("ext").toString());
        if (object.has("proxy")) {
            String proxy = stringOf(object, "proxy");
            item.setProxy("1".equals(proxy) || "true".equalsIgnoreCase(proxy));
        }
        if (object.has("searchable")) item.setSearchable(intOf(object, "searchable", item.getSearchable()));
        if (object.has("changeable")) item.setChangeable(intOf(object, "changeable", item.getChangeable()));
        if (object.has("quickSearch")) item.setQuickSearch(intOf(object, "quickSearch", item.getQuickSearch()));
        String api = stringOf(object, "api");
        if (!TextUtils.isEmpty(api) && !"csp_Builtin".equals(api)) {
            if (isHttpUrl(api)) {
                for (Item other : registry.getItems()) {
                    if (other != item && api.equals(other.getUrl())) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_url_exists));
                }
                item.setUrl(api);
                item.setLocalPath("");
                String type = typeFromName(urlPath(api));
                item.setType(type == null ? "URL" : type);
            } else {
                String path = api.startsWith("file://") ? api.substring("file://".length()) : api;
                File file = new File(path);
                item.setUrl("");
                item.setLocalPath(file.getAbsolutePath());
                item.setFile(file.getName());
                String type = typeFromName(file.getName());
                if (type != null) item.setType(type);
            }
        }
        save(registry);
    }

    private static String stringOf(JsonObject object, String field) {
        try {
            return object.has(field) && object.get(field).isJsonPrimitive() ? object.get(field).getAsString().trim() : "";
        } catch (Throwable e) {
            return "";
        }
    }

    private static int intOf(JsonObject object, String field, int fallback) {
        try {
            return object.has(field) ? object.get(field).getAsInt() : fallback;
        } catch (Throwable e) {
            return fallback;
        }
    }

    /** 查看代码保存：本地条目写回副本文件；远程条目落地为本地副本并停用远程。 */
    public static void saveScriptCode(String id, String code) {
        ensureFileAccess();
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_not_found));
        byte[] data = (code == null ? "" : code).getBytes(StandardCharsets.UTF_8);
        if (item.isUrl()) {
            String fileName = sanitizeFileName(fileNameFromUrl(item.getUrl()), item.getType());
            File target = new File(new File(dir(), item.getId()), fileName);
            Path.write(target, data);
            item.setFile(fileName);
            item.setOrigin(item.getUrl());
            item.setUrl("");
            item.setLocalPath("");
            item.setEnabled(true);
            item.setOffline(false);
        } else if (!TextUtils.isEmpty(item.getLocalPath())) {
            Path.write(new File(item.getLocalPath()), data);
        } else {
            Path.write(new File(new File(dir(), item.getId()), item.getFile()), data);
        }
        save(registry);
    }

    private static int downloadAndRegister(String name, String url, boolean proxy) throws Exception {
        ensureFileAccess();
        byte[] data = ScriptDownloader.download(url, proxy, MAX_DOWNLOAD_SIZE);
        String fileName = fileNameFromUrl(url);
        if (ScriptArchive.isArchive(fileName)) {
            File tempZip = new File(dir(), "tmp_dl_" + System.currentTimeMillis() + "_" + sanitizeFileName(fileName, "URL").replace(".json", ".zip"));
            try {
                Path.write(tempZip, data);
                return importArchive(tempZip, url, stripExtension(fileName));
            } finally {
                tempZip.delete();
            }
        }
        String type = typeFromName(fileName);
        if (type == null) {
            // 无后缀的接口地址按 JSON 接口文件落地，登记为本地源接口。
            type = "URL";
            fileName = sanitizeFileName(stripExtension(fileName), type);
        }
        if (data.length > MAX_FILE_SIZE) throw new IllegalStateException("文件过大，已取消本地化");
        File temp = new File(dir(), "tmp_dl_" + System.currentTimeMillis());
        try {
            File file = new File(temp, fileName);
            Path.write(file, data);
            Item item = importLocal(file, name, type, "local:" + stripExtension(fileName), url);
            Registry registry = load();
            Item saved = registry.find(item.getId());
            if (saved != null) {
                saved.setProxy(proxy);
                save(registry);
            }
            return 1;
        } finally {
            Path.clear(temp);
        }
    }

    /** 远程条目（可本地化），按登记顺序。 */
    public static List<Item> remoteItems() {
        List<Item> items = new ArrayList<>();
        for (Item item : load().getItems()) if (item.isUrl()) items.add(item);
        return items;
    }

    // ---------------------------------------------------------------- 目录与扫描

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

    /** 扫描默认目录+添加文件夹 + 已登记条目，合并成脚本卡片列表（已弃的不再出现）。 */
    public static List<ScriptEntry> listScripts() {
        Registry registry = load();
        Set<String> discarded = new HashSet<>(registry.getDiscarded());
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
                if (discarded.contains(file.getAbsolutePath())) continue;
                Item item = null;
                for (Item candidate : registry.getItems()) {
                    if (file.getAbsolutePath().equals(candidate.getSource())) { item = candidate; break; }
                }
                if (item != null) matchedSources.add(item.getId());
                entries.add(new ScriptEntry(file.getName(), file.getAbsolutePath(), type,
                        item != null && item.isEnabled() && !item.isOffline(), item == null ? null : item.getId(),
                        item == null ? "" : item.getAlias(), item != null && item.isProxy(),
                        item != null && item.isOffline(), item == null ? "" : item.getGroup()));
            }
        }
        for (Item item : registry.getItems()) {
            if (matchedSources.contains(item.getId())) continue;
            if (discarded.contains(discardKey(item))) continue;
            String label = item.isUrl() ? item.getUrl() : item.getFile();
            entries.add(new ScriptEntry(item.getName() + "[" + item.getType().toLowerCase(Locale.ROOT) + "]", label,
                    item.getType(), item.isEnabled() && !item.isOffline(), item.getId(),
                    item.getAlias(), item.isProxy(), item.isOffline(), item.getGroup()));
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

    private static String typeFromName(String name) {
        String type = scriptType(name);
        if (type != null) return type;
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".json") || lower.endsWith(".txt")) return "URL";
        return null;
    }

    /** 勾选启用/停用：已登记条目改 enabled（启用同时上线）；扫描到的文件首次勾选即导入并启用。 */
    public static void setScriptEnabled(ScriptEntry entry, boolean enabled) {
        if (entry == null) return;
        if (entry.getItemId() != null) {
            Registry registry = load();
            Item item = registry.find(entry.getItemId());
            // 登记已被删/弃时旧卡片点击不能静默无反应：抛错让界面提示并刷新列表
            if (item == null) throw new IllegalArgumentException(App.get().getString(R.string.setting_py_source_not_found));
            item.setEnabled(enabled);
            if (enabled) item.setOffline(false);
            save(registry);
        } else if (enabled) {
            String type = scriptType(entry.getPath());
            if (type == null) throw new IllegalArgumentException(App.get().getString(R.string.script_type_unsupported));
            importLocal(new File(entry.getPath()), null, type, null, null);
        }
    }

    /** 批量启用/停用，单个失败跳过。@return 成功条数 */
    public static int setScriptsEnabled(List<ScriptEntry> entries, boolean enabled) {
        int count = 0;
        for (ScriptEntry entry : entries) {
            try {
                setScriptEnabled(entry, enabled);
                count++;
            } catch (Throwable e) {
                SpiderDebug.log("py-source", "batch enable skipped name=%s error=%s", entry.getName(), e.toString());
            }
        }
        return count;
    }

    /**
     * 弃：移除登记并加入防重扫黑名单，文件本身保留；重置后恢复显示。
     * 纯扫描文件只加黑名单。已登记条目的本地副本也保留（只是不再登记）。
     */
    public static void discardScript(ScriptEntry entry) {
        if (entry == null) return;
        Registry registry = load();
        if (entry.getItemId() != null) {
            Item item = registry.find(entry.getItemId());
            if (item != null) {
                addDiscarded(registry, discardKey(item));
                if (!TextUtils.isEmpty(item.getSource())) addDiscarded(registry, item.getSource());
                registry.getItems().remove(item);
            }
        } else {
            addDiscarded(registry, entry.getPath());
        }
        save(registry);
    }

    public static int discardScripts(List<ScriptEntry> entries) {
        int count = 0;
        for (ScriptEntry entry : entries) {
            try {
                discardScript(entry);
                count++;
            } catch (Throwable e) {
                SpiderDebug.log("py-source", "discard skipped name=%s error=%s", entry.getName(), e.toString());
            }
        }
        return count;
    }

    private static String discardKey(Item item) {
        return item.isUrl() ? item.getUrl() : new File(new File(dir(), item.getId()), item.getFile()).getAbsolutePath();
    }

    private static void addDiscarded(Registry registry, String key) {
        if (!TextUtils.isEmpty(key) && !registry.getDiscarded().contains(key)) registry.getDiscarded().add(key);
    }

    public static int discardedCount() {
        return load().getDiscarded().size();
    }

    /** 重置：清空防重扫黑名单，被弃的脚本/接口重新出现在列表里。 */
    public static void resetDiscarded() {
        Registry registry = load();
        if (registry.getDiscarded().isEmpty()) return;
        registry.getDiscarded().clear();
        save(registry);
    }

    /** 长按删除：已登记条目删 registry+副本；纯扫描文件删原文件（只限脚本目录内）。 */
    public static void deleteScript(ScriptEntry entry) {
        if (entry == null) return;
        if (entry.getItemId() != null) { delete(entry.getItemId()); return; }
        deleteScannedFile(entry.getPath());
    }

    /** 删（连文件）：登记、本地副本、脚本目录内的源文件一起删；URL 型只删登记。 */
    public static void deleteScriptWithFile(ScriptEntry entry) {
        if (entry == null) return;
        if (entry.getItemId() != null) {
            Item item = load().find(entry.getItemId());
            String source = item == null ? "" : item.getSource();
            delete(entry.getItemId());
            if (!TextUtils.isEmpty(source)) deleteScannedFile(source);
        } else {
            deleteScannedFile(entry.getPath());
        }
    }

    public static int deleteScriptsWithFile(List<ScriptEntry> entries) {
        int count = 0;
        for (ScriptEntry entry : entries) {
            try {
                deleteScriptWithFile(entry);
                count++;
            } catch (Throwable e) {
                SpiderDebug.log("py-source", "delete skipped name=%s error=%s", entry.getName(), e.toString());
            }
        }
        return count;
    }

    private static void deleteScannedFile(String path) {
        try {
            File target = new File(path).getCanonicalFile();
            for (File dir : scriptDirs()) {
                String root = dir.getCanonicalPath();
                if (target.getCanonicalPath().startsWith(root + File.separator) && target.isFile()) { target.delete(); return; }
            }
        } catch (Throwable e) {
            SpiderDebug.log("py-source", "delete script failed error=%s", e.toString());
        }
    }

    /** 文件夹整组启用/停用：里面全部脚本（PY/JS/HTML）各生成站点；停用则整组停用。 */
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
            if (!file.isFile() || scriptType(file.getName()) == null) continue;
            try {
                Item existing = null;
                for (Item item : load().getItems()) if (file.getAbsolutePath().equals(item.getSource())) { existing = item; break; }
                if (existing != null) {
                    Registry registry = load();
                    Item item = registry.find(existing.getId());
                    if (item != null) { item.setEnabled(true); item.setOffline(false); item.setGroup(group); save(registry); }
                } else {
                    Item item = importLocal(file, null, scriptType(file.getName()), group, null);
                    Registry registry = load();
                    Item saved = registry.find(item.getId());
                    if (saved != null && !group.equals(saved.getGroup())) { saved.setGroup(group); save(registry); }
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
            if (!file.isFile() || scriptType(file.getName()) == null) continue;
            any = true;
            Item matched = null;
            for (Item item : items) if (file.getAbsolutePath().equals(item.getSource())) { matched = item; break; }
            // 组内全部脚本都已导入（属本组）且 enabled 才算启用，半启用不显示勾选
            if (matched == null || !group.equals(matched.getGroup()) || !matched.isEnabled() || matched.isOffline()) return false;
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

    // ---------------------------------------------------------------- 接口管理

    /** 已登记脚本源列表：脚本源（全部脚本）+ 每个文件夹 + 每个 URL/本地接口条目。 */
    public static List<InterfaceEntry> listInterfaces() {
        Registry registry = load();
        List<InterfaceEntry> entries = new ArrayList<>();
        List<Item> scripts = new ArrayList<>();
        for (Item item : registry.getItems()) if (!"URL".equals(item.getType())) scripts.add(item);
        long enabled = scripts.stream().filter(Item::isSiteEnabled).count();
        Meta scriptMeta = registry.getMeta(SCRIPT_INTERFACE_ID);
        entries.add(new InterfaceEntry(SCRIPT_INTERFACE_ID, "SCRIPT",
                TextUtils.isEmpty(scriptMeta.getAlias()) ? "脚本源" : scriptMeta.getAlias(),
                "已启用 " + enabled + " / 共 " + scripts.size() + " 个脚本",
                SCRIPT_INTERFACE_ID.equals(registry.getCurrentInterface()) && isSourceActive(),
                scriptMeta.isOffline(), null, null, false));
        for (File dir : scriptDirs()) {
            String id = "folder:" + dir.getAbsolutePath();
            Meta meta = registry.getMeta(id);
            boolean isDefault = dir.equals(defaultDir());
            String name = TextUtils.isEmpty(meta.getAlias())
                    ? (isDefault ? App.get().getString(R.string.script_default_dir) : dir.getName()) : meta.getAlias();
            entries.add(new InterfaceEntry(id, "FOLDER", name,
                    dir.getAbsolutePath() + "（" + folderScriptCount(dir) + " 个脚本）",
                    id.equals(registry.getCurrentInterface()) && isSourceActive(),
                    meta.isOffline(), null, dir.getAbsolutePath(), false));
        }
        for (Item item : registry.getItems()) {
            if (!"URL".equals(item.getType())) continue;
            String detail = item.isUrl() ? item.getUrl() : (!TextUtils.isEmpty(item.getLocalPath()) ? item.getLocalPath() : item.getFile());
            // 与 isLocalizedCurrent 同口径：实际当前配置才算当前，从设置切走后
            // 登记的 currentInterfaceId 不再让旧行残留 ✓
            boolean current = item.isUrl() ? isActualConfigUrl(item.getUrl())
                    : isActualConfigUrl(!TextUtils.isEmpty(item.getLocalPath())
                    ? "file://" + item.getLocalPath()
                    : "file://" + DIR + "/" + item.getId() + "/" + item.getFile());
            entries.add(new InterfaceEntry(item.getId(), item.isUrl() ? "URL" : "LOCAL",
                    item.getDisplayName(), detail, current, item.isOffline(), item.getId(), null, item.isProxy()));
        }
        return entries;
    }

    private static String safeConfigUrl() {
        try {
            return VodConfig.getUrl() == null ? "" : VodConfig.getUrl();
        } catch (Throwable e) {
            return "";
        }
    }

    /** 接口条目的可加载地址：URL 型给远程地址，本地接口给 file:// 包内路径，其余为空。 */
    public static String interfaceUrl(InterfaceEntry entry) {
        if (entry == null || entry.getItemId() == null) return "";
        Item item = load().find(entry.getItemId());
        if (item == null) return "";
        if (item.isUrl()) return item.getUrl();
        if (!TextUtils.isEmpty(item.getLocalPath())) return "file://" + item.getLocalPath();
        return "file://" + DIR + "/" + item.getId() + "/" + item.getFile();
    }

    public static void setInterfaceAlias(String interfaceId, String alias) {
        Registry registry = load();
        Item item = registry.find(interfaceId);
        if (item != null) {
            item.setAlias(alias == null ? "" : alias.trim());
        } else {
            registry.meta(interfaceId).setAlias(alias == null ? "" : alias.trim());
        }
        save(registry);
    }

    /** 下线/上线：下线后该源不参与加载（脚本停用、接口标记下线），上线恢复标记。 */
    public static void setInterfaceOffline(String interfaceId, boolean offline) {
        Registry registry = load();
        Item item = registry.find(interfaceId);
        if (item != null) {
            item.setOffline(offline);
            if (offline) item.setEnabled(false);
            save(registry);
            return;
        }
        registry.meta(interfaceId).setOffline(offline);
        save(registry);
        if (offline && interfaceId != null && interfaceId.startsWith("folder:")) {
            File dir = new File(interfaceId.substring("folder:".length()));
            if (dir.isDirectory()) setFolderEnabled(dir, false);
        }
        if (offline && SCRIPT_INTERFACE_ID.equals(interfaceId)) setSourceActive(false);
    }

    public static String currentInterfaceId() {
        return load().getCurrentInterface();
    }

    /** 设为当前时记录：当前接口 + 切换前的配置源（下线时可恢复）。 */
    public static void markCurrentInterface(String interfaceId, String previousConfigUrl, String previousConfigName) {
        Registry registry = load();
        if (!TextUtils.isEmpty(previousConfigUrl) && !previousConfigUrl.equals(interfaceUrlById(interfaceId))) {
            registry.setPreviousConfigUrl(previousConfigUrl);
            registry.setPreviousConfigName(previousConfigName == null ? "" : previousConfigName);
        }
        registry.setCurrentInterface(interfaceId == null ? "" : interfaceId);
        save(registry);
    }

    private static String interfaceUrlById(String interfaceId) {
        for (InterfaceEntry entry : listInterfaces()) {
            if (entry.getId().equals(interfaceId)) return interfaceUrl(entry);
        }
        return "";
    }

    public static String previousConfigUrl() {
        return load().getPreviousConfigUrl();
    }

    public static String previousConfigName() {
        return load().getPreviousConfigName();
    }

    public static class InterfaceEntry {
        private final String id;
        private final String kind;
        private final String name;
        private final String detail;
        private final boolean current;
        private final boolean offline;
        private final String itemId;
        private final String folderPath;
        private final boolean proxy;

        public InterfaceEntry(String id, String kind, String name, String detail, boolean current,
                              boolean offline, String itemId, String folderPath, boolean proxy) {
            this.id = id; this.kind = kind; this.name = name; this.detail = detail;
            this.current = current; this.offline = offline; this.itemId = itemId;
            this.folderPath = folderPath; this.proxy = proxy;
        }

        public String getId() { return id; }
        public String getKind() { return kind; }
        public String getName() { return name; }
        public String getDetail() { return detail; }
        public boolean isCurrent() { return current; }
        public boolean isOffline() { return offline; }
        public String getItemId() { return itemId; }
        public String getFolderPath() { return folderPath; }
        public boolean isProxy() { return proxy; }
    }

    // ---------------------------------------------------------------- 站点管理

    /** 脚本站点条目（全部已登记脚本，含停用），按排序值排列。 */
    public static List<Item> scriptSiteItems() {
        List<Item> items = new ArrayList<>();
        for (Item item : load().getItems()) if (!"URL".equals(item.getType())) items.add(item);
        items.sort(Comparator.comparingInt(Item::getSort).thenComparing(Item::getDisplayName, String.CASE_INSENSITIVE_ORDER));
        return items;
    }

    /** 按 id 取已登记条目（编辑条目预填用），没有返回 null。 */
    public static Item findItem(String id) {
        return id == null ? null : load().find(id);
    }

    /** 编辑条目：显示名称（别名，清空恢复原名）/ ext / 代理，落盘。 */
    public static void updateItem(String id, String alias, String ext, boolean proxy) {
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) return;
        item.setAlias(alias == null ? "" : alias.trim());
        item.setExt(ext);
        item.setProxy(proxy);
        save(registry);
    }

    public static void setItemEnabled(String id, boolean enabled) {
        Registry registry = load();
        Item item = registry.find(id);
        if (item == null) return;
        item.setEnabled(enabled);
        if (enabled) item.setOffline(false);
        save(registry);
    }

    /** 脚本站点上下移动一位，排序值落盘，sites() 按此顺序返回。 */
    public static void moveItem(String id, int delta) {
        Registry registry = load();
        List<Item> items = new ArrayList<>();
        for (Item item : registry.getItems()) if (!"URL".equals(item.getType())) items.add(item);
        items.sort(Comparator.comparingInt(Item::getSort).thenComparing(Item::getDisplayName, String.CASE_INSENSITIVE_ORDER));
        int index = -1;
        for (int i = 0; i < items.size(); i++) if (items.get(i).getId().equals(id)) index = i;
        int target = index + delta;
        if (index < 0 || target < 0 || target >= items.size()) return;
        Item moved = items.remove(index);
        items.add(target, moved);
        for (int i = 0; i < items.size(); i++) items.get(i).setSort(i);
        save(registry);
    }

    /** 配置源站点是否被站点管理停用（按配置地址+站点 key 记）。 */
    public static boolean isConfigSiteDisabled(String configUrl, String siteKey) {
        SitePref pref = load().getSitePrefs().get(sitePrefKey(configUrl, siteKey));
        return pref != null && pref.isDisabled();
    }

    public static void setConfigSiteDisabled(String configUrl, String siteKey, boolean disabled) {
        Registry registry = load();
        registry.sitePref(sitePrefKey(configUrl, siteKey)).setDisabled(disabled);
        save(registry);
    }

    /** 配置源站点上下移动一位：把当前顺序整体落盘为排序值。 */
    public static void moveConfigSite(String configUrl, List<String> orderedKeys, String siteKey, int delta) {
        List<String> keys = new ArrayList<>(orderedKeys);
        int index = keys.indexOf(siteKey);
        int target = index + delta;
        if (index < 0 || target < 0 || target >= keys.size()) return;
        keys.remove(index);
        keys.add(target, siteKey);
        Registry registry = load();
        for (int i = 0; i < keys.size(); i++) registry.sitePref(sitePrefKey(configUrl, keys.get(i))).setSort(i);
        save(registry);
    }

    private static String sitePrefKey(String configUrl, String siteKey) {
        return (configUrl == null ? "" : configUrl) + "\n" + (siteKey == null ? "" : siteKey);
    }

    /** 把站点管理的启停/排序应用到配置源站点列表（停用=hide，排序=原地重排）。 */
    public static void applyConfigSitePrefs(String configUrl, List<Site> sites) {
        applyConfigSitePrefs(load(), configUrl, sites);
    }

    private static void applyConfigSitePrefs(Registry registry, String configUrl, List<Site> sites) {
        if (sites == null || sites.isEmpty() || TextUtils.isEmpty(configUrl)) return;
        Map<String, SitePref> prefs = registry.getSitePrefs();
        if (prefs.isEmpty()) return;
        boolean anySort = false;
        for (Site site : sites) {
            SitePref pref = prefs.get(sitePrefKey(configUrl, site.getKey()));
            if (pref == null) continue;
            if (pref.isDisabled()) site.setHide(1);
            else if (site.getHide() == 1 && pref.hasDisabledMark()) site.setHide(0);
            if (pref.getSort() != null) anySort = true;
        }
        if (anySort) {
            sites.sort(Comparator.comparingInt(site -> {
                SitePref pref = prefs.get(sitePrefKey(configUrl, site.getKey()));
                return pref == null || pref.getSort() == null ? Integer.MAX_VALUE : pref.getSort();
            }));
        }
    }

    public static class ScriptEntry {
        private final String name;
        private final String path;
        private final String type;
        private final boolean enabled;
        private final String itemId;
        private final String alias;
        private final boolean proxy;
        private final boolean offline;
        private final String group;

        public ScriptEntry(String name, String path, String type, boolean enabled, String itemId) {
            this(name, path, type, enabled, itemId, "", false, false, "");
        }

        public ScriptEntry(String name, String path, String type, boolean enabled, String itemId,
                           String alias, boolean proxy, boolean offline, String group) {
            this.name = name; this.path = path; this.type = type; this.enabled = enabled; this.itemId = itemId;
            this.alias = alias == null ? "" : alias; this.proxy = proxy; this.offline = offline;
            this.group = group == null ? "" : group;
        }

        public String getName() { return name; }
        public String getDisplayName() { return TextUtils.isEmpty(alias) ? name : alias; }
        public String getPath() { return path; }
        public String getType() { return type; }
        public boolean isEnabled() { return enabled; }
        public String getItemId() { return itemId; }
        public String getAlias() { return alias; }
        public boolean isProxy() { return proxy; }
        public boolean isOffline() { return offline; }
        public String getGroup() { return group; }
        /** 批量选择用的稳定键。 */
        public String selectKey() { return itemId != null ? "item:" + itemId : "path:" + path; }
    }

    public static boolean isPyUrl(String url) {
        return isHttpUrl(url) && urlPath(url).toLowerCase(Locale.ROOT).endsWith(".py");
    }

    public static boolean isHttpUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        try {
            Uri uri = Uri.parse(url.trim());
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && !TextUtils.isEmpty(uri.getHost());
        } catch (Throwable e) {
            return false;
        }
    }

    private static String urlPath(String url) {
        try {
            String path = Uri.parse(url.trim()).getPath();
            return path == null ? "" : path;
        } catch (Throwable e) {
            return "";
        }
    }

    private static String fileNameFromUrl(String url) {
        try {
            String segment = Uri.parse(url.trim()).getLastPathSegment();
            if (!TextUtils.isEmpty(segment)) return segment;
        } catch (Throwable ignored) {
        }
        return "interface.json";
    }

    public static String defaultNameFromUrl(String url) {
        String name = stripExtension(fileNameFromUrl(url));
        return TextUtils.isEmpty(name) ? "脚本" : name;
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

    private static String stripExtension(String fileName) {
        String value = fileName == null ? "" : fileName.trim();
        int dot = value.lastIndexOf('.');
        if (dot > 0) value = value.substring(0, dot);
        return value;
    }

    private static String sanitizeFileName(String fileName, String type) {
        String value = fileName == null ? "" : fileName.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        if (value.isEmpty()) value = "script";
        String ext = "PY".equals(type) ? ".py" : "JS".equals(type) ? ".js" : "HTML".equals(type) ? ".html" : ".json";
        if (!value.toLowerCase(Locale.ROOT).endsWith(ext)
                && !("HTML".equals(type) && value.toLowerCase(Locale.ROOT).endsWith(".htm"))) value = value + ext;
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

    /** 接口元信息（脚本源/文件夹的别名与下线状态）。 */
    public static class Meta {
        @SerializedName("alias")
        private String alias;
        @SerializedName("offline")
        private Boolean offline;

        public String getAlias() { return TextUtils.isEmpty(alias) ? "" : alias.trim(); }
        public void setAlias(String alias) { this.alias = alias; }
        public boolean isOffline() { return offline != null && offline; }
        public void setOffline(boolean offline) { this.offline = offline; }
    }

    /** 配置源站点的启停/排序偏好。 */
    public static class SitePref {
        @SerializedName("disabled")
        private Boolean disabled;
        @SerializedName("sort")
        private Integer sort;

        public boolean isDisabled() { return disabled != null && disabled; }
        public boolean hasDisabledMark() { return disabled != null; }
        public void setDisabled(boolean disabled) { this.disabled = disabled; }
        public Integer getSort() { return sort; }
        public void setSort(Integer sort) { this.sort = sort; }
    }

    public static class Registry {

        @SerializedName("items")
        private List<Item> items;
        @SerializedName("folders")
        private List<String> folders;
        @SerializedName("discarded")
        private List<String> discarded;
        @SerializedName("metas")
        private Map<String, Meta> metas;
        @SerializedName("sitePrefs")
        private Map<String, SitePref> sitePrefs;
        @SerializedName("currentInterface")
        private String currentInterface;
        @SerializedName("previousConfigUrl")
        private String previousConfigUrl;
        @SerializedName("previousConfigName")
        private String previousConfigName;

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
            if (folders == null) folders = new ArrayList<>();
            if (discarded == null) discarded = new ArrayList<>();
            if (metas == null) metas = new LinkedHashMap<>();
            if (sitePrefs == null) sitePrefs = new LinkedHashMap<>();
            return this;
        }

        public List<String> getFolders() {
            if (folders == null) folders = new ArrayList<>();
            return folders;
        }

        public List<String> getDiscarded() {
            if (discarded == null) discarded = new ArrayList<>();
            return discarded;
        }

        public Meta getMeta(String id) {
            Meta meta = metas == null ? null : metas.get(id);
            return meta == null ? new Meta() : meta;
        }

        public Meta meta(String id) {
            if (metas == null) metas = new LinkedHashMap<>();
            return metas.computeIfAbsent(id, key -> new Meta());
        }

        public Map<String, SitePref> getSitePrefs() {
            if (sitePrefs == null) sitePrefs = new LinkedHashMap<>();
            return sitePrefs;
        }

        public SitePref sitePref(String key) {
            return getSitePrefs().computeIfAbsent(key, k -> new SitePref());
        }

        public String getCurrentInterface() { return TextUtils.isEmpty(currentInterface) ? "" : currentInterface; }
        public void setCurrentInterface(String currentInterface) { this.currentInterface = currentInterface; }
        public String getPreviousConfigUrl() { return TextUtils.isEmpty(previousConfigUrl) ? "" : previousConfigUrl; }
        public void setPreviousConfigUrl(String previousConfigUrl) { this.previousConfigUrl = previousConfigUrl; }
        public String getPreviousConfigName() { return TextUtils.isEmpty(previousConfigName) ? "" : previousConfigName; }
        public void setPreviousConfigName(String previousConfigName) { this.previousConfigName = previousConfigName; }

        public List<Item> getItems() {
            if (items == null) items = new ArrayList<>();
            return items;
        }

        public Item find(String id) {
            if (id == null) return null;
            for (Item item : getItems()) if (item.getId().equals(id)) return item;
            return null;
        }

        public List<Site> sites() {
            List<Item> enabled = new ArrayList<>();
            for (Item item : getItems()) if (item.isSiteEnabled()) enabled.add(item);
            enabled.sort(Comparator.comparingInt(Item::getSort)
                    .thenComparing(Item::getDisplayName, String.CASE_INSENSITIVE_ORDER));
            List<Site> sites = new ArrayList<>();
            for (Item item : enabled) {
                Site site = item.site();
                if (!site.isEmpty()) sites.add(site);
            }
            return sites;
        }
    }

    public static class Item {

        @SerializedName("id")
        private String id;
        @SerializedName("key")
        private String key;
        @SerializedName("name")
        private String name;
        @SerializedName("alias")
        private String alias;
        @SerializedName("type")
        private String type;
        @SerializedName("url")
        private String url;
        @SerializedName("file")
        private String file;
        @SerializedName("ext")
        private String ext;
        @SerializedName("enabled")
        private Boolean enabled;
        @SerializedName("offline")
        private Boolean offline;
        @SerializedName("proxy")
        private Boolean proxy;
        @SerializedName("sort")
        private Integer sort;
        @SerializedName("source")
        private String source;
        @SerializedName("group")
        private String group;
        @SerializedName("origin")
        private String origin;
        @SerializedName("localPath")
        private String localPath;
        @SerializedName("searchable")
        private Integer searchable;
        @SerializedName("changeable")
        private Integer changeable;
        @SerializedName("quickSearch")
        private Integer quickSearch;

        public void normalize() {
            if (TextUtils.isEmpty(id)) id = "py_" + Math.abs(Objects.hash(getUrl(), getFile(), getName()));
            if (TextUtils.isEmpty(key)) key = PREFIX + id;
            if (TextUtils.isEmpty(type)) {
                String inferred = typeFromName(isUrl() ? urlPath(getUrl()) : getFile());
                type = inferred == null ? (isUrl() ? "URL" : "PY") : inferred;
            }
            type = type.trim().toUpperCase(Locale.ROOT);
        }

        public boolean isValid() {
            normalize();
            if (isUrl()) {
                if (!isHttpUrl(getUrl())) return false;
                return !"PY".equals(type) || isPyUrl(getUrl());
            }
            if (!TextUtils.isEmpty(getLocalPath())) return new File(getLocalPath()).getName().length() > 0;
            String lower = getFile().toLowerCase(Locale.ROOT);
            return switch (type) {
                case "JS" -> lower.endsWith(".js");
                case "HTML" -> lower.endsWith(".html") || lower.endsWith(".htm");
                case "URL" -> lower.endsWith(".json") || lower.endsWith(".txt");
                default -> lower.endsWith(".py");
            };
        }

        public boolean isUrl() {
            return !TextUtils.isEmpty(url);
        }

        /** 是否作为站点启用（URL 型接口不生成站点，下线的不加载）。 */
        public boolean isSiteEnabled() {
            return isEnabled() && !isOffline() && !"URL".equals(getType());
        }

        public Site site() {
            normalize();
            if ("URL".equals(type)) return new Site();
            Site site = new Site();
            site.setKey(getKey());
            site.setName(getDisplayName());
            site.setType(3);
            if ("HTML".equals(type)) {
                // WebHome：内置蜘蛛 + homePage 页面，本地页面走本地服务器 file:// 转换。
                site.setApi("csp_Builtin");
                site.setHomePage(isUrl() ? getUrl()
                        : UrlUtil.convert("file://" + (!TextUtils.isEmpty(getLocalPath()) ? getLocalPath() : DIR + "/" + getId() + "/" + getFile())));
                site.setSearchable(searchable == null ? 0 : searchable);
                site.setQuickSearch(quickSearch == null ? 0 : quickSearch);
            } else {
                // PY/JS：api 含 .py 走 PyLoader，含 .js 走 JsLoader（drpy 引擎型同理，规则在 ext）。
                // 本地型 api 用副本的绝对路径，不依赖本地服务器。
                site.setApi(isUrl() ? getUrl()
                        : (!TextUtils.isEmpty(getLocalPath()) ? getLocalPath() : new File(new File(dir(), getId()), getFile()).getAbsolutePath()));
                site.setSearchable(searchable == null ? 1 : searchable);
                site.setQuickSearch(quickSearch == null ? 1 : quickSearch);
            }
            site.setExt(getExt());
            site.setHide(0);
            site.setChangeable(changeable == null ? 1 : changeable);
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
            return isUrl() ? defaultNameFromUrl(getUrl()) : stripExtension(getFile());
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getAlias() { return TextUtils.isEmpty(alias) ? "" : alias.trim(); }
        public void setAlias(String alias) { this.alias = alias; }
        public String getDisplayName() { return TextUtils.isEmpty(getAlias()) ? getName() : getAlias(); }

        public String getType() {
            normalize();
            return type;
        }

        public void setType(String type) { this.type = type; }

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
        public boolean isOffline() { return offline != null && offline; }
        public void setOffline(boolean offline) { this.offline = offline; }
        public boolean isProxy() { return proxy != null && proxy; }
        public void setProxy(boolean proxy) { this.proxy = proxy; }
        public int getSort() { return sort == null ? 0 : sort; }
        public void setSort(int sort) { this.sort = sort; }
        public String getSource() { return TextUtils.isEmpty(source) ? "" : source.trim(); }
        public void setSource(String source) { this.source = source; }
        public String getGroup() { return TextUtils.isEmpty(group) ? "" : group.trim(); }
        public void setGroup(String group) { this.group = group; }
        public String getOrigin() { return TextUtils.isEmpty(origin) ? "" : origin.trim(); }
        public void setOrigin(String origin) { this.origin = origin; }
        public String getLocalPath() { return TextUtils.isEmpty(localPath) ? "" : localPath.trim(); }
        public void setLocalPath(String localPath) { this.localPath = localPath; }
        public int getSearchable() { return searchable == null ? ("HTML".equals(getType()) ? 0 : 1) : searchable; }
        public void setSearchable(int searchable) { this.searchable = searchable; }
        public int getChangeable() { return changeable == null ? 1 : changeable; }
        public void setChangeable(int changeable) { this.changeable = changeable; }
        public int getQuickSearch() { return quickSearch == null ? ("HTML".equals(getType()) ? 0 : 1) : quickSearch; }
        public void setQuickSearch(int quickSearch) { this.quickSearch = quickSearch; }

        public String getExt() {
            return TextUtils.isEmpty(ext) ? "" : ext.trim();
        }

        public void setExt(String ext) {
            this.ext = ext == null ? "" : ext.trim();
        }
    }
}
