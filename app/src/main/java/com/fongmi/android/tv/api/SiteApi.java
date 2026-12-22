package com.fongmi.android.tv.api;

import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.collection.ArrayMap;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.api.loader.PyLoader;
import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Filter;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Value;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.player.Source;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.setting.Blacklist;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PySourceSetting;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Sniffer;
import com.fongmi.android.tv.web.WebHomeInlineVodStore;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderNull;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Prefers;
import com.github.catvod.utils.Util;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import okhttp3.Call;
import okhttp3.Response;

public class SiteApi {

    public static final String PUSH = "push_agent";

    public static String call(@NonNull Site site, @NonNull ArrayMap<String, String> params) throws IOException {
        if (!site.getExt().isEmpty()) params.put("extend", site.getExt());
        Call call = site.getExt().length() <= 1000 ? OkHttp.newCall(site.getApi(), site.getHeader(), params) : OkHttp.newCall(site.getApi(), site.getHeader(), OkHttp.toBody(params));
        try (Response response = call.execute()) {
            return response.body().string();
        }
    }

    private static boolean isBlocked(@NonNull Site site) {
        return AdultFilter.isEnabled() && AdultFilter.isAdultSite(site);
    }

    private static Result blocked() {
        return Result.error(ResUtil.getString(R.string.adult_blocked));
    }


    /** PY 站蜘蛛没加载出来时拼具体原因（Chaquopy/init/文件），UI 直接显示，不要空白。 */
    private static String pyError(Site site) {
        if (!PySourceSetting.isPySite(site)) return "";
        String detail = BaseLoader.get().getPyError(site.getKey());
        return ResUtil.getString(R.string.setting_py_source_load_failed) + (detail.isEmpty() ? "" : "\n" + detail);
    }

    private static boolean pyFailed(Site site, Spider spider) {
        return PySourceSetting.isPySite(site) && spider instanceof SpiderNull;
    }

    private static boolean isSpider(@NonNull Site site) {
        return site.getType() == 3;
    }

    private static String ac(int type) {
        return type == 0 ? "videolist" : "detail";
    }

    @NonNull
    public static Result homeContent(@NonNull Site site) throws Exception {
        if (isBlocked(site)) return blocked();
        if (isSpider(site)) {
            Spider spider = site.recent().spider();
            boolean crash = Prefers.getBoolean("crash");
            String home = crash ? "" : spider.homeContent(true);
            String video = crash ? "" : spider.homeVideoContent();
            Prefers.put("crash", false);
            SpiderDebug.log("home", home);
            SpiderDebug.log("homeVideo", video);
            Result result = Result.fromJson(home);
            List<Vod> list = Result.fromJson(video).getList();
            if (!list.isEmpty()) result.setList(list);
            setTypes(site, result);
            return Blacklist.filter(AdultFilter.filter(result, site), site.getKey());
        } else if (site.getType() == 4) {
            ArrayMap<String, String> params = new ArrayMap<>();
            params.put("filter", "true");
            String homeContent = call(site.fetchExt(), params);
            SpiderDebug.log("home", homeContent);
            Result result = Result.fromJson(homeContent);
            setTypes(site, result);
            return Blacklist.filter(AdultFilter.filter(result, site), site.getKey());
        } else {
            try (Response response = OkHttp.newCall(site.getApi(), site.getHeader()).execute()) {
                String homeContent = response.body().string();
                SpiderDebug.log("home", homeContent);
                Result result = Result.fromType(site.getType(), homeContent);
                fetchPic(site, result);
                setTypes(site, result);
                return Blacklist.filter(AdultFilter.filter(result, site), site.getKey());
            }
        }
    }

