package com.fongmi.android.tv.ui.activity;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.databinding.ActivityMusicT4Binding;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.adapter.MusicPlaylistAdapter;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 羊壳式 T4 音乐浏览：订阅音频站点的分类 / 歌单网格 / 详情歌曲 / 搜索。
 * 歌单点开进详情（同页切换），歌曲点播入队（队列为当前线路全部歌曲）。
 */
public class MusicT4Activity extends BaseActivity {

    private ActivityMusicT4Binding binding;
    private MusicPlaylistAdapter playlistAdapter;
    private MusicTrackAdapter trackAdapter;
    private MusicMiniBar miniBar;

    private Site site;
    private final List<Vod> vods = new ArrayList<>();
    private final List<com.google.android.material.button.MaterialButton> categoryButtons = new ArrayList<>();
    private final List<com.google.android.material.button.MaterialButton> flagButtons = new ArrayList<>();
    private List<Class> categories = new ArrayList<>();
    private List<Flag> flags = new ArrayList<>();
    private List<MusicTrack> tracks = new ArrayList<>();
    private Vod detailVod;

    private boolean detailMode;
    private boolean loading;
    private boolean loadingMore;
    private int page = 1;
    private int pageCount = 1;
    private String currentTid = "";
    private String searchKeyword = "";
    private int generation;

    public static void start(Context context) {
        context.startActivity(new Intent(context, MusicT4Activity.class));
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = ActivityMusicT4Binding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        site = MusicT4.currentSite();
        String name = site == null || site.isEmpty() ? MusicT4.siteName() : site.getName();
        binding.siteName.setText(TextUtils.isEmpty(name) ? getString(R.string.music_t4_title) : name);
        playlistAdapter = new MusicPlaylistAdapter(this::openDetail);
        trackAdapter = new MusicTrackAdapter((list, position) -> MusicPlayer.play(list, position));
        binding.recycler.setLayoutManager(new GridLayoutManager(this, 3));
        binding.recycler.setAdapter(playlistAdapter);
        miniBar = new MusicMiniBar(binding.mini);
        if (site == null || site.isEmpty()) {
            setStatus(getString(R.string.music_t4_no_site));
            return;
        }
        loadHome();
    }

