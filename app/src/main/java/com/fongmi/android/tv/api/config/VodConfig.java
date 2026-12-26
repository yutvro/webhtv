package com.fongmi.android.tv.api.config;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.CspWarmup;
import com.fongmi.android.tv.api.Decoder;
import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Depot;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Rule;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.event.ConfigEvent;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.setting.CustomCspSetting;
import com.fongmi.android.tv.setting.PySourceSetting;
import com.fongmi.android.tv.utils.UrlUtil;
import com.fongmi.android.tv.utils.Util;
import com.fongmi.android.tv.web.ext.WebHomeExtensionRegistry;
import com.github.catvod.bean.Doh;
import com.github.catvod.bean.Header;
import com.github.catvod.bean.Proxy;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Path;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

public class VodConfig extends BaseConfig {

    private static final String TAG = VodConfig.class.getSimpleName();

    private Site home;
    private String wall;
    private Parse parse;
    private List<Doh> doh;
    private List<Rule> rules;
    private List<Site> sites;
    private List<Site> pySites;
    private boolean scriptSource;
    private boolean forceConfigSource;
    private List<String> ads;
    private List<String> flags;
    private List<Parse> parses;

    public static VodConfig get() {
        return Loader.INSTANCE;
    }

    public static int getCid() {
        return get().getConfig().getId();
    }

    public static String getUrl() {
        return get().getConfig().getUrl();
    }

    public static String getDesc() {
        return get().getConfig().getDesc();
    }

    public static int getHomeIndex() {
        return get().getSites().indexOf(get().getHome());
    }

    public static boolean hasParse() {
        return !get().getParses().isEmpty();
    }

    public static void load(Config config, Callback callback) {
        // 用户主动选了网络配置源：清脚本源激活，进首页默认配置源，
        // 不再被上次的脚本源持久化状态压过（脚本管理内部重载走实例 load，不受影响）
        VodConfig vod = get().clear().config(config);
        vod.forceConfigSource = true;
        vod.load(callback);
    }

    public VodConfig init() {
        return config(Config.vod());
    }

    public VodConfig config(Config config) {
        this.config = config;
        return this;
    }

    public VodConfig clear() {
        ads = null;
        doh = null;
        home = null;
        wall = null;
        parse = null;
        sites = null;
        pySites = null;
        forceConfigSource = false;
        flags = null;
        rules = null;
        parses = null;
        WebHomeExtensionRegistry.get().setGlobalSources(null, "");
        BaseLoader.get().clear();
        RuleConfig.get().invalidate();
        return this;
    }

    @Override
    protected String getTag() {
        return TAG;
    }

    @Override
    protected Config defaultConfig() {
        return Config.vod();
    }

    @Override
    protected void postEvent() {
        super.postEvent();
        ConfigEvent.vod();
    }

    @Override
    protected void load(Config config) throws Throwable {
        String url = config.getUrl();
        // 手机保持原路径；TV 冷启动每次都联网取配置，DNS/网络一时失败就空源，
        // 故 TV 走「快速失败重试一次 -> 回退上次可用缓存」，见 loadLeanback。
        if (!Util.isLeanback() || url == null || !url.startsWith("http")) {
            String json = Decoder.getJson(UrlUtil.convert(url), TAG);
            checkJson(config, Json.parse(json).getAsJsonObject());
            return;
        }
        loadLeanback(config, url);
    }