    // 首页站失败/空结果自动换下一个站，避免首站（如豆瓣）失效整页空白
    @NonNull
    public static Result homeContentWithFallback() throws Exception {
        Site home = VodConfig.get().getHome();
        if (isBlocked(home)) return blocked();
        // 用户手动选的 PY 站点失败就停留报错，不自动切回豆瓣等其它站
        if (PySourceSetting.isPySite(home)) {
            try {
                Result result = homeContent(home);
                if (result.getTypes().isEmpty() && result.getList().isEmpty()) return Result.error(pyError(home));
                return result;
            } catch (Exception e) {
                SpiderDebug.log("home", "py site failed site=%s error=%s", home.getKey(), e.getMessage());
                return Result.error(pyError(home) + "\n" + PyLoader.detail(e));
            }
        }
        Exception last = null;
        java.util.List<Site> candidates = new java.util.ArrayList<>();
        candidates.add(home);
        for (Site site : VodConfig.get().getSites()) {
            if (candidates.size() >= 6) break;
            // 自动 fallback 不换到 PY 站，避免首页被自动换成 PY 站并持久化
            if (!site.getKey().equals(home.getKey()) && site.getType() != 4 && !PySourceSetting.isPySite(site) && !(AdultFilter.isEnabled() && AdultFilter.isAdultSite(site))) candidates.add(site);
        }
        for (Site site : candidates) {
            try {
                Result result = homeContent(site);
                if (!result.getTypes().isEmpty() || !result.getList().isEmpty()) {
                    if (!site.getKey().equals(home.getKey())) VodConfig.get().setHome(site);
                    return result;
                }
                SpiderDebug.log("home", "empty site=%s try next", site.getKey());
            } catch (Exception e) {
                last = e;
                SpiderDebug.log("home", "failed site=%s error=%s try next", site.getKey(), e.getMessage());
            }
        }
        if (last != null) throw last;
        return new Result();
    }

    @NonNull
    public static Result categoryContent(@NonNull String key, @NonNull String tid, @NonNull String page, boolean filter, @NonNull HashMap<String, String> extend) throws Exception {
        SpiderDebug.log("category", "key=%s,tid=%s,page=%s,filter=%s,extend=%s", key, tid, page, filter, extend);
        Site site = VodConfig.get().getSite(key);
        if (isBlocked(site)) return blocked();
        if (isSpider(site)) {
            Spider spider = site.recent().spider();
            if (pyFailed(site, spider)) return Result.error(pyError(site));
            String categoryContent = spider.categoryContent(tid, page, filter, extend);
            SpiderDebug.log("category", categoryContent);
            return Blacklist.filter(AdultFilter.filter(Result.fromJson(categoryContent), site), site.getKey());
        } else {
            ArrayMap<String, String> params = new ArrayMap<>();
            if (site.getType() == 1 && !extend.isEmpty()) params.put("f", App.gson().toJson(extend));
            if (site.getType() == 4) params.put("ext", Util.base64(App.gson().toJson(extend), Util.URL_SAFE));
            params.put("ac", ac(site.getType()));
            params.put("t", tid);
            params.put("pg", page);
            String categoryContent = call(site, params);
            SpiderDebug.log("category", categoryContent);
            return Blacklist.filter(AdultFilter.filter(Result.fromType(site.getType(), categoryContent), site), site.getKey());
        }
    }

    @NonNull
    public static Result detailContent(@NonNull String key, @NonNull String id) throws Exception {
        SpiderDebug.log("detail", "key=%s,id=%s", key, id);
        if (WebHomeInlineVodStore.KEY.equals(key)) {
            Result result = WebHomeInlineVodStore.detail(id);
            Vod vod = result.getVod();
            if (Blacklist.isBlocked(key, vod.getId(), vod.getName())) return Result.error(Blacklist.MSG);
            return Blacklist.filter(result, key);
        }
        Site site = VodConfig.get().getSite(key);
        if (isBlocked(site)) return blocked();
        // 黑名单同站同 id：打开详情前直接拦截，不发请求。片名跨站命中在拿到详情后再拦（见下）。
        if (Blacklist.isBlocked(key, id, "")) return Result.error(Blacklist.MSG);
        if (site.isEmpty() && PUSH.equals(key)) {
            Vod vod = new Vod();
            vod.setId(id);
            vod.setName(id);
            vod.setPlayUrl(id);
            vod.setPlayFrom(ResUtil.getString(R.string.push));
            vod.setPic(ResUtil.getString(R.string.push_image));
            Source.get().parse(vod.setFlags());
            return Result.vod(vod);
        } else if (isSpider(site)) {
            Spider spider = site.recent().spider();
            if (pyFailed(site, spider)) return Result.error(pyError(site));
            String detailContent = spider.detailContent(Arrays.asList(id));
            SpiderDebug.log("detail", detailContent);
            Result result = Result.fromJson(detailContent);
            if (Blacklist.isBlocked(key, result.getVod().getId(), result.getVod().getName())) return Result.error(Blacklist.MSG);
            Source.get().parse(result.getVod().setFlags());
            return Blacklist.filter(AdultFilter.filter(result, site), site.getKey());
        } else {
            ArrayMap<String, String> params = new ArrayMap<>();
            params.put("ac", ac(site.getType()));
            params.put("ids", id);
            String detailContent = call(site, params);
            SpiderDebug.log("detail", detailContent);
            Result result = Result.fromType(site.getType(), detailContent);
            if (Blacklist.isBlocked(key, result.getVod().getId(), result.getVod().getName())) return Result.error(Blacklist.MSG);
            Source.get().parse(result.getVod().setFlags());
            return Blacklist.filter(AdultFilter.filter(result, site), site.getKey());
        }
    }

