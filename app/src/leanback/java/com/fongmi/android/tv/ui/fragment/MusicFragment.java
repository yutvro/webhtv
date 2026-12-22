package com.fongmi.android.tv.ui.fragment;

import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.FragmentMusicBinding;
import com.fongmi.android.tv.music.MusicDownloads;
import com.fongmi.android.tv.music.MusicFavorites;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicRecent;
import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.adapter.MusicDownloadAdapter;
import com.fongmi.android.tv.ui.adapter.MusicPlaylistAdapter;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.activity.MusicPlayerActivity;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

/**
 * 音乐统一首页（浅色流光版，Lin 选定基调保留）：不用切换源，全部真音乐源
 * （小酷/易听/酷听 + 洛雪候选）混排展示、统一搜索，逻辑走 main 的 MusicUnified，
 * 卡片/搜索行带来源与音质徽标（主程序紫 #6A5ACD），左上只留「全部源」标识。
 * 点歌单/分类直达播放；收藏/最近/已下载为本地页签，已下载点播本地文件、长按多选批量删除。
 * TV 适配：歌单 5 列、歌曲/搜索/已下载双列，页签/搜索/列表项均可遥控聚焦（蓝圈焦点环），
 * 切分类/搜索取消旧 Token，迟到回调不串页；返回逐级由 backCallback 处理。
 */
public class MusicFragment extends BaseFragment {

    private enum Mode {BROWSE, SEARCH, DETAIL, FAVORITES, RECENT, DOWNLOADED}

    private Mode mode = Mode.BROWSE;
    private FragmentMusicBinding binding;
    private MusicPlaylistAdapter playlistAdapter;
    private MusicTrackAdapter trackAdapter;
    private MusicDownloadAdapter downloadAdapter;
    private MusicMiniBar miniBar;
    private OnBackPressedCallback backCallback;

    // 统一数据：categories 为合并分类，browseItems 为当前网格（首页混排或某分类混排），
    // homeItems 为首页混排快照（退搜索/回浏览恢复用，不重新拉）。
    private List<MusicUnified.Category> categories = new ArrayList<>();
    private final List<MusicUnified.Item> browseItems = new ArrayList<>();
    private List<MusicUnified.Item> homeItems = new ArrayList<>();
    private String currentCategoryId = "";
    private boolean homeComplete;
    private boolean pendingCategoriesBuild;
    private boolean hasMore;
    private List<MusicTrack> tracks = new ArrayList<>();
    // MusicUnified 请求令牌：首页/分类页/搜索/点播各一条，切页取消旧的，迟到回调被抑制不串页。
    private MusicUnified.Token homeToken;
    private MusicUnified.Token pageToken;
    private MusicUnified.Token searchToken;
    private MusicUnified.Token playToken;
    private MusicUnified.Token moreToken;
    private final List<com.google.android.material.button.MaterialButton> categoryButtons = new ArrayList<>();
    private final List<com.google.android.material.button.MaterialButton> tabButtons = new ArrayList<>();

    private boolean loading;
    private boolean loadingMore;
    // 加载更多独立代次：每轮一个 token，取消/超时/切分类/切源/onResume 都递增作废，
    // 迟到回调凭 token 失效被丢弃，不会误清新一轮的 loadingMore。
    private int loadingMoreGeneration;
    private Runnable loadingMoreTimeout;
    private boolean resumed;
    private static final long LOADING_MORE_TIMEOUT_MS = 30_000L;
    private boolean homeLoaded;
    private int page = 1;
    private String searchKeyword = "";
    private int generation;
    // 空/失败自动重试与默认分类回退（不缓存空结果，避免切回来永远空白）。
    // autoAdvanceCategory 只由初始自动加载（loadHome 首个分类及其自动往后找）置位；
    // 手动点分类/搜索/本地页签/程序恢复一律清掉，空/失败只显示可重试，不自动跳下一分类。
    private boolean autoAdvanceCategory;
    private Runnable retryAction;
    // 用户点分类页签时置位：分类歌曲加载完直接进播放页播第一首，队列为该分类全部歌曲。
    private boolean autoPlayCategory;
    // 播放意图代次：点分类/歌单的异步加载凭此 token 决定能否进播放页。
    // onPause（返回离开/进播放页）递增作废，迟到回调丢弃，不再把用户拽进新播放页叠旧页；
    // 新一次点击发新 token，旧回调同样失效。只作废播放意图，不丢弃分类列表本身的加载结果。
    private int playIntentGeneration;
    private int categoryPlayToken;
    // 跳迷你条前的焦点（菜单键/顶行上/网格末行下进入时保存，返回/菜单/上键恢复原位置）。
    private View focusBeforeMini;
    private int focusBeforeMiniPosition = RecyclerView.NO_POSITION;
    private Mode focusBeforeMiniMode;
    // 最近一次网格焦点（模式+位置）：adapter 重建/删除/加载更多后焦点被回收时按原位救回，不瞬移顶部。
    private int lastGridPosition = RecyclerView.NO_POSITION;
    private Mode lastGridMode;
    private ViewTreeObserver.OnGlobalFocusChangeListener focusTracker;

