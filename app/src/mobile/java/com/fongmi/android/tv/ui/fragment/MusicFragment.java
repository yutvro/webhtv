package com.fongmi.android.tv.ui.fragment;

import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.ImageView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.databinding.FragmentMusicBinding;
import com.fongmi.android.tv.music.MusicDownloads;
import com.fongmi.android.tv.music.MusicEntryCovers;
import com.fongmi.android.tv.music.MusicFavorites;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicRecent;
import com.fongmi.android.tv.music.MusicSource;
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
import com.fongmi.android.tv.ui.adapter.MusicUnifiedTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.custom.MusicLxSourceSheet;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 音乐统一首页（手机）：背景同主程序首页——根/顶栏透明透出 CustomWallView 壁纸
 * （不用 DynamicColors 的 colorPrimary 顶 + colorSurfaceVariant 底拼色），
 * 卡片/搜索半透明白玻璃、壁纸上白字，五入口显示真实封面图（非图标/色块，
 * MusicEntryCovers 按歌单/榜单/热歌/歌手/已下载映射，无封面时彩色占位底+音符）：
 * 五入口卡（每日推荐/歌单/排行榜/歌手/已下载）、歌单广场三列卡混排、
 * 热歌榜卡片歌曲列表，底部悬浮播放条。
 * 不用切换源——启用的点播音乐源混排展示、一起搜索，每张卡带来源徽标；
 * 点右上「全部源·N」开音源管理弹层（点播源多选启停 + 洛雪导入/管理），改后刷新混排与计数。
 * 点歌单/分类直达播放页（现有行为保留）；收藏/最近在歌单广场右上，已下载长按多选删除。
 * 数据走 main 逻辑层 MusicUnified.loadHome（items/categories/hotTracks，
 * 回调主线程、Token 切页取消、单源失败不拖垮整体，成人过滤在逻辑层内不绕过）。
 */
public class MusicFragment extends BaseFragment implements MusicLxSourceSheet.Host {

    private enum Mode {BROWSE, FAVORITES, RECENT, DOWNLOADED}

    private FragmentMusicBinding binding;
    private MusicPlaylistAdapter playlistAdapter;
    private MusicTrackAdapter trackAdapter;
    private MusicDownloadAdapter downloadAdapter;
    private MusicUnifiedTrackAdapter hotAdapter;
    private MusicMiniBar miniBar;
    private OnBackPressedCallback backCallback;

    private Mode mode = Mode.BROWSE;
    /** 当前网格项（首页混排或某分类混排）。 */
    private final List<MusicUnified.Item> browseItems = new ArrayList<>();
    /** 首页混排缓存（每日推荐恢复用，分类浏览不覆盖）。 */
    private List<MusicUnified.Item> homeItems = new ArrayList<>();
    private List<MusicUnified.UnifiedTrack> hotTracks = new ArrayList<>();
    private List<MusicUnified.Category> categories = new ArrayList<>();
    private MusicUnified.Category selectedCategory;
    // 五入口真实封面：首页快照挑的四张 + 进过分类后覆盖的歌单/榜单/歌手代表封面
    // + 已下载本地封面；entryCoverUrls 记已上屏 url，同一封面不重复加载闪烁。
    private MusicEntryCovers homeEntryCovers = MusicEntryCovers.empty();
    private MusicEntryCovers.Cover categoryPlaylistCover = MusicEntryCovers.Cover.EMPTY;
    private MusicEntryCovers.Cover categoryChartCover = MusicEntryCovers.Cover.EMPTY;
    private MusicEntryCovers.Cover categoryArtistCover = MusicEntryCovers.Cover.EMPTY;
    private MusicEntryCovers.Cover downloadedEntryCover = MusicEntryCovers.Cover.EMPTY;
    private final String[] entryCoverUrls = {"", "", "", "", ""};
    private int downloadedCoverGeneration;
    /** 网格是否来自某分类（false=每日推荐首页混排 + 热歌榜）。 */
    private boolean categoryBrowsing;
    private List<MusicTrack> tracks = new ArrayList<>();