    @NonNull
    public static Result playerContent(@NonNull String key, @NonNull String flag, @NonNull String id) throws Exception {
        return playerContent(key, flag, id, PlayerSetting.getPlayer());
    }

    @NonNull
    public static Result playerContent(@NonNull String key, @NonNull String flag, @NonNull String id, int playerType) throws Exception {
        SpiderDebug.log("player", "key=%s,flag=%s,id=%s", key, flag, id);
        Source.get().stop();
        if (WebHomeInlineVodStore.KEY.equals(key)) return WebHomeInlineVodStore.player(flag, id);
        Site site = VodConfig.get().getSite(key);
        if (site.getType() == 3) {
            Spider spider = site.recent().spider();
            if (pyFailed(site, spider)) throw new IOException(pyError(site));
            String playerContent = spider.playerContent(flag, id, VodConfig.get().getFlags());
            SpiderDebug.log("player", playerContent);
            Result result = Result.fromJson(playerContent);
            if (result.getFlag().isEmpty()) result.setFlag(flag);
            result.setUrl(Source.get().fetch(result, playerType));
            result.setHeader(site.getHeader());
            result.setKey(key);
            return result;
        } else if (site.getType() == 4) {
            ArrayMap<String, String> params = new ArrayMap<>();
            params.put("play", id);
            params.put("flag", flag);
            String playerContent = call(site, params);
            SpiderDebug.log("player", playerContent);
            Result result = Result.fromJson(playerContent);
            if (result.getFlag().isEmpty()) result.setFlag(flag);
            result.setUrl(Source.get().fetch(result, playerType));
            result.setHeader(site.getHeader());
            // 与 type3 一致补 key：ParseJob 靠它取站点 click 嗅探脚本，
            // 缺了网页解析点不到播放按钮、嗅不到直链。
            result.setKey(key);
            return result;
        } else if (site.isEmpty() && "push_agent".equals(key)) {
            Result result = new Result();
            result.setUrl(id);
            result.setParse(0);
            result.setFlag(flag);
            result.setUrl(Source.get().fetch(result, playerType));
            SpiderDebug.log("player", result.toString());
            return result;
        } else {
            Result result = new Result();
            result.setUrl(id);
            result.setFlag(flag);
            result.setHeader(site.getHeader());
            result.setPlayUrl(site.getPlayUrl());
            result.setParse(Sniffer.isVideoFormat(id) && result.getPlayUrl().isEmpty() ? 0 : 1);
            result.setKey(key);
            result.setUrl(Source.get().fetch(result, playerType));
            SpiderDebug.log("player", result.toString());
            return result;
        }
    }

    @NonNull
    public static Result searchContent(@NonNull Site site, @NonNull String keyword, boolean quick, @NonNull String page) throws Exception {
        SpiderDebug.log("search", "site=%s,keyword=%s,quick=%s,page=%s", site.getName(), keyword, quick, page);
        if (isBlocked(site)) return blocked();
        boolean hasPage = !page.equals("1");
        if (isSpider(site)) {
            Spider spider = site.spider();
            if (pyFailed(site, spider)) return Result.error(pyError(site));
            String searchContent = hasPage ? spider.searchContent(keyword, quick, page) : spider.searchContent(keyword, quick);
            SpiderDebug.log("search", searchContent);
            Result result = Blacklist.filter(AdultFilter.filter(Result.fromJson(searchContent), site), site.getKey());
            for (Vod vod : result.getList()) vod.setSite(site);
            return result;
        } else {
            ArrayMap<String, String> params = new ArrayMap<>();
            params.put("wd", keyword);
            params.put("quick", String.valueOf(quick));
            params.put("extend", "");
            if (hasPage) params.put("pg", page);
            String searchContent = call(site, params);
            SpiderDebug.log("search", searchContent);
            Result result = Blacklist.filter(AdultFilter.filter(fetchPic(site, Result.fromType(site.getType(), searchContent)), site), site.getKey());
            for (Vod vod : result.getList()) vod.setSite(site);
            return result;
        }
    }

