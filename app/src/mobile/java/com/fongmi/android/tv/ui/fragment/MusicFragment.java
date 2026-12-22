package com.fongmi.android.tv.ui.fragment;

import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.databinding.FragmentMusicBinding;
import com.fongmi.android.tv.music.MusicDownloads;
import com.fongmi.android.tv.music.MusicFavorites;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicRecent;
import com.fongmi.android.tv.music.MusicSourceManager;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.activity.MusicPlayerActivity;
import com.fongmi.android.tv.ui.activity.MusicSearchActivity;
import com.fongmi.android.tv.ui.adapter.MusicDownloadAdapter;
import com.fongmi.android.tv.ui.adapter.MusicPlaylistAdapter;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.custom.MusicLxSourceSheet;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 音乐统一首页（手机）：不用切换源——小酷/易听/酷听等真音乐站混排展示、一起搜索，
 * 每张卡带来源徽标；洛雪导入后并入统一搜索容灾（导入/管理入口在首页）。
 * 点歌单/分类直达播放页（现有行为保留）；收藏/最近/已下载为本地页签。
 * 数据走 main 逻辑层 MusicUnified（回调主线程、Token 切页取消、单源失败不拖垮整体，
 * 成人过滤在逻辑层内不绕过）。颜色与主程序统一：主紫底、浅紫卡片、深紫选中标签/徽标。
 */
public class MusicFragment extends BaseFragment implements MusicLxSourceSheet.Host {

    private enum Mode {BROWSE, FAVORITES, RECENT, DOWNLOADED}

    private FragmentMusicBinding binding;
    private MusicPlaylistAdapter playlistAdapter;
    private MusicTrackAdapter trackAdapter;
    private MusicDownloadAdapter downloadAdapter;
    private MusicMiniBar miniBar;
    private OnBackPressedCallback backCallback;

    private Mode mode = Mode.BROWSE;
    private final List<MusicUnified.Item> browseItems = new ArrayList<>();
    private final List<com.google.android.material.button.MaterialButton> categoryButtons = new ArrayList<>();
    private final List<com.google.android.material.button.MaterialButton> tabButtons = new ArrayList<>();
    private List<MusicUnified.Category> categories = new ArrayList<>();
    private MusicUnified.Category selectedCategory;
    /** 网格是否来自某分类（false=首页全部源推荐，推荐无分页）。 */
    private boolean categoryBrowsing;
    private List<MusicTrack> tracks = new ArrayList<>();

    private MusicUnified.Token homeToken;
    private MusicUnified.Token categoryToken;
    private MusicUnified.Token tracksToken;
    private boolean loading;
    private boolean loadingMore;
    private boolean homeLoaded;
    private int page = 1;
    private boolean hasMore;
    private List<MusicUnified.Item> pageBase = new ArrayList<>();
    private int failedSourceCount;
    private String audioSiteKeys = "";
    private Runnable retryAction;