    private void loadLeanback(Config config, String url) throws Throwable {
        Throwable last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            long start = System.currentTimeMillis();
            try {
                String json = Decoder.getJson(UrlUtil.convert(url), TAG);
                JsonObject object = Json.parse(json).getAsJsonObject();
                if (!isUsableConfig(object)) throw new Exception("Config json has no sites/urls/lives");
                checkJson(config, object);
                // 解析成功后才落缓存：坏内容/半截内容永远进不了缓存。
                writeCache(url, json);
                return;
            } catch (Throwable e) {
                last = e;
                if (isCanceled(e) || Thread.currentThread().isInterrupted()) throw e;
                SpiderDebug.log("vod-config", "load attempt=%s failed cost=%sms error=%s", attempt, System.currentTimeMillis() - start, e.toString());
                // 只对快速失败（DNS 失败/连接被拒等）重试；已耗满超时的不再叠加一次长等。
                if (attempt == 0 && System.currentTimeMillis() - start < 15000) Thread.sleep(800);
                else break;
            }
        }
        String cached = readCache(url);
        if (cached != null) {
            SpiderDebug.log("vod-config", "network load failed, fallback to last usable cache error=%s", String.valueOf(last));
            checkJson(config, Json.parse(cached).getAsJsonObject());
            return;
        }
        throw last;
    }

    private boolean isUsableConfig(JsonObject object) {
        if (object == null || object.has("msg")) return false;
        return hasEntries(object, "sites") || hasEntries(object, "urls") || hasEntries(object, "lives");
    }

    private boolean hasEntries(JsonObject object, String key) {
        if (!object.has(key)) return false;
        if (object.get(key).isJsonArray()) return !object.getAsJsonArray(key).isEmpty();
        return object.get(key).isJsonPrimitive() && !object.get(key).getAsString().trim().isEmpty();
    }

    private File cacheFile(String url) {
        File dir = new File(Path.files(), "config-cache");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "vod-" + com.github.catvod.utils.Util.md5(url) + ".json");
    }

    /** 原子写：先写同目录临时文件并刷盘，再 rename 替换，杀进程最多留临时文件，旧缓存不写坏。 */
    private void writeCache(String url, String json) {
        File target = cacheFile(url);
        File temp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream os = new FileOutputStream(temp)) {
            os.write(json.getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.getFD().sync();
        } catch (Throwable e) {
            SpiderDebug.log("vod-config", "cache write failed error=%s", e.toString());
            temp.delete();
            return;
        }
        if (!temp.renameTo(target)) {
            SpiderDebug.log("vod-config", "cache rename failed, keep old cache");
            temp.delete();
        }
    }

    private String readCache(String url) {
        try {
            File file = cacheFile(url);
            if (!Path.exists(file) || file.length() > 16 * 1024 * 1024) return null;
            String json = Path.read(file);
            if (json == null || json.isEmpty()) return null;
            JsonObject object = Json.parse(json).getAsJsonObject();
            return isUsableConfig(object) ? json : null;
        } catch (Throwable e) {
            SpiderDebug.log("vod-config", "cache read failed error=%s", e.toString());
            return null;
        }
    }

    @Override
    protected boolean isLoaded() {
        return !getConfigSites().isEmpty() || !getPySites().isEmpty();
    }

    @Override
    protected void beforeLoad() {
        CspWarmup.reset();
    }

    @Override
    protected void onLoadSuccess() {
        CspWarmup.schedule("vod-config-loaded");
    }

    private void checkJson(Config config, JsonObject object) throws Throwable {
        if (object.has("msg")) {
            throw new Exception(object.get("msg").getAsString());
        } else if (object.has("urls")) {
            parseDepot(config, object);
        } else {
            parseConfig(config, object);
        }
    }

    private void parseDepot(Config config, JsonObject object) throws Throwable {
        List<Depot> items = Depot.arrayFrom(object.getAsJsonArray("urls").toString());
        List<Config> configs = new ArrayList<>();
        for (Depot item : items) configs.add(Config.find(item, VOD));
        if (configs.isEmpty()) throw new Exception("Depot urls is empty");
        load(this.config = configs.get(0));
        Config.delete(config.getUrl());
    }

    private void parseConfig(Config config, JsonObject object) {
        // logo 先解析：配置加载完成刷新首页 logo 时读到的已是新源的 logo
        config.setLogo(Json.safeString(object, "logo"));
        CustomCspSetting.inject(object);
        initList(object);
        initLive(config, object);
        initWall(config, object);
        initSite(config, object);
        initParse(config, object);
        WebHomeExtensionRegistry.get().setGlobalSources(object.get("webHomeExtensions"), config.getUrl());
        config.setNotice(Json.safeString(object, "notice"));
        config.setDanmaku(Json.safeString(object, "danmaku"));
    }

    private void initList(JsonObject object) {
        setHeaders(Header.arrayFrom(fetchArray(object, "headers")));
        setProxy(Proxy.arrayFrom(fetchArray(object, "proxy")));
        setRules(Rule.arrayFrom(fetchArray(object, "rules")));
        setDoh(Doh.arrayFrom(fetchArray(object, "doh")));
        setFlags(Json.safeListString(object, "flags"));
        setHosts(Json.safeListString(object, "hosts"));
        setAds(Json.safeListString(object, "ads"));
    }

    private void initLive(Config config, JsonObject object) {
        if (Json.isEmpty(object, "lives")) return;
        Config temp = Config.find(config, LIVE).save();
        boolean sync = LiveConfig.get().needSync(config.getUrl());
        if (sync) LiveConfig.get().config(temp.update()).parse(object);
    }

    private void initWall(Config config, JsonObject object) {
        if (Json.isEmpty(object, "wallpaper")) return;
        this.wall = Json.safeString(object, "wallpaper");
        Config temp = Config.find(wall, config.getName(), WALL).save();
        boolean sync = WallConfig.get().needSync(wall);
        if (sync) WallConfig.get().config(temp.update());
    }

    private void initSite(Config config, JsonObject object) {
        String spider = resolveRelative(config.getUrl(), Json.safeString(object, "spider"));
        if (Util.isLeanback()) {
            // TV：jar 下载/校验失败不许拖垮整份配置（此前在此抛错，站点列表根本没机会赋值，
            // 表现为配置取得失败+空源）。站点先照常列出，真正用 spider 时 getSpider 会再试加载。
            try {
                BaseLoader.get().parseJar(spider, true);
            } catch (Throwable e) {
                SpiderDebug.log("vod-config", "spider jar load failed, keep sites error=%s", e.toString());
            }
        } else {
            BaseLoader.get().parseJar(spider, true);
        }
        setSites(Json.safeListElement(object, "sites").stream().map(e -> Site.objectFrom(e, spider)).distinct().collect(Collectors.toCollection(ArrayList::new)));
        getSites().forEach(site -> {
            site.setJar(resolveRelative(config.getUrl(), site.getJar()));
            if (site.getApi().startsWith("./") || site.getApi().startsWith("../")) site.setApi(UrlUtil.resolve(config.getUrl(), site.getApi()));
            if (site.getExt().startsWith("./") || site.getExt().startsWith("../")) site.setExt(UrlUtil.resolve(config.getUrl(), site.getExt()));
        });
        Map<String, Site> items = Site.findAll().stream().collect(Collectors.toMap(Site::getKey, Function.identity()));
        getConfigSites().forEach(site -> site.sync(items.get(site.getKey())));
        CustomCspSetting.Result custom = CustomCspSetting.inject(getConfigSites());
        // 脚本源独立存放，不混入配置源站点列表；当前源由持久化开关决定，
        // 旧版把 PY 站设为首页的也自动进脚本源。无启用脚本时回配置源。
        pySites = PySourceSetting.sites();
        pySites.forEach(site -> site.sync(items.get(site.getKey())));
        boolean force = forceConfigSource;
        forceConfigSource = false;
        if (force) PySourceSetting.setSourceActive(false);
        scriptSource = !force && !pySites.isEmpty() && (PySourceSetting.isSourceActive() || pySites.stream().anyMatch(item -> item.getKey().equals(config.getHome())));
        List<Site> active = getSites();
        Site home = scriptSource ? active.stream().filter(item -> item.getKey().equals(config.getHome())).findFirst().orElse(active.get(0))
                : !custom.home().isEmpty() ? custom.home() : active.stream().filter(item -> item.getKey().equals(config.getHome())).findFirst().orElse(active.isEmpty() ? new Site() : active.get(0));
        setHome(config, home, false);
    }


    private String resolveRelative(String base, String url) {
        if (url == null || url.isEmpty()) return url == null ? "" : url;
        String[] parts = url.split(";md5;", 2);
        String main = parts[0].trim();
        if (main.startsWith("./") || main.startsWith("../") || (main.startsWith("/") && !main.startsWith("//"))) {
            main = UrlUtil.resolve(base, main);
            return parts.length > 1 ? main + ";md5;" + parts[1] : main;
        }
        return url;
    }

    private void initParse(Config config, JsonObject object) {
        setParses(Json.safeListElement(object, "parses").stream().map(Parse::objectFrom).distinct().collect(Collectors.toCollection(ArrayList::new)));
        setParse(config, getParses().isEmpty() ? new Parse() : getParses().stream().filter(item -> item.getName().equals(config.getParse())).findFirst().orElse(getParses().get(0)), false);
    }

    /** 当前源的站点：脚本源激活时只返脚本站点，否则只返配置源站点，两边不混。 */
    public List<Site> getSites() {
        return scriptSource && !getPySites().isEmpty() ? getPySites() : getConfigSites();
    }

    public List<Site> getConfigSites() {
        return sites == null ? Collections.emptyList() : sites;
    }

    public List<Site> getPySites() {
        return pySites == null ? Collections.emptyList() : pySites;
    }

    public boolean isScriptSource() {
        return scriptSource && !getPySites().isEmpty();
    }

    /**
     * 脚本启停/排序/导入后的本地刷新：只重扫脚本站点，保留已加载的配置源站点，
     * 不清源、不联网。弱网时也不会把站点清成空；换接口仍走 load()。
     */
    public void refreshScriptSites() {
        String homeKey = getHome().getKey();
        pySites = PySourceSetting.sites();
        if (pySites.isEmpty()) {
            if (scriptSource) {
                scriptSource = false;
                PySourceSetting.setSourceActive(false);
            }
        } else if (PySourceSetting.isSourceActive()) {
            scriptSource = true;
        }
        List<Site> active = getSites();
        if (!active.isEmpty()) {
            Site target = active.stream().filter(item -> item.getKey().equals(homeKey)).findFirst()
                    .orElseGet(() -> active.stream().filter(Site::isSelected).findFirst().orElse(active.get(0)));
            setHome(getConfig(), target, true);
        }
        RefreshEvent.home();
    }

    /** 配置站点开关/排序后只通知首页刷新，不重拉配置。 */
    public void refreshHome() {
        RefreshEvent.home();
    }

    /** 切换 配置源/脚本源：首页切到目标源的第一个站（或该源上次的站），持久化并刷新首页。 */
    public void setScriptSource(boolean active) {
        if (active && getPySites().isEmpty()) return;
        if (scriptSource == active) return;
        scriptSource = active;
        PySourceSetting.setSourceActive(active);
        List<Site> target = getSites();
        if (!target.isEmpty()) setHome(getConfig(), target.stream().filter(Site::isSelected).findFirst().orElse(target.get(0)), true);
        RefreshEvent.home();
    }

    private void setSites(List<Site> sites) {
        this.sites = sites;
    }

    public List<Parse> getParses() {
        return parses == null ? Collections.emptyList() : parses;
    }

    private void setParses(List<Parse> parses) {
        if (!parses.isEmpty()) parses.add(0, Parse.god());
        this.parses = parses;
    }

    public List<Doh> getDoh() {
        List<Doh> items = Doh.get(App.get());
        if (doh == null) return items;
        items.removeAll(doh);
        items.addAll(doh);
        return items;
    }

    private void setDoh(List<Doh> doh) {
        this.doh = doh;
    }

    public List<Rule> getRules() {
        return rules == null ? Collections.emptyList() : rules;
    }

    private void setRules(List<Rule> rules) {
        this.rules = rules;
        RuleConfig.get().invalidate();
    }

    public List<Parse> getParses(int type) {
        return getParses().stream().filter(item -> item.getType() == type).toList();
    }

    public List<Parse> getParses(int type, String flag) {
        List<Parse> items = getParses(type);
        List<Parse> filter = items.stream().filter(item -> item.getExt().getFlag().contains(flag)).toList();
        return filter.isEmpty() ? items : filter;
    }

    // 配置没写 flags 时给默认 VIP 线路名：蜘蛛 playerContent 靠它判断要不要走解析，
    // 没有它爱奇艺等线路会返回页面地址直链播放，必然失败（OK影视内置了这份名单）。
    private static final List<String> DEFAULT_FLAGS = List.of(
            "爱奇艺", "优酷", "腾讯", "芒果", "乐视", "搜狐", "PPTV", "咪咕", "1905", "哔哩哔哩", "B站",
            "iqiyi", "youku", "qq", "mgtv", "letv", "sohu", "pptv", "migu", "bilibili");

    public List<String> getFlags() {
        return flags == null || flags.isEmpty() ? DEFAULT_FLAGS : flags;
    }

    private void setFlags(List<String> flags) {
        this.flags = flags;
    }

    public List<String> getAds() {
        return ads == null ? Collections.emptyList() : ads;
    }

    private void setAds(List<String> ads) {
        this.ads = ads;
        RuleConfig.get().invalidate();
    }

    public Parse getParse() {
        return parse == null ? new Parse() : parse;
    }

    public void setParse(Parse parse) {
        setParse(getConfig(), parse, true);
    }

    public Site getHome() {
        return home == null ? new Site() : home;
    }

    public void setHome(Site site) {
        // 选了哪个源的站就激活哪个源，保证首页与站点列表始终同一源
        boolean py = PySourceSetting.isPySite(site);
        if (py != scriptSource && (!py || !getPySites().isEmpty())) {
            scriptSource = py;
            PySourceSetting.setSourceActive(py);
        }
        setHome(getConfig(), site, true);
        RefreshEvent.home();
    }

    public String getWall() {
        return TextUtils.isEmpty(wall) ? "" : wall;
    }

    public Parse getParse(String name) {
        return getParses().stream().filter(item -> item.getName().equals(name)).findFirst().orElse(new Parse());
    }

    public Site getSite(String key) {
        // 详情/播放/历史按 key 查找跨两源都能解析；列表与搜索只看当前源（getSites）
        return getConfigSites().stream().filter(item -> item.getKey().equals(key)).findFirst()
                .orElseGet(() -> getPySites().stream().filter(item -> item.getKey().equals(key)).findFirst().orElse(new Site()));
    }

    private void setParse(Config config, Parse parse, boolean save) {
        this.parse = parse;
        this.parse.setSelected(true);
        config.setParse(parse.getName());
        getParses().forEach(item -> item.setSelected(parse));
        if (save) config.save();
    }

    private void setHome(Config config, Site site, boolean save) {
        home = site;
        home.setSelected(true);
        config.setHome(home.getKey());
        if (save) config.save();
        getConfigSites().forEach(item -> item.setSelected(home));
        getPySites().forEach(item -> item.setSelected(home));
    }

    private static class Loader {
        static volatile VodConfig INSTANCE = new VodConfig();
    }
}