    @NonNull
    public static Result action(@NonNull String key, @NonNull String action) throws Exception {
        Site site = VodConfig.get().getSite(key);
        SpiderDebug.log("action", "key=%s,action=%s", key, action);
        if (isBlocked(site)) return blocked();
        if (site.getType() == 3) return Blacklist.filter(AdultFilter.filter(Result.fromJson(site.recent().spider().action(action)), site), site.getKey());
        if (site.getType() == 4) return Blacklist.filter(AdultFilter.filter(Result.fromJson(OkHttp.string(action)), site), site.getKey());
        return Result.empty();
    }

    @NonNull
    public static Result fetchPic(@NonNull Site site, @NonNull Result result) throws Exception {
        if (site.getType() > 2 || result.getList().isEmpty() || !result.getVod().getPic().isEmpty()) return result;
        ArrayList<String> ids = new ArrayList<>();
        boolean empty = site.getCategories().isEmpty();
        for (Vod item : result.getList()) if (empty || site.getCategories().contains(item.getTypeName())) ids.add(item.getId());
        if (ids.isEmpty()) return result.clear();
        ArrayMap<String, String> params = new ArrayMap<>();
        params.put("ac", ac(site.getType()));
        params.put("ids", TextUtils.join(",", ids));
        try (Response response = OkHttp.newCall(site.getApi(), site.getHeader(), params).execute()) {
            result.setList(Result.fromType(site.getType(), response.body().string()).getList());
            return result;
        }
    }

    private static void setTypes(@NonNull Site site, @NonNull Result result) {
        result.getTypes().stream().filter(type -> result.getFilters().containsKey(type.getTypeId())).forEach(type -> type.setFilters(result.getFilters().get(type.getTypeId())));
        addSingapore(result.getTypes());
        if (site.getCategories().isEmpty()) return;
        Map<String, Class> typeByName = new HashMap<>();
        result.getTypes().forEach(type -> typeByName.put(type.getTypeName(), type));
        List<Class> types = site.getCategories().stream().map(typeByName::get).filter(Objects::nonNull).toList();
        if (!types.isEmpty()) result.setTypes(types);
    }

    // 地区行在中国香港后补新加坡（源数据没有时）；同一 List/Filter 被多 type 共用时只处理一次
    private static void addSingapore(List<Class> types) {
        if (types == null || types.isEmpty()) return;
        Set<List<Filter>> seenLists = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Filter> seenFilters = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class type : types) {
            if (type == null) continue;
            List<Filter> filters = type.getFilters();
            if (filters.isEmpty() || !seenLists.add(filters)) continue;
            for (Filter filter : filters) {
                if (filter == null || !seenFilters.add(filter)) continue;
                List<Value> values = filter.getValue();
                if (values.isEmpty()) continue;
                int hongKong = -1;
                boolean singapore = false;
                for (int i = 0; i < values.size(); i++) {
                    Value value = values.get(i);
                    if (value == null) continue;
                    if ("新加坡".equals(value.getN()) || "新加坡".equals(value.getV())) singapore = true;
                    if (hongKong < 0 && ("中国香港".equals(value.getN()) || "中国香港".equals(value.getV()))) hongKong = i;
                }
                if (hongKong < 0 || singapore) continue;
                Value item = Value.create("新加坡", "新加坡");
                try {
                    values.add(hongKong + 1, item);
                } catch (UnsupportedOperationException e) {
                    List<Value> copy = new ArrayList<>(values);
                    copy.add(hongKong + 1, item);
                    filter.setValue(copy);
                }
            }
        }
    }
}