    private final ActivityResultLauncher<String[]> lxFileLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null && isAdded()) MusicLxSourceSheet.importPickedFile(this, uri);
            });

    public static MusicFragment newInstance() {
        return new MusicFragment();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = FragmentMusicBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        playlistAdapter = new MusicPlaylistAdapter(this::openPlaylist);
        trackAdapter = new MusicTrackAdapter((list, position) -> MusicPlayer.play(list, position));
        downloadAdapter = new MusicDownloadAdapter(new MusicDownloadAdapter.Listener() {
            @Override
            public void onTrackClick(List<MusicTrack> list, int position) {
                // 已下载点播：队列为已下载列表、定位到点击的那首，本地文件播放并跳播放页
                // （播放页见 localPath 非空会把下载按钮置灰）。
                playAndOpen(list, position);
            }

            @Override
            public void onSelectionChanged(int selectedCount) {
                refreshDownloadBar();
            }
        });
        miniBar = new MusicMiniBar(binding.mini);
        buildCategories();
        refreshSourcePill();
        refreshSectionSources();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        // 本地页签时返回键先回浏览网格，不退出音乐页。
        backCallback = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                if (mode == Mode.DOWNLOADED && downloadAdapter.isSelecting()) {
                    downloadAdapter.setSelecting(false);
                } else {
                    showBrowse();
                }
            }
        };
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), backCallback);
        updateChrome();
        loadHome();
    }

    @Override
    protected void initEvent() {
        // 右上「全部源·N」不再切换源：点开洛雪导入/管理。
        binding.source.setOnClickListener(view -> MusicLxSourceSheet.show(this));
        binding.lxImport.setOnClickListener(view -> MusicLxSourceSheet.show(this));
        binding.lxManage.setOnClickListener(view -> MusicLxSourceSheet.show(this));
        binding.searchGo.setOnClickListener(view -> startSearch());
        binding.searchInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startSearch();
                return true;
            }
            return false;
        });
        binding.status.setOnClickListener(view -> {
            if (retryAction != null) retryAction.run();
        });
        binding.clearRecent.setOnClickListener(view -> {
            MusicRecent.clear();
            if (mode == Mode.RECENT) showRecent();
        });
        binding.downloadSelectAll.setOnClickListener(view -> downloadAdapter.selectAll());
        binding.downloadCancel.setOnClickListener(view -> downloadAdapter.setSelecting(false));
        binding.downloadDelete.setOnClickListener(view -> confirmDeleteDownloads());
        binding.recycler.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                if (dy <= 0 || mode != Mode.BROWSE || !categoryBrowsing
                        || loading || loadingMore || !hasMore) return;
                RecyclerView.LayoutManager manager = recyclerView.getLayoutManager();
                if (!(manager instanceof GridLayoutManager grid)) return;
                if (grid.findLastVisibleItemPosition() >= browseItems.size() - 6) {
                    page++;
                    loadCategoryPage(true);
                }
            }
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        if (binding == null) return;
        refreshSourcePill();
        refreshSectionSources();
        // 配置可能刚导入/切换：真音乐站集合变了或还没加载过就刷新混排首页。
        boolean sitesChanged = !audioSiteKeys.equals(currentAudioSiteKeys());
        if (sitesChanged || (!homeLoaded && !loading)) {
            if (mode == Mode.BROWSE) {
                categoryBrowsing = false;
                selectedCategory = null;
                loadHome();
            } else {
                homeLoaded = false;
            }
        } else if (mode == Mode.FAVORITES) {
            showFavorites();
        } else if (mode == Mode.RECENT) {
            showRecent();
        } else if (mode == Mode.DOWNLOADED) {
            showDownloaded();
        }
        updateChrome();
    }

    @Override
    public void onPause() {
        // 离开音乐页（切页签/进播放页）不拦截返回键，回来 onResume 再恢复。
        if (backCallback != null) backCallback.setEnabled(false);
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        cancelTokens();
        if (miniBar != null) miniBar.release();
        miniBar = null;
        binding = null;
        super.onDestroyView();
    }

    // ---------- 洛雪入口（MusicLxSourceSheet.Host） ----------

    @Override
    public Context context() {
        return getContext();
    }

    @Override
    public void pickJsFile() {
        // .js 的 MIME 不统一，用 */* 全列，选中后弹层按后缀校验。
        lxFileLauncher.launch(new String[]{"*/*"});
    }

    @Override
    public void onSourcesChanged() {
        // 导入/启停/删除后刷新全部源计数与来源清单；统一搜索下次搜索即并入洛雪。
        refreshSourcePill();
        refreshSectionSources();
    }

    // ---------- 全部源标识 ----------

    private String currentAudioSiteKeys() {
        StringBuilder builder = new StringBuilder();
        for (Site site : MusicT4.audioSites()) builder.append(site.getKey()).append(',');
        return builder.toString();
    }

    /** 顶部「全部源 · N」：N=真音乐站数 + 洛雪（有启用源算 1）。 */
    private void refreshSourcePill() {
        if (binding == null) return;
        int count = MusicLxSourceSheet.allSourceCount(MusicT4.audioSites().size());
        binding.source.setText("全部源 · " + count);
    }

    private void refreshSectionSources() {
        if (binding == null) return;
        List<String> labels = new ArrayList<>();
        for (Site site : MusicT4.audioSites()) {
            String label = MusicT4.shortName(site);
            if (!TextUtils.isEmpty(label) && !labels.contains(label)) labels.add(label);
        }
        if (MusicSourceManager.hasEnabledSources()) labels.add("洛雪");
        else if (MusicSourceManager.hasSources()) labels.add("洛雪（已停用）");
        else labels.add("洛雪（未导入）");
        String text = TextUtils.join(" · ", labels);
        if (failedSourceCount > 0) text += " · " + failedSourceCount + " 源加载失败";
        binding.sectionSources.setText(text);
    }

    // ---------- 首页混排 ----------

    private void loadHome() {
        if (homeToken != null) homeToken.cancel();
        audioSiteKeys = currentAudioSiteKeys();
        loading = true;
        retryAction = this::loadHome;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        homeToken = MusicUnified.loadHome(new MusicUnified.HomeCallback() {
            @Override
            public void onUpdate(MusicUnified.Home snapshot) {
                if (binding == null) return;
                if (!snapshot.categories.isEmpty() || !snapshot.items.isEmpty()) homeLoaded = true;
                failedSourceCount = snapshot.failedSources.size();
                refreshSourcePill();
                refreshSectionSources();
                updateCategories(snapshot.categories);
                if (mode == Mode.BROWSE && !categoryBrowsing) {
                    browseItems.clear();
                    browseItems.addAll(snapshot.items);
                    binding.sectionTitle.setText("全部源推荐");
                    refreshPlaylistAdapter();
                    if (!browseItems.isEmpty()) setStatus("");
                }
                if (snapshot.complete) {
                    loading = false;
                    if (mode == Mode.BROWSE && !categoryBrowsing && browseItems.isEmpty()) {
                        homeLoaded = false;
                        setRetryStatus(snapshot.categories.isEmpty()
                                ? "暂无可用音乐源，请检查订阅配置，或导入洛雪源后搜索"
                                : "全部源暂无内容");
                    }
                }
            }

            @Override
            public void onError(String message) {
                if (binding == null) return;
                loading = false;
                homeLoaded = false;
                refreshSourcePill();
                if (mode == Mode.BROWSE) setRetryStatus(message + "（仍可搜索或导入洛雪源）");
            }
        });
    }

    /** 分类标签只在集合变化时重建，避免陆续回调时闪烁/丢选中。 */
    private void updateCategories(List<MusicUnified.Category> latest) {
        if (latest == null || latest.isEmpty()) return;
        boolean same = latest.size() == categories.size();
        if (same) {
            for (int i = 0; i < latest.size(); i++) {
                if (!latest.get(i).id.equals(categories.get(i).id)) same = false;
            }
        }
        categories = new ArrayList<>(latest);
        // 选中分类换成最新快照对象（站点映射更全），按 id 对齐。
        if (selectedCategory != null) {
            for (MusicUnified.Category category : categories) {
                if (category.id.equals(selectedCategory.id)) selectedCategory = category;
            }
        } else if (!categoryBrowsing) {
            // 默认选中第一个分类标签（歌单），网格仍是全部源推荐（效果图）。
            selectedCategory = categories.get(0);
        }
        if (!same) buildCategories();
        else updateCategoryStyles();
    }

    private void buildCategories() {
        if (binding == null) return;
        binding.categories.removeAllViews();
        categoryButtons.clear();
        tabButtons.clear();
        for (int i = 0; i < categories.size(); i++) {
            int index = i;
            com.google.android.material.button.MaterialButton button = chip(categories.get(i).name);
            button.setOnClickListener(view -> selectCategory(index));
            categoryButtons.add(button);
            binding.categories.addView(button);
        }
        // 同一行接 收藏 / 最近 / 已下载（单行小药丸标签，顺序固定）。
        buildTabs();
        updateCategoryStyles();
    }

    /** 点分类：混排网格刷新该分类，并直达播放页播该分类歌曲（现有行为保留）。 */
    private void selectCategory(int index) {
        if (index < 0 || index >= categories.size()) return;
        MusicUnified.Category category = categories.get(index);
        if (mode != Mode.BROWSE) {
            mode = Mode.BROWSE;
            binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
            binding.recycler.setAdapter(playlistAdapter);
        }
        selectedCategory = category;
        categoryBrowsing = true;
        page = 1;
        hasMore = false;
        updateChrome();
        binding.sectionTitle.setText(category.name + " · 全部源");
        retryAction = () -> selectCategory(index);
        loadCategoryPage(false);
        if (tracksToken != null) tracksToken.cancel();
        tracksToken = MusicUnified.loadCategoryTracks(category, 30, new MusicUnified.TracksCallback() {
            @Override
            public void onSuccess(List<MusicTrack> list) {
                if (binding == null || mode != Mode.BROWSE || !isSelected(category)) return;
                playAndOpen(list);
            }

            @Override
            public void onError(String message) {
                if (binding == null || mode != Mode.BROWSE || !isSelected(category)) return;
                Notify.show("分类歌曲加载失败：" + message);
            }
        });
    }

    private boolean isSelected(MusicUnified.Category category) {
        return selectedCategory != null && category != null && selectedCategory.id.equals(category.id);
    }

    private void loadCategoryPage(boolean more) {
        MusicUnified.Category category = selectedCategory;
        if (category == null) return;
        if (categoryToken != null) categoryToken.cancel();
        pageBase = more ? new ArrayList<>(browseItems) : new ArrayList<>();
        if (more) loadingMore = true;
        else {
            loading = true;
            setStatus("");
        }
        int requestPage = page;
        categoryToken = MusicUnified.loadCategory(category, requestPage, new MusicUnified.CategoryCallback() {
            @Override
            public void onUpdate(MusicUnified.CategoryPage snapshot) {
                if (binding == null || mode != Mode.BROWSE || !isSelected(category)) return;
                // 陆续到达陆续上屏：本页快照替换本页段，前面页保留，按站+id 去重。
                List<MusicUnified.Item> merged = new ArrayList<>(pageBase);
                Set<String> seen = new HashSet<>();
                for (MusicUnified.Item item : merged) seen.add(item.siteKey + "|" + item.id());
                for (MusicUnified.Item item : snapshot.items) {
                    if (seen.add(item.siteKey + "|" + item.id())) merged.add(item);
                }
                browseItems.clear();
                browseItems.addAll(merged);
                hasMore = snapshot.hasMore;
                failedSourceCount = snapshot.failedSources.size();
                refreshSectionSources();
                refreshPlaylistAdapter();
                if (!browseItems.isEmpty()) setStatus("");
                if (snapshot.complete) {
                    loading = false;
                    loadingMore = false;
                    if (browseItems.isEmpty()) setRetryStatus("该分类暂无内容");
                }
            }

            @Override
            public void onError(String message) {
                if (binding == null || !isSelected(category)) return;
                loading = false;
                loadingMore = false;
                if (more) {
                    page = Math.max(1, page - 1);
                    Notify.show("加载更多失败：" + message);
                } else if (mode == Mode.BROWSE) {
                    setRetryStatus(message);
                }
            }
        });
    }

    private void updateCategoryStyles() {
        for (int i = 0; i < categoryButtons.size() && i < categories.size(); i++) {
            boolean selected = mode == Mode.BROWSE && selectedCategory != null
                    && categories.get(i).id.equals(selectedCategory.id);
            styleChip(categoryButtons.get(i), selected);
        }
    }

    private void refreshPlaylistAdapter() {
        List<MusicPlaylist> items = new ArrayList<>();
        List<String> badges = new ArrayList<>();
        for (MusicUnified.Item item : browseItems) {
            items.add(item.toPlaylist());
            badges.add(item.sourceLabel);
        }
        playlistAdapter.setItems(items, badges);
    }

    /** 点歌单直接播放：拉该源详情取全部歌曲，进播放页播第一首。 */
    private void openPlaylist(MusicPlaylist playlist) {
        MusicUnified.Item target = null;
        for (MusicUnified.Item item : browseItems) {
            if ((item.siteKey + "|" + item.id()).equals(playlist.id)) target = item;
        }
        if (target == null) return;
        setStatus("");
        if (tracksToken != null) tracksToken.cancel();
        tracksToken = MusicUnified.loadTracks(target, new MusicUnified.TracksCallback() {
            @Override
            public void onSuccess(List<MusicTrack> list) {
                if (binding == null) return;
                setStatus("");
                playAndOpen(list);
            }

            @Override
            public void onError(String message) {
                if (binding == null) return;
                Notify.show("歌单加载失败：" + message);
            }
        });
    }

    /** 统一搜索页：搜全部源（真音乐站 + 洛雪平台），结果合并展示。 */
    private void startSearch() {
        String keyword = binding.searchInput.getText().toString().trim();
        Intent intent = new Intent(requireContext(), MusicSearchActivity.class);
        if (!TextUtils.isEmpty(keyword)) intent.putExtra(MusicSearchActivity.EXTRA_KEYWORD, keyword);
        startActivity(intent);
    }

    // ---------- 本地页签：收藏 / 最近 / 已下载 ----------

    private void buildTabs() {
        for (com.google.android.material.button.MaterialButton old : tabButtons) {
            binding.categories.removeView(old);
        }
        tabButtons.clear();
        int[] labels = {R.string.music_favorites, R.string.music_recent, R.string.music_downloaded};
        Mode[] modes = {Mode.FAVORITES, Mode.RECENT, Mode.DOWNLOADED};
        for (int i = 0; i < modes.length; i++) {
            Mode target = modes[i];
            com.google.android.material.button.MaterialButton button = chip(getString(labels[i]));
            button.setOnClickListener(view -> {
                if (mode == target) showBrowse();
                else if (target == Mode.FAVORITES) showFavorites();
                else if (target == Mode.RECENT) showRecent();
                else showDownloaded();
            });
            tabButtons.add(button);
            binding.categories.addView(button);
        }
        updateTabs();
    }

    private void updateTabs() {
        Mode[] modes = {Mode.FAVORITES, Mode.RECENT, Mode.DOWNLOADED};
        for (int i = 0; i < tabButtons.size() && i < modes.length; i++) {
            styleChip(tabButtons.get(i), modes[i] == mode);
        }
    }

    private void showFavorites() {
        cancelTokens();
        mode = Mode.FAVORITES;
        updateChrome();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicFavorites.all();
        trackAdapter.setItems(list);
        setStatus(list.isEmpty() ? getString(R.string.music_favorites_empty) : "");
    }

    private void showRecent() {
        cancelTokens();
        mode = Mode.RECENT;
        updateChrome();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicRecent.all();
        trackAdapter.setItems(list);
        binding.clearRecent.setVisibility(list.isEmpty() ? View.GONE : View.VISIBLE);
        setStatus(list.isEmpty() ? getString(R.string.music_recent_empty) : "");
    }

    /** 已下载页：本地文件列表，点击跳播放页离线播放（队列为已下载列表），长按多选批量删除。 */
    private void showDownloaded() {
        cancelTokens();
        mode = Mode.DOWNLOADED;
        updateChrome();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(downloadAdapter);
        Task.execute(() -> {
            List<MusicTrack> list = MusicDownloads.all();
            App.post(() -> {
                if (binding == null || mode != Mode.DOWNLOADED) return;
                downloadAdapter.setItems(list);
                refreshDownloadBar();
                setStatus(list.isEmpty() ? getString(R.string.music_downloaded_empty) : "");
            });
        });
    }

    private void refreshDownloadBar() {
        if (binding == null) return;
        boolean show = mode == Mode.DOWNLOADED && downloadAdapter.isSelecting();
        binding.downloadBar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        int count = downloadAdapter.selectedTracks().size();
        binding.downloadInfo.setText(getString(R.string.music_downloaded_selected, count));
        binding.downloadDelete.setEnabled(count > 0);
    }

    private void confirmDeleteDownloads() {
        List<MusicTrack> selected = downloadAdapter.selectedTracks();
        if (selected.isEmpty()) return;
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.music_downloaded)
                .setMessage(getString(R.string.music_delete_confirm, selected.size()))
                .setNegativeButton(R.string.music_cancel, null)
                .setPositiveButton(R.string.music_delete_selected, (dialog, which) -> Task.execute(() -> {
                    int deleted = 0;
                    for (MusicTrack track : selected) if (MusicDownloads.remove(track)) deleted++;
                    int count = deleted;
                    App.post(() -> {
                        if (binding == null) return;
                        downloadAdapter.setSelecting(false);
                        Notify.show(getString(R.string.music_deleted, count));
                        if (mode == Mode.DOWNLOADED) showDownloaded();
                    });
                }))
                .show();
    }

    // ---------- 通用 ----------

    private void showBrowse() {
        mode = Mode.BROWSE;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        if (!categoryBrowsing) binding.sectionTitle.setText("全部源推荐");
        if (!browseItems.isEmpty() && homeLoaded) {
            refreshPlaylistAdapter();
            setStatus("");
        } else {
            categoryBrowsing = false;
            binding.sectionTitle.setText("全部源推荐");
            loadHome();
        }
    }

    /** 按当前模式切换各区块显隐与返回键拦截。 */
    private void updateChrome() {
        if (binding == null) return;
        boolean browse = mode == Mode.BROWSE;
        binding.searchRow.setVisibility(browse ? View.VISIBLE : View.GONE);
        binding.sectionHeader.setVisibility(browse ? View.VISIBLE : View.GONE);
        binding.lxRow.setVisibility(browse ? View.VISIBLE : View.GONE);
        binding.categoryScroll.setVisibility(View.VISIBLE);
        binding.detailHeader.setVisibility(View.GONE);
        binding.flagScroll.setVisibility(View.GONE);
        if (mode != Mode.RECENT) binding.clearRecent.setVisibility(View.GONE);
        if (mode != Mode.DOWNLOADED) {
            binding.downloadBar.setVisibility(View.GONE);
            if (downloadAdapter != null && downloadAdapter.isSelecting()) downloadAdapter.setSelecting(false);
        }
        if (backCallback != null) backCallback.setEnabled(!browse);
        updateTabs();
        updateCategoryStyles();
    }

    private void cancelTokens() {
        if (homeToken != null) homeToken.cancel();
        if (categoryToken != null) categoryToken.cancel();
        if (tracksToken != null) tracksToken.cancel();
        loading = false;
        loadingMore = false;
    }

    /** 播第一首并打开播放页（MusicPlayer.play 本身只起服务不跳页）。 */
    private void playAndOpen(List<MusicTrack> list) {
        playAndOpen(list, 0);
    }

    /** 以 list 为队列从 position 首开始播并打开播放页（已下载点播定位到点击的那首）。 */
    private void playAndOpen(List<MusicTrack> list, int position) {
        if (list == null || list.isEmpty() || binding == null) return;
        if (position < 0 || position >= list.size()) return;
        tracks = list;
        MusicPlayer.play(list, position);
        startActivity(new Intent(requireContext(), MusicPlayerActivity.class));
    }

    private com.google.android.material.button.MaterialButton chip(String text) {
        float density = getResources().getDisplayMetrics().density;
        com.google.android.material.button.MaterialButton button =
                new com.google.android.material.button.MaterialButton(requireContext());
        button.setText(text);
        button.setAllCaps(false);
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setTextSize(14);
        button.setCornerRadius((int) (19 * density));
        button.setPadding((int) (15 * density), 0, (int) (15 * density), 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, (int) (38 * density));
        params.setMarginEnd((int) (8 * density));
        button.setLayoutParams(params);
        styleChip(button, false);
        return button;
    }

    private void styleChip(com.google.android.material.button.MaterialButton button, boolean selected) {
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(selected ? 0xFF2D145E : 0xFF7B6AD6));
        button.setTextColor(selected ? 0xFFFFFFFF : 0xFFEDE9FF);
        button.setStrokeColor(android.content.res.ColorStateList.valueOf(0xFF8B7BE0));
        button.setStrokeWidth(selected ? 0 : 1);
    }

    private void setRetryStatus(String text) {
        setStatus(text + "\n点击重试");
    }

    private void setStatus(String text) {
        if (binding == null) return;
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }
}