    public static MusicFragment newInstance() {
        return new MusicFragment();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = FragmentMusicBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        playlistAdapter = new MusicPlaylistAdapter(this::openDetail);
        trackAdapter = new MusicTrackAdapter((list, position) -> {
            // 统一搜索点歌直达播放页（toPlayableTrack 多源候选入队容灾）；收藏/最近保持原地播放。
            if (mode == Mode.SEARCH) playAndOpen(list, position);
            else MusicPlayer.play(list, position);
        });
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
        // 迷你条因停播隐藏时若焦点在条内，救回列表/页签，焦点环不消失。
        miniBar.setOnHiddenListener(this::ensureVisibleFocus);
        focusTracker = (oldFocus, newFocus) -> {
            if (binding != null && newFocus != null && newFocus.getParent() == binding.recycler) {
                int position = binding.recycler.getChildAdapterPosition(newFocus);
                if (position != RecyclerView.NO_POSITION) {
                    lastGridPosition = position;
                    lastGridMode = mode;
                }
            }
        };
        binding.getRoot().getViewTreeObserver().addOnGlobalFocusChangeListener(focusTracker);
        buildTabs();
        refreshSource();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
        binding.recycler.setAdapter(playlistAdapter);
        // 详情/本地页签时返回键先回浏览网格，不退出音乐页。
        backCallback = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                if (mode == Mode.DOWNLOADED && downloadAdapter.isSelecting()) {
                    downloadAdapter.setSelecting(false);
                    restoreGridFocusLater(Mode.DOWNLOADED);
                } else {
                    Mode previous = mode;
                    if (previous == Mode.SEARCH) {
                        exitSearch();
                        return;
                    }
                    showBrowse();
                    // 返回浏览后焦点落回刚才的本地页签（详情则回网格原位），不因 adapter 换绑丢失。
                    com.google.android.material.button.MaterialButton tab = tabButton(previous);
                    if (tab != null) restoreFocus(tab);
                    else restoreGridFocusLater(Mode.BROWSE);
                }
            }
        };
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), backCallback);
        loadHome();
        binding.getRoot().post(this::requestInitialFocus);
    }

    @Override
    protected void initEvent() {
        wireRowLeftRight(sourceRowViews());
        // 「全部源」只是标识，不可点、不进焦点链（不用切换源）。
        binding.searchGo.setOnClickListener(view -> startSearch());
        // TV：搜索框聚焦后按 OK 弹软键盘（方向键不拦截，照常移焦）。
        binding.searchInput.setOnKeyListener((view, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER && keyCode != KeyEvent.KEYCODE_ENTER
                    && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
            InputMethodManager imm = (InputMethodManager) requireContext()
                    .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(binding.searchInput, InputMethodManager.SHOW_IMPLICIT);
            return true;
        });
        binding.searchInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startSearch();
                return true;
            }
            return false;
        });
        binding.status.setOnClickListener(view -> {
            // A4：本地页签的空状态文案不是重试入口，OK 不触发旧 retryAction。
            if (mode == Mode.FAVORITES || mode == Mode.RECENT || mode == Mode.DOWNLOADED) return;
            if (retryAction != null) retryAction.run();
        });
        binding.detailBack.setOnClickListener(view -> { showBrowse(); restoreGridFocusLater(Mode.BROWSE); });
        binding.playAll.setOnClickListener(view -> {
            if (!tracks.isEmpty()) MusicPlayer.play(tracks, 0);
        });
        binding.clearRecent.setOnClickListener(view -> {
            MusicRecent.clear();
            if (mode == Mode.RECENT) showRecent();
            // A4：清空后按钮本身隐藏，焦点救回「最近」页签，不消失。
            restoreFocus(tabButton(Mode.RECENT));
        });
        binding.downloadSelectAll.setOnClickListener(view -> downloadAdapter.selectAll());
        binding.downloadCancel.setOnClickListener(view -> {
            downloadAdapter.setSelecting(false);
            // A4：多选栏隐藏后焦点救回已下载列表原位（空则页签）。
            restoreGridFocusLater(Mode.DOWNLOADED);
        });
        binding.downloadDelete.setOnClickListener(view -> confirmDeleteDownloads());
        binding.recycler.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                if (dy <= 0 || mode != Mode.BROWSE || loading || loadingMore || !hasMore) return;
                RecyclerView.LayoutManager manager = recyclerView.getLayoutManager();
                if (!(manager instanceof GridLayoutManager grid)) return;
                if (grid.findLastVisibleItemPosition() >= browseItems.size() - 6) loadMore();
            }
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        if (binding == null) return;
        // 从播放页等处返回：上一轮加载更多若还没回来直接作废清标志（页码未推进，
        // 末行再向下会重试同一页），不让 loadingMore 卡死把向下键变死键进不了迷你条。
        // 若回调已在离开期间完成并追加，这里只是无副作用地递增代次。
        cancelLoadingMore();
        refreshSource();
        // 配置可能刚导入：还没加载成功过就（重新）拉统一首页；已加载的混排/分类/搜索结果保留。
        if (!homeLoaded && !loading && mode == Mode.BROWSE) {
            loadHome();
        } else if (mode == Mode.FAVORITES) {
            showFavorites();
        } else if (mode == Mode.RECENT) {
            showRecent();
        } else if (mode == Mode.DOWNLOADED) {
            showDownloaded();
        }
        updateChrome();
        // A4：从播放页返回已下载等页签，焦点丢失/落在隐藏控件时救回可见控件。
        ensureVisibleFocus();
    }

    @Override
    public void onPause() {
        resumed = false;
        // 离开音乐页即取消未完成的「加载完进播放页」意图：迟到回调凭 token 失效被丢弃。
        playIntentGeneration++;
        autoPlayCategory = false;
        // 离开音乐页（切页签/进播放页）不拦截返回键，回来 onResume 再恢复。
        if (backCallback != null) backCallback.setEnabled(false);
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        generation++;
        cancelLoadingMore();
        cancelToken(homeToken);
        cancelToken(pageToken);
        cancelToken(searchToken);
        cancelToken(playToken);
        homeToken = pageToken = searchToken = playToken = null;
        if (binding != null && focusTracker != null) {
            binding.getRoot().getViewTreeObserver().removeOnGlobalFocusChangeListener(focusTracker);
        }
        focusTracker = null;
        if (miniBar != null) miniBar.release();
        miniBar = null;
        binding = null;
        super.onDestroyView();
    }

    // ---------- 全部源（无切换） ----------

    /** 左上「全部源」标识：全部真音乐源混排 + 洛雪候选，不再选源/切换。 */
    private void refreshSource() {
        if (binding == null) return;
        binding.source.setText("全部源");
        binding.source.setFocusable(false);
        binding.source.setClickable(false);
    }

    private static void cancelToken(MusicUnified.Token token) {
        if (token != null) token.cancel();
    }

    /** 切分类/搜索/本地页签时作废在途的分类页与搜索请求，迟到回调不串页。 */
    private void cancelPageAndSearch() {
        cancelToken(pageToken);
        cancelToken(searchToken);
        pageToken = null;
        searchToken = null;
    }

    // ---------- 本地页签：收藏 / 最近 / 已下载 ----------

    private void buildTabs() {
        // 页签与分类同一行：buildCategories 重建时先清 tabButtons，这里只追加。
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
        generation++;
        cancelPageAndSearch();
        loading = false;
        cancelLoadingMore();
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        retryAction = null;
        mode = Mode.FAVORITES;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicFavorites.all();
        trackAdapter.setItems(list);
        setStatus(list.isEmpty() ? getString(R.string.music_favorites_empty) : "");
        ensureVisibleFocus();
    }

    private void showRecent() {
        generation++;
        cancelPageAndSearch();
        loading = false;
        cancelLoadingMore();
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        retryAction = null;
        mode = Mode.RECENT;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicRecent.all();
        trackAdapter.setItems(list);
        binding.clearRecent.setVisibility(list.isEmpty() ? View.GONE : View.VISIBLE);
        setStatus(list.isEmpty() ? getString(R.string.music_recent_empty) : "");
        ensureVisibleFocus();
    }

    /** 已下载页：本地文件列表，点击跳播放页离线播放（队列为已下载列表），长按多选批量删除。 */
    private void showDownloaded() {
        generation++;
        cancelPageAndSearch();
        loading = false;
        cancelLoadingMore();
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        retryAction = null;
        mode = Mode.DOWNLOADED;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        binding.recycler.setAdapter(downloadAdapter);
        Task.execute(() -> {
            List<MusicTrack> list = MusicDownloads.all();
            App.post(() -> {
                if (binding == null || mode != Mode.DOWNLOADED) return;
                downloadAdapter.setItems(list);
                refreshDownloadBar();
                setStatus(list.isEmpty() ? getString(R.string.music_downloaded_empty) : "");
                // A4：删除/返回后列表重建，焦点丢失时救回首项或已下载页签。
                ensureVisibleFocus();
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
        // 删除键变灰时若焦点在它上面，移到取消键，焦点环不落在禁用控件上。
        if (count == 0 && binding.downloadDelete.hasFocus()) restoreFocus(binding.downloadCancel);
    }

    private void confirmDeleteDownloads() {
        List<MusicTrack> selected = downloadAdapter.selectedTracks();
        if (selected.isEmpty()) return;
        new MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_WebHTV_LightDialog)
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
                        // 焦点由 showDownloaded 重载后的 ensureVisibleFocus 按原位救回（删空则落页签）。
                        Notify.show(getString(R.string.music_deleted, count));
                        if (mode == Mode.DOWNLOADED) showDownloaded();
                    });
                }))
                .show();
    }

    // ---------- 浏览：统一分类 + 混排歌单网格 ----------

    private void showBrowse() {
        mode = Mode.BROWSE;
        generation++;
        loading = false;
        cancelLoadingMore();
        autoPlayCategory = false;
        updateChrome();
        if (pendingCategoriesBuild) {
            pendingCategoriesBuild = false;
            buildCategories();
        }
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
        binding.recycler.setAdapter(playlistAdapter);
        if (!browseItems.isEmpty()) {
            // 保留之前浏览内容（首页混排或某分类）：本地页签/搜索回来直接恢复网格，不空白。
            refreshPlaylistAdapter();
            setStatus("");
        } else if (!homeItems.isEmpty()) {
            browseItems.addAll(homeItems);
            refreshPlaylistAdapter();
            setStatus("");
        } else if (!categories.isEmpty()) {
            int index = categoryIndex(currentCategoryId);
            selectCategory(index >= 0 ? index : 0);
        } else {
            loadHome();
        }
    }

    /** 按当前模式切换各区块显隐与返回键拦截。 */
    private void updateChrome() {
        if (binding == null) return;
        boolean browse = mode == Mode.BROWSE;
        boolean detail = mode == Mode.DETAIL;
        binding.searchRow.setVisibility(browse || mode == Mode.SEARCH ? View.VISIBLE : View.GONE);
        binding.categoryScroll.setVisibility(detail ? View.GONE : View.VISIBLE);
        binding.detailHeader.setVisibility(detail ? View.VISIBLE : View.GONE);
        if (!detail) binding.flagScroll.setVisibility(View.GONE);
        if (mode != Mode.RECENT) binding.clearRecent.setVisibility(View.GONE);
        if (mode != Mode.DOWNLOADED) {
            binding.downloadBar.setVisibility(View.GONE);
            if (downloadAdapter != null && downloadAdapter.isSelecting()) downloadAdapter.setSelecting(false);
        }
        if (backCallback != null) backCallback.setEnabled(!browse);
        updateTabs();
        updateCategoryStyles();
    }

    /**
     * 统一首页：全部真音乐源并行拉取、陆续混排回调。未选分类时网格即首页混排；
     * 已选分类/在搜索/本地页签时只更新分类与首页快照，不抢当前网格与焦点。
     */
    private void loadHome() {
        cancelToken(homeToken);
        cancelLoadingMore();
        loading = true;
        homeComplete = false;
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        retryAction = this::loadHome;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        homeToken = MusicUnified.loadHome(new MusicUnified.HomeCallback() {
            @Override
            public void onUpdate(MusicUnified.Home snapshot) {
                if (binding == null) return;
                homeItems = snapshot.items == null ? new ArrayList<>() : snapshot.items;
                homeComplete = snapshot.complete;
                boolean categoriesChanged = !sameCategoryNames(categories, snapshot.categories);
                categories = snapshot.categories == null ? new ArrayList<>() : snapshot.categories;
                if (categoriesChanged && mode == Mode.BROWSE) buildCategories();
                else if (categoriesChanged) pendingCategoriesBuild = true; // 本地/搜索页不重建页签抢焦点，回浏览再建
                else updateCategoryStyles();
                homeLoaded = !categories.isEmpty() || !homeItems.isEmpty();
                if (mode == Mode.BROWSE && currentCategoryId.isEmpty() && TextUtils.isEmpty(searchKeyword)) {
                    browseItems.clear();
                    browseItems.addAll(homeItems);
                    refreshPlaylistAdapter();
                    if (!browseItems.isEmpty()) setStatus("");
                    ensureVisibleFocus();
                }
                if (!snapshot.complete) return;
                loading = false;
                if (mode != Mode.BROWSE || !currentCategoryId.isEmpty()
                        || !TextUtils.isEmpty(searchKeyword)) return;
                if (browseItems.isEmpty() && categories.isEmpty()) {
                    setRetryStatus(failedText("暂无可用音乐内容", snapshot.failedSources));
                } else if (browseItems.isEmpty()) {
                    // 首页无混排歌单但有分类：自动落第一个分类（不自动播，空了往后找）。
                    selectCategory(0, false, true);
                } else if (!snapshot.failedSources.isEmpty()) {
                    Notify.show("部分音乐源加载失败：" + String.join("、", snapshot.failedSources));
                }
            }

            @Override
            public void onError(String message) {
                if (binding == null) return;
                loading = false;
                homeComplete = true;
                homeLoaded = false;
                if (mode == Mode.BROWSE) setRetryStatus(message);
            }
        });
    }

    private boolean sameCategoryNames(List<MusicUnified.Category> a, List<MusicUnified.Category> b) {
        if (a == null || b == null) return a == b;
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).id.equals(b.get(i).id)) return false;
        return true;
    }

    private int categoryIndex(String categoryId) {
        if (TextUtils.isEmpty(categoryId)) return -1;
        for (int i = 0; i < categories.size(); i++) {
            if (categories.get(i).id.equals(categoryId)) return i;
        }
        return -1;
    }

    private static String failedText(String base, List<String> failedSources) {
        if (failedSources == null || failedSources.isEmpty()) return base;
        return base + "（" + String.join("；", failedSources) + "）";
    }

    private void setRetryStatus(String text) {
        setStatus(text + "\n点击重试");
        // 只有可重试的失败文案可聚焦，OK 才有动作（A4）。
        if (binding != null) {
            binding.status.setFocusable(true);
            binding.status.setClickable(true);
        }
    }

    private void buildCategories() {
        binding.categories.removeAllViews();
        categoryButtons.clear();
        tabButtons.clear();
        for (int i = 0; i < categories.size(); i++) {
            int index = i;
            com.google.android.material.button.MaterialButton button = chip(categories.get(i).name);
            button.setOnClickListener(view -> selectCategory(index, true, false));
            categoryButtons.add(button);
            binding.categories.addView(button);
        }
        // 同一行接 收藏 / 最近 / 已下载（单行页签，顺序固定）。
        buildTabs();
        updateCategoryStyles();
        wireRowLeftRight(tabRowViews());
        // 重建页签会带走旧焦点：焦点丢失/脱离时救回当前页签或初始焦点。
        ensureVisibleFocus();
    }

    /** 程序恢复（回浏览/退搜索）：不自动播、不自动跳下一分类，空/失败显示可重试。 */
    private void selectCategory(int index) {
        selectCategory(index, false, false);
    }

    /**
     * 点分类：网格换成该分类各源混排（带来源徽标）陆续到达；
     * 手动点（autoPlay）同时并行汇总分类歌曲直达播放，不等网格全部到齐。
     *
     * @param autoPlay         是否直达播放（只有手动点分类为 true）
     * @param allowAutoAdvance 空/失败是否自动往后找分类（只有初始自动加载为 true）
     */
    private void selectCategory(int index, boolean autoPlay, boolean allowAutoAdvance) {
        if (index < 0 || index >= categories.size()) return;
        MusicUnified.Category category = categories.get(index);
        cancelLoadingMore();
        cancelPageAndSearch();
        // 从收藏/最近/已下载/搜索点分类也要回首页网格。
        if (mode != Mode.BROWSE) {
            mode = Mode.BROWSE;
            updateChrome();
            binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
            binding.recycler.setAdapter(playlistAdapter);
        }
        autoAdvanceCategory = allowAutoAdvance;
        autoPlayCategory = autoPlay;
        // 手动点分类发新播放意图 token；非自动播的切换作废旧意图，旧分类迟到回调不能再开播放页。
        categoryPlayToken = ++playIntentGeneration;
        retryAction = () -> selectCategory(index, autoPlay, false);
        searchKeyword = "";
        currentCategoryId = category.id;
        page = 1;
        hasMore = false;
        updateCategoryStyles();
        if (autoPlay) playCategoryTracks(category, categoryPlayToken);
        loadCategoryPage(category, 1, false);
    }

    private void updateCategoryStyles() {
        for (int i = 0; i < categoryButtons.size() && i < categories.size(); i++) {
            boolean selected = mode == Mode.BROWSE && TextUtils.isEmpty(searchKeyword)
                    && categories.get(i).id.equals(currentCategoryId);
            styleChip(categoryButtons.get(i), selected);
        }
    }

    /** 拉统一分类一页混排歌单；more=true 时追加到现有网格（页码成功才推进）。 */
    private void loadCategoryPage(MusicUnified.Category category, int requestPage, boolean more) {
        int moreToken = more ? beginLoadingMore() : 0;
        if (!more) {
            loading = true;
            setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        }
        MusicUnified.Token token = MusicUnified.loadCategory(category, requestPage,
                new MusicUnified.CategoryCallback() {
                    @Override
                    public void onUpdate(MusicUnified.CategoryPage snapshot) {
                        if (more && moreToken != loadingMoreGeneration) return;
                        if (binding == null || mode != Mode.BROWSE
                                || !category.id.equals(currentCategoryId)
                                || !TextUtils.isEmpty(searchKeyword)) {
                            if (more) finishLoadingMore(moreToken);
                            return;
                        }
                        if (!more) {
                            browseItems.clear();
                            browseItems.addAll(snapshot.items);
                        } else if (snapshot.complete) {
                            // 追加只在整页到齐时做一次，避免陆续回调把同一页重复追加。
                            for (MusicUnified.Item item : snapshot.items) {
                                boolean exists = false;
                                for (MusicUnified.Item old : browseItems) {
                                    if (old.siteKey.equals(item.siteKey) && old.id().equals(item.id())) {
                                        exists = true;
                                        break;
                                    }
                                }
                                if (!exists) browseItems.add(item);
                            }
                        } else {
                            return; // more 的中间快照不追加，等 complete
                        }
                        hasMore = snapshot.hasMore;
                        refreshPlaylistAdapter();
                        if (!browseItems.isEmpty()) setStatus("");
                        ensureVisibleFocus();
                        if (!snapshot.complete) return;
                        if (more) {
                            finishLoadingMore(moreToken);
                            if (!snapshot.items.isEmpty()) page = requestPage;
                            else hasMore = false; // 空页视为到末尾，末行向下可进迷你条
                            return;
                        }
                        loading = false;
                        if (browseItems.isEmpty()) handleEmptyCategory(category, snapshot.failedSources);
                    }

                    @Override
                    public void onError(String message) {
                        if (more && moreToken != loadingMoreGeneration) return;
                        if (binding == null || mode != Mode.BROWSE
                                || !category.id.equals(currentCategoryId)) {
                            if (more) finishLoadingMore(moreToken);
                            return;
                        }
                        if (more) {
                            finishLoadingMore(moreToken);
                            Notify.show(message);
                            return;
                        }
                        loading = false;
                        if (!advanceCategory()) setRetryStatus(message);
                    }
                });
        if (more) this.moreToken = token;
        else pageToken = token;
    }

    /**
     * 分类空结果：只有初始自动加载才自动切下一个分类；手动点/程序恢复的分类
     * 停在本分类显示空状态可点击重试，不自动跳、不自动播下一分类。不缓存空。
     */
    private void handleEmptyCategory(MusicUnified.Category category, List<String> failedSources) {
        if (advanceCategory()) return;
        autoPlayCategory = false;
        browseItems.clear();
        playlistAdapter.setItems(new ArrayList<>());
        setRetryStatus(failedText("「" + category.name + "」暂无内容", failedSources));
    }

    private boolean advanceCategory() {
        if (!autoAdvanceCategory) return false;
        int current = categoryIndex(currentCategoryId);
        if (current >= 0 && current + 1 < categories.size()) {
            // 自动往后找只发生在初始自动加载，永不自动播放找到的分类。
            selectCategory(current + 1, false, true);
            return true;
        }
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        return false;
    }

    // ---------- 统一搜索：全部源 + 洛雪合并行，点歌直达播放 ----------

    private void startSearch() {
        String keyword = binding.searchInput.getText().toString().trim();
        if (TextUtils.isEmpty(keyword)) return;
        cancelLoadingMore();
        cancelPageAndSearch();
        cancelToken(playToken);
        playToken = null;
        playIntentGeneration++;
        mode = Mode.SEARCH;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        binding.recycler.setAdapter(trackAdapter);
        trackAdapter.setItems(new ArrayList<>());
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        retryAction = this::startSearch;
        searchKeyword = keyword;
        loading = true;
        updateCategoryStyles();
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        searchToken = MusicUnified.search(keyword, new MusicUnified.SearchCallback() {
            @Override
            public void onUpdate(MusicUnified.SearchResult snapshot) {
                if (binding == null || mode != Mode.SEARCH || !keyword.equals(searchKeyword)) return;
                List<MusicTrack> list = new ArrayList<>();
                if (snapshot.tracks != null) {
                    for (MusicUnified.UnifiedTrack track : snapshot.tracks) {
                        // 多源候选挂在 playable 上，播放解析逐个容灾；行徽标由 adapter 读候选来源。
                        list.add(track.toPlayableTrack());
                    }
                }
                tracks = list;
                trackAdapter.setItems(list);
                if (!list.isEmpty()) setStatus("");
                ensureVisibleFocus();
                if (!snapshot.complete) return;
                loading = false;
                if (list.isEmpty()) {
                    setRetryStatus(failedText(getString(R.string.music_empty), snapshot.failedSources));
                }
            }

            @Override
            public void onError(String message) {
                if (binding == null || mode != Mode.SEARCH || !keyword.equals(searchKeyword)) return;
                loading = false;
                setRetryStatus(message);
            }
        });
    }

    private void loadMore() {
        if (loading || loadingMore || mode != Mode.BROWSE || !hasMore) return;
        int index = categoryIndex(currentCategoryId);
        if (index < 0) return; // 首页混排/搜索无分页
        // 不预先 page++：请求 page+1，成功回调才把 page 推进到该页；
        // 失败/超时/取消 page 不动，下次重试同一页，不跳过一页。
        loadCategoryPage(categories.get(index), page + 1, true);
    }

    /** 开始一轮加载更多：发新 token 并挂超时看门狗，返回 token 供回调核对。 */
    private int beginLoadingMore() {
        cancelLoadingMoreTimeout();
        int token = ++loadingMoreGeneration;
        loadingMore = true;
        Runnable timeout = () -> {
            if (token != loadingMoreGeneration) return;
            // 超时视为本轮失败：清标志并作废 token，迟到回调被丢弃；
            // page 从未推进，下次向下/滚动重试同一页。
            loadingMoreGeneration++;
            loadingMore = false;
            loadingMoreTimeout = null;
            cancelToken(moreToken);
            moreToken = null;
            if (resumed && binding != null && mode == Mode.BROWSE) {
                Notify.show("加载更多超时，可再次向下重试");
            }
        };
        loadingMoreTimeout = timeout;
        App.post(timeout, LOADING_MORE_TIMEOUT_MS);
        return token;
    }

    /** 本轮加载更多正常结束（成功/失败）：只清自己这一轮，迟到回调返回 false 不动新一轮。 */
    private boolean finishLoadingMore(int token) {
        if (token != loadingMoreGeneration) return false;
        loadingMoreGeneration++;
        loadingMore = false;
        cancelLoadingMoreTimeout();
        moreToken = null;
        return true;
    }

    /**
     * 作废在途加载更多并清标志：onResume 返回、切分类/搜索/本地页签、
     * 进播放页、销毁视图等路径统一走这里，迟到回调凭 token 失效被丢弃。
     */
    private void cancelLoadingMore() {
        loadingMoreGeneration++;
        loadingMore = false;
        cancelLoadingMoreTimeout();
        cancelToken(moreToken);
        moreToken = null;
    }

    private void cancelLoadingMoreTimeout() {
        if (loadingMoreTimeout != null) App.removeCallbacks(loadingMoreTimeout);
        loadingMoreTimeout = null;
    }

    private void refreshPlaylistAdapter() {
        List<MusicPlaylist> items = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (MusicUnified.Item item : browseItems) {
            items.add(item.toPlaylist());
            labels.add(item.sourceLabel);
        }
        playlistAdapter.setItems(items, labels);
    }

    // ---------- 点歌单/分类直达播放 ----------

    /** 点混排歌单直接播放：拉该源详情取全部歌曲，进播放页播第一首，不进二级选歌页。 */
    private void openDetail(MusicPlaylist item) {
        MusicUnified.Item target = null;
        for (MusicUnified.Item candidate : browseItems) {
            if ((candidate.siteKey + "|" + candidate.id()).equals(item.id)) target = candidate;
        }
        if (target == null) return;
        // 手动点歌单介入：作废在途加载更多/分类自动推进，回来不卡标志、不自动跳分类。
        cancelLoadingMore();
        loading = false;
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        cancelToken(playToken);
        retryAction = () -> openDetail(item);
        int playIntent = ++playIntentGeneration;
        playToken = MusicUnified.loadTracks(target, new MusicUnified.TracksCallback() {
            @Override
            public void onSuccess(List<MusicTrack> list) {
                if (binding == null || !resumed || playIntent != playIntentGeneration) return;
                if (list == null || list.isEmpty()) {
                    setStatus(getString(R.string.music_empty));
                    return;
                }
                setStatus("");
                playAndOpen(list);
            }

            @Override
            public void onError(String message) {
                if (binding == null || !resumed || playIntent != playIntentGeneration) return;
                setRetryStatus(message);
            }
        });
    }

    /**
     * 点分类直接播放：汇总该分类混排歌单（前 30 个）全部歌曲为播放队列，
     * 进播放页播第一首；与网格加载并行，期间切走/返回凭播放意图 token 丢弃迟到结果。
     */
    private void playCategoryTracks(MusicUnified.Category category, int playIntent) {
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        cancelToken(playToken);
        playToken = MusicUnified.loadCategoryTracks(category, 30, new MusicUnified.TracksCallback() {
            @Override
            public void onSuccess(List<MusicTrack> list) {
                if (binding == null || mode != Mode.BROWSE) return;
                if (!resumed || playIntent != playIntentGeneration) return;
                if (list == null || list.isEmpty()) {
                    setRetryStatus(getString(R.string.music_empty));
                    return;
                }
                setStatus("");
                playAndOpen(list);
            }

            @Override
            public void onError(String message) {
                if (binding == null || mode != Mode.BROWSE) return;
                if (!resumed || playIntent != playIntentGeneration) return;
                setRetryStatus(message);
            }
        });
    }

    /** 播第一首并打开播放页（MusicPlayer.play 本身只起服务不跳页）。 */
    private void playAndOpen(List<MusicTrack> list) {
        playAndOpen(list, 0);
    }

    /** 以 list 为队列从 position 首开始播并打开播放页（已下载/搜索点播定位到点击的那首）。 */
    private void playAndOpen(List<MusicTrack> list, int position) {
        if (list == null || list.isEmpty() || binding == null) return;
        if (position < 0 || position >= list.size()) return;
        // 进播放页前作废在途加载更多，返回时标志已清、页码未推进可重试同一页。
        cancelLoadingMore();
        tracks = list;
        MusicPlayer.play(list, position);
        startActivity(new Intent(requireContext(), MusicPlayerActivity.class));
    }

    // ---------- TV 遥控焦点图（MusicActivity.dispatchKeyEvent 转发，只处理按下） ----------
    //
    // 行结构（自上而下）：
    //   页签行   分类页签（歌单/榜单/歌手/新碟…）+ 收藏/最近/已下载，同一横行
    //   搜索行   「全部源」标识（不可聚焦）+ 搜索框 + 搜索按钮（本地页签整行隐藏）
    //   中间行   详情头（返回/播放全部）→ 多选栏（全选/删除/取消）
    //            → 清空最近 → 重试文案，按布局顺序只出现其中可见的
    //   网格     歌单 5 列 / 歌曲·收藏·最近·已下载 2 列
    //   迷你条   整条（OK 进播放页）↔ 播放/暂停 ↔ 下一首（没歌时隐藏）
    //
    // 上下：页签行上→迷你条播放键（隐藏则自锁）；页签行下→源搜索行（按横坐标就近）；
    //   源搜索行上→页签行就近、下→中间行首行或网格首行就近列；
    //   中间行上下在相邻行间就近移动，末行下→网格首行（网格空→迷你条/自锁）；
    //   网格首行上→中间行末行或源搜索行就近，再上→页签行；
    //   网格行间上下同列（末行不满时下到最后一项）；网格末行下→迷你条并存原位置，
    //   还有下一页/正在加载更多时先加载并原地自锁，不掉进迷你条；
    //   迷你条上→回原位置（无原位置回网格原位/首项/页签），下自锁。
    // 左右：每行内逐个移动、两端自锁；网格行内移动，行首左/行尾右自锁不换行；
    //   搜索框左右也在源药丸↔搜索框↔搜索按钮链内（不移光标，遥控以移焦为先）。
    // 菜单：任意位置（页签/搜索/中间行/网格/空状态）跳迷你条播放键并存原位置，
    //   迷你条内再按菜单回原位置；迷你条隐藏时不拦截。
    // 返回：迷你条内回列表原位置；搜索结果态退搜索回浏览；搜索框有未提交文字先清空；
    //   其余不拦截，逐级走 backCallback（多选取消→本地/详情回浏览→浏览根部退出）。
    // 删除确认框是独立窗口，按键不进本方法，返回关框由其自身处理。
    // 返回 true 表示已消费。

    public boolean handleFocusKey(KeyEvent event) {
        if (binding == null || miniBar == null || event.getAction() != KeyEvent.ACTION_DOWN) return false;
        int keyCode = event.getKeyCode();
        boolean miniVisible = miniBar.isBarVisible();
        View focus = binding.getRoot().findFocus();
        boolean inMini = miniVisible && miniBar.containsFocus(focus);
        switch (keyCode) {
            case KeyEvent.KEYCODE_MENU -> {
                if (!miniVisible) return false;
                if (event.getRepeatCount() > 0) return true;
                if (inMini) restoreFocusBeforeMini();
                else jumpToMiniBar(focus);
                return true;
            }
            case KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (event.getRepeatCount() > 0) return true; // 长按返回的重复事件不穿透到退出
                if (inMini) {
                    restoreFocusBeforeMini();
                    return true;
                }
                // 搜索态返回先退搜索，不退出音乐页；多选/本地/详情逐级走 backCallback。
                if (mode == Mode.SEARCH) {
                    exitSearch();
                    return true;
                }
                if (mode == Mode.BROWSE && focus == binding.searchInput
                        && binding.searchInput.getText().length() > 0) {
                    binding.searchInput.setText("");
                    return true;
                }
                return false;
            }
            case KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (focus == null) {
                    // 焦点环丢失时方向键先救回可见控件，不让遥控变死键。
                    ensureVisibleFocusNow();
                    return true;
                }
                boolean vertical = keyCode == KeyEvent.KEYCODE_DPAD_UP
                        || keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
                boolean forward = keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                        || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT;
                if (vertical) return moveVertical(focus, forward);
                return moveHorizontal(focus, forward);
            }
            default -> {
                return false;
            }
        }
    }

    /** 退出统一搜索：取消在途搜索，清关键词回浏览混排网格，焦点回搜索框不丢。 */
    private void exitSearch() {
        cancelLoadingMore();
        cancelToken(searchToken);
        searchToken = null;
        loading = false;
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        searchKeyword = "";
        binding.searchInput.setText("");
        showBrowse();
        restoreFocus(binding.searchInput);
    }

    // ----- 行定义 -----

    private List<View> tabRowViews() {
        List<View> row = new ArrayList<>();
        if (binding == null) return row;
        for (View view : categoryButtons) if (view.isShown()) row.add(view);
        for (View view : tabButtons) if (view.isShown()) row.add(view);
        return row;
    }

    private List<View> sourceRowViews() {
        List<View> row = new ArrayList<>();
        if (binding == null) return row;
        // 「全部源」标识不可聚焦，不进焦点链；本行只剩搜索框 + 搜索按钮。
        if (binding.searchRow.isShown()) {
            row.add(binding.searchInput);
            row.add(binding.searchGo);
        }
        return row;
    }

    /** 网格上方的可选行，按布局顺序：详情头、多选栏、清空最近、重试文案。 */
    private List<List<View>> middleRows() {
        List<List<View>> rows = new ArrayList<>();
        if (binding == null) return rows;
        if (binding.detailHeader.isShown()) {
            List<View> row = new ArrayList<>();
            row.add(binding.detailBack);
            row.add(binding.playAll);
            rows.add(row);
        }
        if (binding.downloadBar.isShown()) {
            List<View> row = new ArrayList<>();
            row.add(binding.downloadSelectAll);
            // 删除键变灰也留在行内占位（移焦时跳过它），焦点万一在它上面也能移出。
            row.add(binding.downloadDelete);
            row.add(binding.downloadCancel);
            rows.add(row);
        }
        if (binding.clearRecent.isShown()) {
            List<View> row = new ArrayList<>();
            row.add(binding.clearRecent);
            rows.add(row);
        }
        if (binding.status.isShown() && binding.status.isFocusable()) {
            List<View> row = new ArrayList<>();
            row.add(binding.status);
            rows.add(row);
        }
        return rows;
    }

    private List<View> miniRowViews() {
        List<View> row = new ArrayList<>();
        row.add(miniBar.rootView());
        row.add(miniBar.playView());
        row.add(miniBar.nextView());
        return row;
    }

    /** 给一行控件接左右 nextFocus 链（两端自锁），与按键拦截的显式移焦互为兜底。 */
    private void wireRowLeftRight(List<View> row) {
        for (int i = 0; i < row.size(); i++) {
            View view = row.get(i);
            if (view.getId() == View.NO_ID) view.setId(View.generateViewId());
        }
        for (int i = 0; i < row.size(); i++) {
            row.get(i).setNextFocusLeftId(row.get(Math.max(0, i - 1)).getId());
            row.get(i).setNextFocusRightId(row.get(Math.min(row.size() - 1, i + 1)).getId());
        }
    }

    // ----- 上下移动 -----

    private boolean moveVertical(View focus, boolean down) {
        if (miniBar.containsFocus(focus)) {
            if (!down) restoreFocusBeforeMini();
            return true;
        }
        List<View> tabs = tabRowViews();
        if (tabs.contains(focus)) {
            if (!down) {
                if (miniBar.isBarVisible()) jumpToMiniBar(focus);
            } else if (!sourceRowViews().isEmpty()) {
                focusNearest(sourceRowViews(), focus);
            } else {
                // 本地页签搜索行隐藏：页签下直达中间行/网格，不变死键。
                List<List<View>> middle = middleRows();
                if (!middle.isEmpty()) focusNearest(middle.get(0), focus);
                else focusGridFirstRowOrMini(focus);
            }
            return true;
        }
        List<View> sourceRow = sourceRowViews();
        if (sourceRow.contains(focus)) {
            if (!down) {
                if (!tabs.isEmpty()) focusNearest(tabs, focus);
            } else {
                List<List<View>> middle = middleRows();
                if (!middle.isEmpty()) focusNearest(middle.get(0), focus);
                else focusGridFirstRowOrMini(focus);
            }
            return true;
        }
        List<List<View>> middle = middleRows();
        for (int i = 0; i < middle.size(); i++) {
            if (!middle.get(i).contains(focus)) continue;
            if (!down) {
                if (i > 0) focusNearest(middle.get(i - 1), focus);
                // 本地页签搜索行隐藏时中间行上回页签行（详情页页签亦隐藏则自锁）。
                else if (!sourceRow.isEmpty()) focusNearest(sourceRow, focus);
                else focusNearest(tabs, focus);
            } else if (i + 1 < middle.size()) {
                focusNearest(middle.get(i + 1), focus);
            } else {
                focusGridFirstRowOrMini(focus);
            }
            return true;
        }
        if (focus.getParent() == binding.recycler) {
            moveGridVertical(focus, down);
            return true;
        }
        return false;
    }

    private void moveGridVertical(View focus, boolean down) {
        int position = binding.recycler.getChildAdapterPosition(focus);
        int count = binding.recycler.getAdapter() == null ? 0 : binding.recycler.getAdapter().getItemCount();
        if (position == RecyclerView.NO_POSITION || count <= 0) {
            ensureVisibleFocusNow();
            return;
        }
        int span = gridSpan();
        if (!down) {
            if (position >= span) {
                focusGridPosition(position - span);
            } else {
                List<List<View>> middle = middleRows();
                if (!middle.isEmpty()) focusNearest(middle.get(middle.size() - 1), focus);
                // 本地页签搜索行隐藏时网格首行上直达页签行，不变死键。
                else if (!sourceRowViews().isEmpty()) focusNearest(sourceRowViews(), focus);
                else focusNearest(tabRowViews(), focus);
            }
            return;
        }
        int target = position + span;
        if (target < count) {
            focusGridPosition(target);
        } else if (position / span < (count - 1) / span) {
            // 本列下方无项但还有下一行（末行不满）：落到最后一项，不掉出网格。
            focusGridPosition(count - 1);
        } else if (hasMorePages()) {
            // 真正末行但还有下一页：先加载更多并原地自锁，焦点不掉进迷你条。
            if (!loading && !loadingMore) loadMore();
        } else if (miniBar.isBarVisible()) {
            jumpToMiniBar(focus);
        }
        // 无迷你条时末行下自锁，焦点留在原项。
    }

    /** 向下进网格首行就近列；网格为空（空收藏/加载失败等）则去迷你条或自锁。 */
    private void focusGridFirstRowOrMini(View from) {
        int count = binding.recycler.getAdapter() == null ? 0 : binding.recycler.getAdapter().getItemCount();
        if (count <= 0) {
            if (miniBar.isBarVisible()) jumpToMiniBar(from);
            return;
        }
        int span = gridSpan();
        int[] recyclerLocation = new int[2];
        binding.recycler.getLocationOnScreen(recyclerLocation);
        int width = Math.max(1, binding.recycler.getWidth());
        int column = (centerX(from) - recyclerLocation[0]) * span / width;
        column = Math.max(0, Math.min(span - 1, column));
        focusGridPosition(Math.min(column, count - 1));
    }

    // ----- 左右移动 -----

    private boolean moveHorizontal(View focus, boolean right) {
        if (focus.getParent() == binding.recycler) {
            int position = binding.recycler.getChildAdapterPosition(focus);
            int count = binding.recycler.getAdapter() == null ? 0 : binding.recycler.getAdapter().getItemCount();
            if (position == RecyclerView.NO_POSITION || count <= 0) {
                ensureVisibleFocusNow();
                return true;
            }
            int span = gridSpan();
            int column = position % span;
            if (right && column < span - 1 && position + 1 < count) focusGridPosition(position + 1);
            else if (!right && column > 0) focusGridPosition(position - 1);
            // 行首左/行尾右自锁，不换行不丢焦。
            return true;
        }
        List<List<View>> rows = new ArrayList<>();
        rows.add(tabRowViews());
        rows.add(sourceRowViews());
        rows.addAll(middleRows());
        if (miniBar.isBarVisible()) rows.add(miniRowViews());
        for (List<View> row : rows) {
            int index = row.indexOf(focus);
            if (index < 0) continue;
            int target = index + (right ? 1 : -1);
            while (target >= 0 && target < row.size() && !row.get(target).isEnabled()) {
                target += right ? 1 : -1;
            }
            if (target >= 0 && target < row.size()) row.get(target).requestFocus();
            // 两端自锁。
            return true;
        }
        return false;
    }

    // ----- 焦点落点工具 -----

    private int gridSpan() {
        RecyclerView.LayoutManager manager = binding.recycler.getLayoutManager();
        return manager instanceof GridLayoutManager grid ? Math.max(1, grid.getSpanCount()) : 1;
    }

    private static int centerX(View view) {
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return location[0] + view.getWidth() / 2;
    }

    /** 落到一行中横坐标离出发控件最近的控件。 */
    private void focusNearest(List<View> row, View from) {
        View best = null;
        int bestDistance = Integer.MAX_VALUE;
        int fromX = centerX(from);
        for (View view : row) {
            if (!view.isShown() || !view.isFocusable() || !view.isEnabled()) continue;
            int distance = Math.abs(centerX(view) - fromX);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = view;
            }
        }
        if (best != null) best.requestFocus();
    }

    /** 焦点落到网格指定位置：已布局直接落焦，未布局先滚动再落焦，失败救回可见控件。 */
    private void focusGridPosition(int position) {
        if (binding == null) return;
        int count = binding.recycler.getAdapter() == null ? 0 : binding.recycler.getAdapter().getItemCount();
        if (count <= 0) {
            ensureVisibleFocusNow();
            return;
        }
        int target = Math.max(0, Math.min(position, count - 1));
        RecyclerView.ViewHolder holder = binding.recycler.findViewHolderForAdapterPosition(target);
        if (holder != null) {
            holder.itemView.requestFocus();
            return;
        }
        binding.recycler.scrollToPosition(target);
        binding.recycler.post(() -> {
            if (binding == null) return;
            RecyclerView.ViewHolder scrolled = binding.recycler.findViewHolderForAdapterPosition(target);
            if (scrolled != null) scrolled.itemView.requestFocus();
            else ensureVisibleFocusNow();
        });
    }

    /** 下一帧把焦点救回网格原位（无原位落首项），网格为空落对应页签/搜索框。 */
    private void restoreGridFocusLater(Mode targetMode) {
        if (binding == null) return;
        binding.getRoot().post(() -> {
            if (binding == null) return;
            int count = binding.recycler.getAdapter() == null ? 0 : binding.recycler.getAdapter().getItemCount();
            if (count > 0) {
                int position = lastGridMode == targetMode && lastGridPosition != RecyclerView.NO_POSITION
                        ? Math.min(lastGridPosition, count - 1) : 0;
                focusGridPosition(position);
                return;
            }
            View fallback = firstGridItemOrTab(targetMode);
            if (fallback != null && fallback.isShown()) fallback.requestFocus();
            else requestInitialFocus();
        });
    }

    /** 保存当前焦点后直达迷你条播放键（蓝圈焦点环在播放键上）。 */
    private void jumpToMiniBar(View focus) {
        if (miniBar.containsFocus(focus)) return;
        focusBeforeMini = focus;
        focusBeforeMiniMode = mode;
        focusBeforeMiniPosition = RecyclerView.NO_POSITION;
        // getChildAdapterPosition 只接受 recycler 的直接子项，非网格焦点先判父级防抛异常。
        if (focus != null && focus.getParent() == binding.recycler) {
            focusBeforeMiniPosition = binding.recycler.getChildAdapterPosition(focus);
        }
        miniBar.playView().requestFocus();
        binding.getRoot().post(() -> {
            if (binding == null || miniBar == null || !miniBar.isBarVisible()) return;
            if (!miniBar.containsFocus(binding.getRoot().findFocus())) miniBar.playView().requestFocus();
        });
    }

    /** 回跳迷你条前的位置：原控件还在用原控件，网格项被回收则按位置找回，都不行落网格原位/首项/页签。 */
    private void restoreFocusBeforeMini() {
        View saved = focusBeforeMini;
        int position = focusBeforeMiniPosition;
        boolean sameMode = focusBeforeMiniMode == mode;
        focusBeforeMini = null;
        focusBeforeMiniPosition = RecyclerView.NO_POSITION;
        focusBeforeMiniMode = null;
        if (sameMode && saved != null && saved.isShown() && saved.isAttachedToWindow() && saved.isFocusable()
                && (position == RecyclerView.NO_POSITION
                || (saved.getParent() == binding.recycler
                && binding.recycler.getChildAdapterPosition(saved) == position))) {
            saved.requestFocus();
            return;
        }
        if (sameMode && position != RecyclerView.NO_POSITION) {
            focusGridPosition(position);
            return;
        }
        restoreGridFocusLater(mode);
    }

    /** 浏览网格还有下一页（或正在加载下一页）时末行向下先加载，不跳迷你条（菜单键仍可直达）。 */
    private boolean hasMorePages() {
        return mode == Mode.BROWSE && (hasMore || loadingMore);
    }

    // ---------- 通用 ----------

    private com.google.android.material.button.MaterialButton chip(String text) {
        float density = getResources().getDisplayMetrics().density;
        com.google.android.material.button.MaterialButton button =
                new com.google.android.material.button.MaterialButton(requireContext());
        button.setText(text);
        button.setAllCaps(false);
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setTextSize(16);
        button.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        button.setCornerRadius((int) (22 * density));
        button.setPadding((int) (18 * density), 0, (int) (18 * density), 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, (int) (44 * density));
        params.setMarginEnd((int) (10 * density));
        button.setLayoutParams(params);
        button.setFocusable(true);
        if (button.getId() == View.NO_ID) button.setId(View.generateViewId());
        button.setForeground(androidx.core.content.ContextCompat.getDrawable(
                requireContext(), R.drawable.selector_music_light_focus_pill));
        styleChip(button, false);
        return button;
    }

    private void styleChip(com.google.android.material.button.MaterialButton button, boolean selected) {
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(selected ? 0xFF6A5ACD : 0x00000000)); // 选中深紫与主程序统一，焦点环仍蓝圈
        button.setTextColor(selected ? 0xFFFFFFFF : 0xFF3F4652);
        button.setStrokeColor(android.content.res.ColorStateList.valueOf(0x00000000));
        button.setStrokeWidth(0);
    }

    /** 初始焦点：本地模式落对应页签；浏览落当前分类页签，其次第一个分类/本地页签，再次搜索框。 */
    private void requestInitialFocus() {
        if (binding == null) return;
        com.google.android.material.button.MaterialButton local = tabButton(mode);
        if (local != null && local.isShown()) {
            local.requestFocus();
            return;
        }
        for (int i = 0; i < categoryButtons.size() && i < categories.size(); i++) {
            if (categories.get(i).id.equals(currentCategoryId) && categoryButtons.get(i).isShown()) {
                categoryButtons.get(i).requestFocus();
                return;
            }
        }
        if (!categoryButtons.isEmpty() && categoryButtons.get(0).isShown()) categoryButtons.get(0).requestFocus();
        else if (mode == Mode.BROWSE || mode == Mode.SEARCH) binding.searchInput.requestFocus();
        else if (!tabButtons.isEmpty() && tabButtons.get(0).isShown()) tabButtons.get(0).requestFocus();
    }

    private void setStatus(String text) {
        if (binding == null) return;
        boolean statusFocused = binding.status.hasFocus();
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
        // A4：普通空状态文案不可聚焦/不可点，空收藏按 OK 无旧动作；
        // 可重试文案由 setRetryStatus 再打开聚焦。
        binding.status.setFocusable(false);
        binding.status.setClickable(false);
        // 重试文案被点后消失/变不可聚焦时，焦点救回列表原位或页签，不消失。
        if (statusFocused) ensureVisibleFocus();
    }

    // ---------- A4 焦点恢复 ----------

    private com.google.android.material.button.MaterialButton tabButton(Mode target) {
        Mode[] modes = {Mode.FAVORITES, Mode.RECENT, Mode.DOWNLOADED};
        for (int i = 0; i < modes.length && i < tabButtons.size(); i++) {
            if (modes[i] == target) return tabButtons.get(i);
        }
        return null;
    }

    /** 网格首项（已布局时）或对应本地页签，作为操作后焦点落点。 */
    private View firstGridItemOrTab(Mode target) {
        if (binding != null) {
            RecyclerView.ViewHolder holder = binding.recycler.findViewHolderForAdapterPosition(0);
            if (holder != null && holder.itemView.isShown()) return holder.itemView;
        }
        com.google.android.material.button.MaterialButton tab = tabButton(target);
        return tab != null ? tab : binding == null ? null : binding.searchInput;
    }

    /** post 到下一帧再落焦，等显隐/adapter 变更完成；目标不可见则退到页签/搜索框。 */
    private void restoreFocus(View target) {
        if (binding == null) return;
        binding.getRoot().post(() -> {
            if (binding == null) return;
            if (target != null && target.isShown() && target.isFocusable()) {
                target.requestFocus();
                return;
            }
            ensureVisibleFocusNow();
        });
    }

    private void ensureVisibleFocus() {
        if (binding == null) return;
        binding.getRoot().post(this::ensureVisibleFocusNow);
    }

    /** 当前焦点有效则不动；丢失/隐藏/脱离时落到当前页签或初始焦点。 */
    private void ensureVisibleFocusNow() {
        if (binding == null) return;
        View focus = binding.getRoot().findFocus();
        if (focus != null && focus.isShown() && focus.isAttachedToWindow() && focus.isFocusable()) return;
        int count = binding.recycler.getAdapter() == null ? 0 : binding.recycler.getAdapter().getItemCount();
        if (lastGridMode == mode && lastGridPosition != RecyclerView.NO_POSITION && count > 0) {
            focusGridPosition(Math.min(lastGridPosition, count - 1));
            return;
        }
        View target = null;
        if (mode == Mode.FAVORITES || mode == Mode.RECENT || mode == Mode.DOWNLOADED) {
            target = firstGridItemOrTab(mode);
        }
        if (target != null && target.isShown()) target.requestFocus();
        else requestInitialFocus();
    }

    private static String messageOf(Exception e) {
        String message = e == null ? "" : e.getMessage();
        return TextUtils.isEmpty(message) ? "网络异常" : message;
    }
}