    @Override
    protected void initEvent() {
        binding.back.setOnClickListener(view -> onBackInvoked());
        binding.searchToggle.setOnClickListener(view -> {
            boolean show = binding.searchRow.getVisibility() != View.VISIBLE;
            binding.searchRow.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) binding.searchInput.requestFocus();
        });
        binding.searchGo.setOnClickListener(view -> startSearch());
        binding.searchInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startSearch();
                return true;
            }
            return false;
        });
        binding.playAll.setOnClickListener(view -> {
            if (!tracks.isEmpty()) MusicPlayer.play(tracks, 0);
        });
        binding.recycler.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                if (dy <= 0 || detailMode || loading || loadingMore || page >= pageCount) return;
                RecyclerView.LayoutManager manager = recyclerView.getLayoutManager();
                if (!(manager instanceof GridLayoutManager grid)) return;
                if (grid.findLastVisibleItemPosition() >= vods.size() - 6) loadMore();
            }
        });
    }

    @Override
    protected void onBackInvoked() {
        if (detailMode) showBrowse();
        else super.onBackInvoked();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 本页站点在别处被停用后回来：旧分类/歌单/歌曲下屏，不再展示停用源列表。
        if (binding != null && site != null && !site.isEmpty()
                && !MusicT4.isSiteEnabled(site)) {
            showDisabled();
        }
    }

    /** 当前站是否仍启用；停用时清掉本页全部列表并提示，返回 false 阻止继续拉取。 */
    private boolean siteUsable() {
        if (site != null && !site.isEmpty() && MusicT4.isSiteEnabled(site)) return true;
        showDisabled();
        return false;
    }

    private void showDisabled() {
        generation++;
        loading = false;
        loadingMore = false;
        detailMode = false;
        categories = new ArrayList<>();
        flags = new ArrayList<>();
        tracks = new ArrayList<>();
        vods.clear();
        if (binding == null) return;
        binding.categories.removeAllViews();
        categoryButtons.clear();
        binding.flags.removeAllViews();
        flagButtons.clear();
        binding.detailHeader.setVisibility(View.GONE);
        binding.flagScroll.setVisibility(View.GONE);
        binding.categoryScroll.setVisibility(View.VISIBLE);
        binding.recycler.setLayoutManager(new GridLayoutManager(this, 3));
        if (playlistAdapter != null) {
            binding.recycler.setAdapter(playlistAdapter);
            playlistAdapter.setItems(new ArrayList<>());
        }
        setStatus("该音乐源已停用，请在全部源中启用后重试");
    }

    @Override
    protected void onDestroy() {
        generation++;
        if (miniBar != null) miniBar.release();
        super.onDestroy();
    }

    // ---------- 浏览：分类 + 歌单网格 ----------

    private void loadHome() {
        if (!siteUsable()) return;
        int token = ++generation;
        loading = true;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        Task.execute(() -> {
            try {
                Result result = SiteApi.homeContent(site);
                App.post(() -> {
                    if (token != generation || isFinishing()) return;
                    if (!siteUsable()) return;
                    loading = false;
                    categories = result.getTypes() == null ? new ArrayList<>() : result.getTypes();
                    buildCategories();
                    List<Vod> homeList = result.getList() == null ? new ArrayList<>() : result.getList();
                    if (!homeList.isEmpty()) {
                        // 首页自带列表直接展示；点分类再按分类加载。
                        currentTid = "";
                        searchKeyword = "";
                        page = 1;
                        pageCount = 1;
                        showVods(homeList, false);
                    } else if (!categories.isEmpty()) {
                        selectCategory(0);
                    } else {
                        showVods(new ArrayList<>(), false);
                    }
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (token != generation || isFinishing()) return;
                    loading = false;
                    setStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                });
            }
        });
    }

    private void buildCategories() {
        binding.categories.removeAllViews();
        categoryButtons.clear();
        for (int i = 0; i < categories.size(); i++) {
            Class type = categories.get(i);
            int index = i;
            com.google.android.material.button.MaterialButton button = chip(type.getTypeName());
            button.setOnClickListener(view -> selectCategory(index));
            categoryButtons.add(button);
            binding.categories.addView(button);
        }
        updateCategoryStyles();
    }

    private void selectCategory(int index) {
        if (index < 0 || index >= categories.size()) return;
        searchKeyword = "";
        currentTid = categories.get(index).getTypeId();
        page = 1;
        pageCount = 1;
        updateCategoryStyles();
        loadCategory(false);
    }

    private void updateCategoryStyles() {
        for (int i = 0; i < categoryButtons.size() && i < categories.size(); i++) {
            boolean selected = TextUtils.isEmpty(searchKeyword) && categories.get(i).getTypeId().equals(currentTid);
            styleChip(categoryButtons.get(i), selected);
        }
    }

    private void loadCategory(boolean more) {
        if (!siteUsable()) return;
        int token = more ? generation : ++generation;
        if (more) loadingMore = true;
        else {
            loading = true;
            setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        }
        String tid = currentTid;
        String requestPage = String.valueOf(page);
        Task.execute(() -> {
            try {
                Result result = SiteApi.categoryContent(site.getKey(), tid, requestPage, false, new HashMap<>());
                App.post(() -> {
                    if (token != generation || isFinishing()) return;
                    if (!siteUsable()) return;
                    loading = false;
                    loadingMore = false;
                    pageCount = Math.max(page, result.getPageCount());
                    showVods(result.getList(), more);
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (token != generation || isFinishing()) return;
                    loading = false;
                    loadingMore = false;
                    if (more) Notify.show(getString(R.string.music_t4_load_failed, messageOf(e)));
                    else setStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                });
            }
        });
    }

    private void startSearch() {
        String keyword = binding.searchInput.getText().toString().trim();
        if (TextUtils.isEmpty(keyword)) return;
        searchKeyword = keyword;
        currentTid = "";
        page = 1;
        pageCount = 1;
        updateCategoryStyles();
        loadSearch(false);
    }

    private void loadSearch(boolean more) {
        if (!siteUsable()) return;
        int token = more ? generation : ++generation;
        if (more) loadingMore = true;
        else {
            loading = true;
            setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        }
        String keyword = searchKeyword;
        String requestPage = String.valueOf(page);
        Task.execute(() -> {
            try {
                Result result = SiteApi.searchContent(site, keyword, false, requestPage);
                App.post(() -> {
                    if (token != generation || isFinishing()) return;
                    if (!siteUsable()) return;
                    loading = false;
                    loadingMore = false;
                    pageCount = Math.max(page, result.getPageCount());
                    showVods(result.getList(), more);
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (token != generation || isFinishing()) return;
                    loading = false;
                    loadingMore = false;
                    if (more) Notify.show(getString(R.string.music_t4_search_failed, messageOf(e)));
                    else setStatus(getString(R.string.music_t4_search_failed, messageOf(e)));
                });
            }
        });
    }

    private void loadMore() {
        page++;
        if (!TextUtils.isEmpty(searchKeyword)) loadSearch(true);
        else if (!TextUtils.isEmpty(currentTid)) loadCategory(true);
    }

    private void showVods(List<Vod> list, boolean append) {
        if (!append) vods.clear();
        if (list != null) {
            for (Vod vod : list) if (vod != null && !TextUtils.isEmpty(vod.getId())) vods.add(vod);
        }
        List<MusicPlaylist> items = new ArrayList<>();
        for (Vod vod : vods) {
            MusicPlaylist item = new MusicPlaylist();
            item.id = vod.getId();
            item.name = vod.getName();
            item.cover = vod.getPic();
            item.description = vod.getRemarks();
            items.add(item);
        }
        playlistAdapter.setItems(items);
        setStatus(vods.isEmpty() ? getString(R.string.music_empty) : "");
    }

    // ---------- 详情：线路 + 歌曲 ----------

    private void openDetail(MusicPlaylist item) {
        if (!siteUsable()) return;
        Vod target = null;
        for (Vod vod : vods) if (vod.getId().equals(item.id)) target = vod;
        if (target == null) return;
        detailMode = true;
        binding.categoryScroll.setVisibility(View.GONE);
        binding.searchRow.setVisibility(View.GONE);
        binding.detailHeader.setVisibility(View.VISIBLE);
        binding.detailTitle.setText(target.getName());
        binding.detailSubtitle.setText(target.getRemarks());
        ImgUtil.load(target.getName(), target.getPic(), binding.detailCover);
        binding.recycler.setLayoutManager(new LinearLayoutManager(this));
        binding.recycler.setAdapter(trackAdapter);
        trackAdapter.setItems(new ArrayList<>());
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        int token = ++generation;
        String id = target.getId();
        Vod fallback = target;
        Task.execute(() -> {
            try {
                Result result = SiteApi.detailContent(site.getKey(), id);
                App.post(() -> {
                    if (token != generation || isFinishing() || !detailMode) return;
                    if (!siteUsable()) return;
                    detailVod = result.getVod();
                    if (TextUtils.isEmpty(detailVod.getName())) detailVod = fallback;
                    binding.detailTitle.setText(detailVod.getName());
                    ImgUtil.load(detailVod.getName(), detailVod.getPic(), binding.detailCover);
                    flags = detailVod.getFlags() == null ? new ArrayList<>() : detailVod.getFlags();
                    buildFlags();
                    if (flags.isEmpty()) {
                        tracks = new ArrayList<>();
                        trackAdapter.setItems(tracks);
                        setStatus(getString(R.string.music_empty));
                    } else {
                        selectFlag(0);
                    }
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (token != generation || isFinishing() || !detailMode) return;
                    setStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                });
            }
        });
    }

    private void buildFlags() {
        binding.flags.removeAllViews();
        flagButtons.clear();
        binding.flagScroll.setVisibility(flags.size() > 1 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < flags.size(); i++) {
            int index = i;
            com.google.android.material.button.MaterialButton button = chip(flags.get(i).getShow());
            button.setOnClickListener(view -> selectFlag(index));
            flagButtons.add(button);
            binding.flags.addView(button);
        }
    }

    private void selectFlag(int index) {
        if (index < 0 || index >= flags.size()) return;
        for (int i = 0; i < flagButtons.size(); i++) styleChip(flagButtons.get(i), i == index);
        Flag flag = flags.get(index);
        tracks = new ArrayList<>();
        List<Episode> episodes = flag.getEpisodes() == null ? new ArrayList<>() : flag.getEpisodes();
        for (int i = 0; i < episodes.size(); i++) {
            Episode episode = episodes.get(i);
            if (episode == null || TextUtils.isEmpty(episode.getUrl())) continue;
            MusicTrack track = new MusicTrack();
            track.source = "t4";
            track.t4SiteKey = site.getKey();
            track.t4Flag = flag.getFlag();
            track.t4EpisodeUrl = episode.getUrl();
            track.id = site.getKey() + "|" + flag.getFlag() + "|" + episode.getUrl();
            track.name = TextUtils.isEmpty(episode.getName()) ? detailVod.getName() : episode.getName();
            track.singer = !TextUtils.isEmpty(detailVod.getActor()) ? detailVod.getActor() : site.getName();
            track.album = detailVod.getName();
            track.cover = detailVod.getPic();
            for (Flag f : flags) {
                if (f == null) continue;
                List<Episode> eps = f.getEpisodes() == null ? new ArrayList<>() : f.getEpisodes();
                Episode match = null;
                if (!TextUtils.isEmpty(episode.getName())) {
                    for (Episode e : eps) if (e != null && episode.getName().equals(e.getName())) { match = e; break; }
                }
                if (match == null && i < eps.size()) match = eps.get(i);
                if (match == null || TextUtils.isEmpty(match.getUrl())) continue;
                track.t4FlagNames.add(TextUtils.isEmpty(f.getShow()) ? f.getFlag() : f.getShow());
                track.t4FlagKeys.add(f.getFlag() == null ? "" : f.getFlag());
                track.t4FlagUrls.add(match.getUrl());
            }
            tracks.add(track);
        }
        trackAdapter.setItems(tracks);
        binding.detailSubtitle.setText(getString(R.string.music_track_count, tracks.size()));
        setStatus(tracks.isEmpty() ? getString(R.string.music_empty) : "");
    }

    private void showBrowse() {
        detailMode = false;
        generation++;
        binding.detailHeader.setVisibility(View.GONE);
        binding.flagScroll.setVisibility(View.GONE);
        binding.categoryScroll.setVisibility(View.VISIBLE);
        binding.recycler.setLayoutManager(new GridLayoutManager(this, 3));
        binding.recycler.setAdapter(playlistAdapter);
        setStatus(vods.isEmpty() ? getString(R.string.music_empty) : "");
    }

    // ---------- 通用 ----------

    private com.google.android.material.button.MaterialButton chip(String text) {
        float density = getResources().getDisplayMetrics().density;
        com.google.android.material.button.MaterialButton button = new com.google.android.material.button.MaterialButton(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setTextSize(15);
        button.setCornerRadius((int) (12 * density));
        button.setPadding((int) (18 * density), 0, (int) (18 * density), 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, (int) (44 * density));
        params.setMarginEnd((int) (10 * density));
        button.setLayoutParams(params);
        styleChip(button, false);
        return button;
    }

    private void styleChip(com.google.android.material.button.MaterialButton button, boolean selected) {
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(selected ? 0xFFD9D2FF : 0xFF16171D));
        button.setTextColor(selected ? 0xFF241F3D : 0xFF8B93A7);
        button.setStrokeColor(android.content.res.ColorStateList.valueOf(0xFF2A2C36));
        button.setStrokeWidth(selected ? 0 : 1);
    }

    private void setStatus(String text) {
        if (binding == null) return;
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }

    private static String messageOf(Exception e) {
        String message = e == null ? "" : e.getMessage();
        return TextUtils.isEmpty(message) ? "网络异常" : message;
    }
}