    private MusicUnified.Token homeToken;
    private MusicUnified.Token categoryToken;
    private MusicUnified.Token tracksToken;
    // 播放意图守卫（同 TV）：点分类/歌单的异步加载凭 token 决定能否进播放页。
    // 切页签/回首页/滑动浏览/离开页面一律作废，迟到回调丢弃，不在列表里自动打开播放。
    private boolean resumed;
    private int playIntentGeneration;
    private boolean loading;
    private boolean loadingMore;
    private boolean homeLoaded;
    private int page = 1;
    private boolean hasMore;
    private List<MusicUnified.Item> pageBase = new ArrayList<>();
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
        trackAdapter = new MusicTrackAdapter((list, position) -> {
            invalidatePlayIntent();
            MusicPlayer.play(list, position);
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
        // 热歌榜点播：队列=整张热歌列表（适配器内 toPlayableTrack 带多源候选容灾），进播放页。
        hotAdapter = new MusicUnifiedTrackAdapter(this::playAndOpen);
        hotAdapter.setCompactBadges(true);
        miniBar = new MusicMiniBar(binding.mini);
        refreshSourcePill();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        binding.hotRecycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.hotRecycler.setAdapter(hotAdapter);
        // 本地页签时返回键先回每日推荐首页，不退出音乐页。
        backCallback = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                if (mode == Mode.DOWNLOADED && downloadAdapter.isSelecting()) {
                    downloadAdapter.setSelecting(false);
                } else {
                    showHome();
                }
            }
        };
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), backCallback);
        updateChrome();
        loadHome();
    }

    @Override
    protected void initEvent() {
        // 右上「全部源·N」：点开音源管理（点播源启停多选 + 洛雪导入/管理）。
        binding.source.setOnClickListener(view -> {
            invalidatePlayIntent();
            MusicLxSourceSheet.show(this);
        });
        // 五入口：每日推荐=首页混排/热歌，歌单/排行榜/歌手=对应分类混排，已下载=本地列表。
        binding.entryDaily.setOnClickListener(view -> showHome());
        binding.entryPlaylist.setOnClickListener(view -> openCategoryEntry("歌单"));
        binding.entryChart.setOnClickListener(view -> openCategoryEntry("榜"));
        binding.entryArtist.setOnClickListener(view -> openCategoryEntry("歌手"));
        binding.entryDownloaded.setOnClickListener(view -> showDownloaded());
        binding.favoritesLink.setOnClickListener(view -> showFavorites());
        binding.recentLink.setOnClickListener(view -> showRecent());
        // 白色搜索框无搜索按钮：键盘搜索键进统一搜索页（空关键词也进页再输入）。
        // 点搜索框准备输入 = 介入浏览，作废待打开的播放意图，不在打字时被拽进播放页。
        binding.searchInput.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) invalidatePlayIntent();
        });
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
        // 分类网格在整页滚动容器内，靠外层滚动到底触发分页。
        // 手指滑动列表 = 改主意浏览：作废在途「加载完进播放页」意图，
        // 迟到回调不再把正在看列表的用户拽进播放页。程序滚动不触发触摸，不误伤直达播放。
        binding.scroll.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE) invalidatePlayIntent();
            return false;
        });
        binding.scroll.setOnScrollChangeListener((androidx.core.widget.NestedScrollView.OnScrollChangeListener) (view, scrollX, scrollY, oldX, oldY) -> {
            if (scrollY <= oldY || mode != Mode.BROWSE || !categoryBrowsing
                    || loading || loadingMore || !hasMore) return;
            View child = binding.scroll.getChildAt(0);
            if (child == null) return;
            int threshold = (int) (600 * getResources().getDisplayMetrics().density);
            if (scrollY + binding.scroll.getHeight() >= child.getHeight() - threshold) {
                page++;
                loadCategoryPage(true);
            }
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        if (binding == null) return;
        refreshSourcePill();
        // 配置可能刚导入/切换，或在搜索页改过音源：启用的点播源集合变了就刷新混排首页。
        boolean sitesChanged = !audioSiteKeys.equals(currentAudioSiteKeys());
        // 非浏览态（收藏/最近/已下载）源变了也要清首页缓存：五入口封面与分类
        // 在这些页签上仍可见，只标 homeLoaded=false 会让停用源封面/分类残留。
        if (sitesChanged && mode != Mode.BROWSE) clearBrowseCache();
        if ((sitesChanged || (!homeLoaded && !loading)) && mode == Mode.BROWSE) {
            categoryBrowsing = false;
            selectedCategory = null;
            loadHome();
        } else if (mode == Mode.FAVORITES) {
            showFavorites();
        } else if (mode == Mode.RECENT) {
            showRecent();
        } else if (mode == Mode.DOWNLOADED) {
            showDownloaded();
        }
        updateChrome();
        if (mode != Mode.DOWNLOADED) refreshDownloadedEntryCover();
    }

    @Override
    public void onPause() {
        resumed = false;
        invalidatePlayIntent();
        // 离开音乐页（切页签/进播放页）不拦截返回键，回来 onResume 再恢复。
        if (backCallback != null) backCallback.setEnabled(false);
        super.onPause();
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        // 底部导航 hide/show 切页不走 onPause：隐藏即作废待打开的播放意图。
        if (hidden) invalidatePlayIntent();
    }

    @Override
    public void onDestroyView() {
        cancelTokens();
        if (miniBar != null) miniBar.release();
        miniBar = null;
        binding = null;
        super.onDestroyView();
    }

    // ---------- 音源管理入口（MusicLxSourceSheet.Host） ----------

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
        invalidatePlayIntent();
        // 点播源启停/洛雪导入启停删除后：刷新全部源计数与首页混排。
        refreshSourcePill();
        if (binding == null) return;
        if (mode == Mode.BROWSE) {
            categoryBrowsing = false;
            selectedCategory = null;
            loadHome();
        } else {
            // 同 onResume：非浏览态清首页缓存，停用源的入口封面/分类/热歌不残留。
            clearBrowseCache();
        }
    }

    // ---------- 全部源标识 ----------

    /**
     * 已启用源集合串（点播站 key + 洛雪源 id），用于检测音源变化后刷新。
     * 必须含洛雪：在搜索页停用洛雪后回首页，旧网易/QQ/酷我/酷狗歌单不能残留。
     */
    private String currentAudioSiteKeys() {
        StringBuilder builder = new StringBuilder();
        for (Site site : MusicT4.allMusicSites()) {
            if (MusicT4.isSiteEnabled(site)) builder.append(site.getKey()).append(',');
        }
        builder.append("|lx:");
        for (MusicSource source : MusicSourceManager.enabledSources()) {
            builder.append(source.id).append(',');
        }
        return builder.toString();
    }

    /** 顶部「全部源 · N」：N=已启用点播源数 + 已启用洛雪源数（逐个计）。 */
    private void refreshSourcePill() {
        if (binding == null) return;
        int count = MusicLxSourceSheet.allSourceCount(MusicLxSourceSheet.enabledSiteCount());
        binding.source.setText("全部源 · " + count);
    }

    // ---------- 首页混排（每日推荐 + 歌单广场 + 热歌榜） ----------

    /** 源集合变了/无可用源时清掉旧混排缓存，未启用源的歌单/热歌/分类不残留上屏。 */
    private void clearBrowseCache() {
        homeItems = new ArrayList<>();
        hotTracks = new ArrayList<>();
        categories = new ArrayList<>();
        selectedCategory = null;
        categoryBrowsing = false;
        pageBase = new ArrayList<>();
        browseItems.clear();
        homeLoaded = false;
        homeEntryCovers = MusicEntryCovers.empty();
        categoryPlaylistCover = MusicEntryCovers.Cover.EMPTY;
        categoryChartCover = MusicEntryCovers.Cover.EMPTY;
        categoryArtistCover = MusicEntryCovers.Cover.EMPTY;
        applyEntryCovers();
        if (categoryToken != null) categoryToken.cancel();
        if (tracksToken != null) tracksToken.cancel();
        if (binding != null && mode == Mode.BROWSE) {
            refreshPlaylistAdapter();
            refreshHot();
        }
    }

    private void loadHome() {
        if (homeToken != null) homeToken.cancel();
        String signature = currentAudioSiteKeys();
        boolean sourcesChanged = !signature.equals(audioSiteKeys);
        audioSiteKeys = signature;
        if (sourcesChanged) clearBrowseCache();
        loading = true;
        retryAction = this::loadHome;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        homeToken = MusicUnified.loadHome(new MusicUnified.HomeCallback() {
            @Override
            public void onUpdate(MusicUnified.Home snapshot) {
                if (binding == null) return;
                if (!snapshot.categories.isEmpty() || !snapshot.items.isEmpty()) homeLoaded = true;
                refreshSourcePill();
                updateCategories(snapshot.categories);
                homeItems = MusicUnified.pruneDisabledItems(snapshot.items);
                hotTracks = MusicUnified.pruneDisabledTracks(snapshot.hotTracks);
                homeEntryCovers = MusicEntryCovers.fromHome(homeItems, hotEntryCovers());
                applyEntryCovers();
                if (mode == Mode.BROWSE && !categoryBrowsing) {
                    browseItems.clear();
                    browseItems.addAll(homeItems);
                    binding.sectionTitle.setText("歌单广场");
                    refreshPlaylistAdapter();
                    refreshHot();
                    if (!browseItems.isEmpty() || !hotTracks.isEmpty()) setStatus("");
                }
                if (snapshot.complete) {
                    loading = false;
                    if (mode == Mode.BROWSE && !categoryBrowsing
                            && browseItems.isEmpty() && hotTracks.isEmpty()) {
                        homeLoaded = false;
                        setRetryStatus(snapshot.categories.isEmpty()
                                ? "暂无可用音乐源，请点右上「全部源」启用点播源或导入洛雪源"
                                : "全部源暂无内容");
                    }
                }
            }

            @Override
            public void onError(String message) {
                if (binding == null) return;
                loading = false;
                // 无可用源（全部停用）时旧歌单/热歌/分类必须下屏，不能停用后还显示。
                clearBrowseCache();
                refreshSourcePill();
                if (mode == Mode.BROWSE) setRetryStatus(message + "（仍可搜索，或点「全部源」管理音源）");
            }
        });
    }

    /** 分类集合只存最新快照（五入口按名匹配），选中分类按 id 对齐到新对象。 */
    private void updateCategories(List<MusicUnified.Category> latest) {
        if (latest == null) return;
        // 空快照也要替换：保留旧分类会让入口继续拉已停用源（逻辑层虽过滤，入口不应还在）。
        categories = new ArrayList<>(latest);
        if (selectedCategory != null) {
            for (MusicUnified.Category category : categories) {
                if (category.id.equals(selectedCategory.id)) selectedCategory = category;
            }
        }
    }

    private void refreshHot() {
        // 上屏前修剪：恢复缓存时停用源候选/徽标不进热歌榜。
        hotTracks = MusicUnified.pruneDisabledTracks(hotTracks);
        hotAdapter.setItems(hotTracks);
        updateChrome();
    }

    /** 每日推荐入口 / 返回首页：恢复首页混排网格 + 热歌榜。 */
    private void showHome() {
        invalidatePlayIntent();
        mode = Mode.BROWSE;
        categoryBrowsing = false;
        selectedCategory = null;
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        binding.sectionTitle.setText("歌单广场");
        updateChrome();
        binding.scroll.scrollTo(0, 0);
        // 源集合变过（在其它页停用）时不恢复旧缓存，loadHome 会先清再拉。
        boolean sourcesChanged = !currentAudioSiteKeys().equals(audioSiteKeys);
        if (!sourcesChanged && (!homeItems.isEmpty() || !hotTracks.isEmpty())) {
            homeItems = MusicUnified.pruneDisabledItems(homeItems);
            browseItems.clear();
            browseItems.addAll(homeItems);
            refreshPlaylistAdapter();
            refreshHot();
            setStatus("");
            if (!homeLoaded && !loading) loadHome();
        } else {
            loadHome();
        }
    }

    // ---------- 五入口分类：歌单 / 排行榜 / 歌手 ----------

    /** 按分类名关键词找对应统一分类（歌单/榜单/歌手），找不到时提示而不乱跳。 */
    private void openCategoryEntry(String keyword) {
        MusicUnified.Category target = null;
        for (MusicUnified.Category category : categories) {
            if (category.name != null && category.name.contains(keyword)) {
                target = category;
                break;
            }
        }
        if (target == null) {
            invalidatePlayIntent();
            if (!homeLoaded && !loading) loadHome();
            Notify.show(categories.isEmpty() ? "分类加载中，请稍候再试" : "全部源暂无该分类");
            return;
        }
        selectCategory(target);
    }

    /** 点分类：混排网格刷新该分类，并直达播放页播该分类歌曲（现有行为保留）。 */
    private void selectCategory(MusicUnified.Category category) {
        mode = Mode.BROWSE;
        selectedCategory = category;
        categoryBrowsing = true;
        page = 1;
        hasMore = false;
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        binding.sectionTitle.setText(category.name + " · 全部源");
        updateChrome();
        binding.scroll.scrollTo(0, 0);
        retryAction = () -> selectCategory(category);
        loadCategoryPage(false);
        if (tracksToken != null) tracksToken.cancel();
        int playIntent = ++playIntentGeneration;
        tracksToken = MusicUnified.loadCategoryTracks(category, 30, new MusicUnified.TracksCallback() {
            @Override
            public void onSuccess(List<MusicTrack> list) {
                if (!canOpenPlayer(playIntent) || mode != Mode.BROWSE || !isSelected(category)) return;
                playAndOpen(list);
            }

            @Override
            public void onError(String message) {
                if (!canOpenPlayer(playIntent) || mode != Mode.BROWSE || !isSelected(category)) return;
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
                // 分页旧页里来源已被停用的项一并下屏，不只过滤新页。
                // 修剪而非只过滤主项：合并歌手停用来源的徽标/源数一并重建，
                // 主项停用但其它来源启用时整卡保留并提升启用来源。
                List<MusicUnified.Item> merged =
                        new ArrayList<>(MusicUnified.pruneDisabledItems(pageBase));
                Set<String> seen = new HashSet<>();
                for (MusicUnified.Item item : merged) seen.add(item.siteKey + "|" + item.id());
                for (MusicUnified.Item item : MusicUnified.pruneDisabledItems(snapshot.items)) {
                    if (seen.add(item.siteKey + "|" + item.id())) merged.add(item);
                }
                browseItems.clear();
                browseItems.addAll(merged);
                hasMore = snapshot.hasMore;
                refreshPlaylistAdapter();
                captureCategoryEntryCover(category);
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

    private void refreshPlaylistAdapter() {
        // 最后一道上屏过滤：网格里停用源项/合并徽标不显示，
        // 就地修剪 browseItems 使点开歌单的 id 查找与上屏项一致。
        List<MusicUnified.Item> pruned = MusicUnified.pruneDisabledItems(browseItems);
        browseItems.clear();
        browseItems.addAll(pruned);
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
        int playIntent = ++playIntentGeneration;
        tracksToken = MusicUnified.loadTracks(target, new MusicUnified.TracksCallback() {
            @Override
            public void onSuccess(List<MusicTrack> list) {
                if (!canOpenPlayer(playIntent) || mode != Mode.BROWSE) return;
                setStatus("");
                playAndOpen(list);
            }

            @Override
            public void onError(String message) {
                if (!canOpenPlayer(playIntent) || mode != Mode.BROWSE) return;
                Notify.show("歌单加载失败：" + message);
            }
        });
    }

    /** 统一搜索页：搜全部源（点播源 + 洛雪平台），结果合并展示。 */
    private void startSearch() {
        invalidatePlayIntent();
        String keyword = binding.searchInput.getText().toString().trim();
        Intent intent = new Intent(requireContext(), MusicSearchActivity.class);
        if (!TextUtils.isEmpty(keyword)) intent.putExtra(MusicSearchActivity.EXTRA_KEYWORD, keyword);
        startActivity(intent);
    }

    // ---------- 本地页签：收藏 / 最近 / 已下载 ----------

    private void showFavorites() {
        cancelTokens();
        mode = Mode.FAVORITES;
        binding.sectionTitle.setText(R.string.music_favorites);
        updateChrome();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicFavorites.all();
        trackAdapter.setItems(list);
        setStatus(list.isEmpty() ? getString(R.string.music_favorites_empty) : "");
        binding.scroll.scrollTo(0, 0);
    }

    private void showRecent() {
        cancelTokens();
        mode = Mode.RECENT;
        binding.sectionTitle.setText(R.string.music_recent);
        updateChrome();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicRecent.all();
        trackAdapter.setItems(list);
        binding.clearRecent.setVisibility(list.isEmpty() ? View.GONE : View.VISIBLE);
        setStatus(list.isEmpty() ? getString(R.string.music_recent_empty) : "");
        binding.scroll.scrollTo(0, 0);
    }

    /** 已下载页：本地文件列表，点击跳播放页离线播放（队列为已下载列表），长按多选批量删除。 */
    private void showDownloaded() {
        cancelTokens();
        mode = Mode.DOWNLOADED;
        binding.sectionTitle.setText(R.string.music_downloaded);
        updateChrome();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(downloadAdapter);
        binding.scroll.scrollTo(0, 0);
        Task.execute(() -> {
            List<MusicTrack> list = MusicDownloads.all();
            App.post(() -> {
                if (binding == null || mode != Mode.DOWNLOADED) return;
                downloadedCoverGeneration++;
                downloadedEntryCover = MusicEntryCovers.downloaded(list);
                applyEntryCovers();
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

    /** 按当前模式切换各区块显隐、入口选中色与返回键拦截。 */
    private void updateChrome() {
        if (binding == null) return;
        boolean browse = mode == Mode.BROWSE;
        boolean home = browse && !categoryBrowsing;
        // 热歌榜只在每日推荐首页展示且有数据时出现。
        int hotVisibility = home && !hotTracks.isEmpty() ? View.VISIBLE : View.GONE;
        binding.hotTitle.setVisibility(hotVisibility);
        binding.hotRecycler.setVisibility(hotVisibility);
        binding.favRecent.setVisibility(browse ? View.VISIBLE : View.GONE);
        // 网格卡自带 6dp 边距需 10dp 容器内边距对齐 16dp；单列卡自带 16dp 边距。
        int sidePadding = browse ? dp(10) : 0;
        binding.recycler.setPadding(sidePadding, 0, sidePadding, 0);
        if (mode != Mode.RECENT) binding.clearRecent.setVisibility(View.GONE);
        if (mode != Mode.DOWNLOADED) {
            binding.downloadBar.setVisibility(View.GONE);
            if (downloadAdapter != null && downloadAdapter.isSelecting()) downloadAdapter.setSelecting(false);
        }
        if (backCallback != null) backCallback.setEnabled(!browse || categoryBrowsing);
        updateEntryStyles();
    }

    // ---------- 五入口真实封面 ----------

    /** 热歌封面序列（每日推荐/排行榜/歌手入口的候选，按榜单名次序）。 */
    private List<MusicEntryCovers.Cover> hotEntryCovers() {
        List<MusicEntryCovers.Cover> covers = new ArrayList<>();
        for (MusicUnified.UnifiedTrack track : hotTracks) {
            String url = track.cover;
            if (TextUtils.isEmpty(url) && !track.candidates.isEmpty()) {
                url = track.candidates.get(0).track.effectiveCover();
            }
            if (!TextUtils.isEmpty(url)) covers.add(new MusicEntryCovers.Cover(track.name, url));
        }
        return covers;
    }

    /** 进过歌单/榜单/歌手分类后，用该分类第一张真实封面覆盖对应入口。 */
    private void captureCategoryEntryCover(MusicUnified.Category category) {
        String key = MusicEntryCovers.entryKeyForCategory(category == null ? null : category.name);
        if (key == null) return;
        MusicEntryCovers.Cover cover = MusicEntryCovers.fromCategory(browseItems);
        if (cover.isEmpty()) return;
        if ("playlist".equals(key)) categoryPlaylistCover = cover;
        else if ("chart".equals(key)) categoryChartCover = cover;
        else categoryArtistCover = cover;
        applyEntryCovers();
    }

    /** 已下载入口封面：后台读本地下载列表取第一首封面（showDownloaded 时直接用现成列表喂）。 */
    private void refreshDownloadedEntryCover() {
        int generation = ++downloadedCoverGeneration;
        Task.execute(() -> {
            MusicEntryCovers.Cover cover = MusicEntryCovers.downloaded(MusicDownloads.all());
            App.post(() -> {
                if (binding == null || generation != downloadedCoverGeneration) return;
                downloadedEntryCover = cover;
                applyEntryCovers();
            });
        });
    }

    /** 五入口封面上屏：分类代表封面优先于首页挑的，挑不到的保留彩色占位底+音符。 */
    private void applyEntryCovers() {
        if (binding == null) return;
        applyEntryCover(binding.entryDailyCover, 0, homeEntryCovers.daily);
        applyEntryCover(binding.entryPlaylistCover, 1,
                categoryPlaylistCover.isEmpty() ? homeEntryCovers.playlist : categoryPlaylistCover);
        applyEntryCover(binding.entryChartCover, 2,
                categoryChartCover.isEmpty() ? homeEntryCovers.chart : categoryChartCover);
        applyEntryCover(binding.entryArtistCover, 3,
                categoryArtistCover.isEmpty() ? homeEntryCovers.artist : categoryArtistCover);
        applyEntryCover(binding.entryDownloadedCover, 4, downloadedEntryCover);
    }

    private void applyEntryCover(ImageView view, int index, MusicEntryCovers.Cover cover) {
        String url = cover == null ? "" : cover.url;
        if (url.equals(entryCoverUrls[index])) return;
        entryCoverUrls[index] = url;
        if (url.isEmpty()) {
            view.setImageDrawable(null);
            view.setVisibility(View.GONE);
        } else {
            view.setVisibility(View.VISIBLE);
            ImgUtil.load(cover.name, url, view);
        }
    }

    /** 入口选中态：壁纸玻璃卡上当前入口标签纯白，其余白70（每日推荐/分类/已下载）。 */
    private void updateEntryStyles() {
        String categoryName = categoryBrowsing && selectedCategory != null
                && selectedCategory.name != null ? selectedCategory.name : "";
        styleEntry(binding.entryDailyLabel, mode == Mode.BROWSE && !categoryBrowsing);
        styleEntry(binding.entryPlaylistLabel, categoryName.contains("歌单"));
        styleEntry(binding.entryChartLabel, categoryName.contains("榜"));
        styleEntry(binding.entryArtistLabel, categoryName.contains("歌手"));
        styleEntry(binding.entryDownloadedLabel, mode == Mode.DOWNLOADED);
    }

    private void styleEntry(com.google.android.material.textview.MaterialTextView label, boolean selected) {
        label.setTextColor(selected ? 0xFFFFFFFF : 0xB3FFFFFF);
    }



    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 作废在途「加载完进播放页」意图：代次递增 + 取消歌曲请求，迟到回调凭 token 失效。 */
    private void invalidatePlayIntent() {
        playIntentGeneration++;
        if (tracksToken != null) tracksToken.cancel();
        tracksToken = null;
    }

    /** 异步歌曲回调能否打开播放页：仍是最新意图、页面在前台且未被底部导航隐藏。 */
    private boolean canOpenPlayer(int playIntent) {
        return binding != null && resumed && !isHidden() && playIntent == playIntentGeneration;
    }

    private void cancelTokens() {
        invalidatePlayIntent();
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

    /** 以 list 为队列从 position 首开始播并打开播放页（热歌/已下载定位到点击的那首）。 */
    private void playAndOpen(List<MusicTrack> list, int position) {
        if (list == null || list.isEmpty() || binding == null) return;
        if (position < 0 || position >= list.size()) return;
        // 已打开播放页：作废其它在途意图，迟到回调不再叠开第二个播放页。
        invalidatePlayIntent();
        tracks = list;
        MusicPlayer.play(list, position);
        startActivity(new Intent(requireContext(), MusicPlayerActivity.class));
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
