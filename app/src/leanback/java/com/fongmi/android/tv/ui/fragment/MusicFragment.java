package com.fongmi.android.tv.ui.fragment;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.view.Gravity;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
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
import com.fongmi.android.tv.ui.adapter.MusicDownloadAdapter;
import com.fongmi.android.tv.ui.adapter.MusicPlaylistAdapter;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.activity.MusicPlayerActivity;
import com.fongmi.android.tv.ui.custom.CustomNestedScrollView;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 音乐首页（效果图 tv-music-v6-glass 的 TV 适配）：顶栏一行（♪音乐 + 白色搜索胶囊
 * + 搜索按钮 + 全部源·N 可聚焦药丸），左列五入口竖排白行（每日推荐/歌单/排行榜/歌手/已下载，
 * 图为真实封面非图标，MusicEntryCovers 按歌单/榜单/热歌/歌手/已下载映射，
 * 无封面时玻璃占位底+音符）+ 底部收藏·最近深条；右列歌单广场标题/说明 + 分类药丸，
 * 歌单网格 3 列大卡，下接热歌榜全宽列表，底部白色播放条。
 * 数据走 main 的 MusicUnified.loadHome（items/categories/hotTracks 混排 + 来源徽标），
 * 点入口分类/歌单/热歌直达播放页；全部源药丸打开源管理（点播音乐源启停多选 + 洛雪导入/启停/删除）。
 * 收藏/最近/已下载保留（已下载点播本地文件、长按多选批量删除），搜索保留统一搜索。
 * 遥控焦点图见 handleFocusKey：顶栏→左列→右网格、蓝圈焦点环、无死键，返回逐级回首页再退出。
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
    // 热歌榜（loadHome.hotTracks 转可播放队列，首页网格下方全宽列表 + 每日推荐共用）。
    private List<MusicTrack> hotPlayable = new ArrayList<>();
    // 五入口真实封面：首页快照挑的四张 + 进过分类后覆盖的歌单/榜单/歌手代表封面
    // + 已下载本地封面；entryCoverUrls 记已上屏 url，同一封面不重复加载闪烁。
    private MusicEntryCovers homeEntryCovers = MusicEntryCovers.empty();
    private MusicEntryCovers.Cover categoryPlaylistCover = MusicEntryCovers.Cover.EMPTY;
    private MusicEntryCovers.Cover categoryChartCover = MusicEntryCovers.Cover.EMPTY;
    private MusicEntryCovers.Cover categoryArtistCover = MusicEntryCovers.Cover.EMPTY;
    private MusicEntryCovers.Cover downloadedEntryCover = MusicEntryCovers.Cover.EMPTY;
    private final String[] entryCoverUrls = {"", "", "", "", ""};
    private int downloadedCoverGeneration;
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
    // 五入口之外的分类（新碟等）小药丸；歌单/榜单/歌手由五入口承载，不在此重复。
    private final List<com.google.android.material.button.MaterialButton> categoryButtons = new ArrayList<>();
    private final List<MusicUnified.Category> extraCategories = new ArrayList<>();

    private boolean loading;
    private boolean loadingMore;
    // 加载更多独立代次：每轮一个 token，取消/超时/切分类/切源/onResume 都递增作废，
    // 迟到回调凭 token 失效被丢弃，不会误清新一轮的 loadingMore。
    private int loadingMoreGeneration;
    private Runnable loadingMoreTimeout;
    private boolean resumed;
    private static final long LOADING_MORE_TIMEOUT_MS = 30_000L;
    // v6 浅色玻璃配色（代码设色处写死，不走主题 colorOnSurface，免浅底白字）：
    // 深墨为白行/白药丸常态字，入口选中蓝，分类药丸选中深藏青底。
    private static final int COLOR_INK = 0xFF14161A;
    private static final int COLOR_ENTRY_ACTIVE = 0xFF0A84FF;
    private static final int COLOR_CHIP_SELECTED = 0xFF1E2233;
    private boolean homeLoaded;
    /** 上次拉首页时的已启用源集合串（点播 key + 洛雪 id），变化则清旧缓存重拉。 */
    private String audioSiteKeys = "";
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

    // TV 本地 .js 导入：走内置文件选择器（FileChooser 在 leanback 落 FileActivity），
    // 选中后异步导入；成功后刷新计数并回首页重拉混排（源集合变化 onResume 也会兜底）。
    private final ActivityResultLauncher<Intent> lxFileLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() != Activity.RESULT_OK
                        || result.getData() == null || result.getData().getData() == null) return;
                String path = FileChooser.getPathFromUri(result.getData().getData());
                if (TextUtils.isEmpty(path)) {
                    Notify.show("无法读取所选文件");
                    return;
                }
                MusicSourceManager.importFromFileAsync(new File(path), new MusicSourceManager.ImportCallback() {
                    @Override
                    public void onImported(MusicSource source) {
                        Notify.show("洛雪音源已导入：" + source.displayName() + "，已并入全部源");
                        refreshSource();
                        if (binding != null && resumed) {
                            reloadAfterSourceChange();
                            restoreFocus(binding.source);
                        }
                    }

                    @Override
                    public void onError(String message) {
                        Notify.show("导入失败：" + message);
                    }
                });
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
        playlistAdapter = new MusicPlaylistAdapter(this::openDetail);
        // 热歌榜点播：队列为全部热歌，定位点击那首，进播放页。
        playlistAdapter.setHotListener(this::playAndOpen);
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
        refreshSource();
        binding.recycler.setLayoutManager(browseLayoutManager());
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
                    if (previous == Mode.BROWSE) {
                        // 分类网格返回先回首页（歌单广场 + 热歌榜），再按返回才退出音乐页。
                        showHomeGrid();
                        restoreFocus(binding.entryDaily);
                        return;
                    }
                    showBrowse();
                    // 返回浏览后焦点落回对应入口（详情则回网格原位），不因 adapter 换绑丢失。
                    View entry = entryForMode(previous);
                    if (entry != null) restoreFocus(entry);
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
        // 顶栏行左右链保持；左列五入口竖排 + 收藏·最近深条走 wireLeftColumnFocus
        // （右键进右网格，不能再 wireRowLeftRight 把右键锁到下一入口/自锁）。
        wireRowLeftRight(topRowViews());
        wireLeftColumnFocus();
        // 「全部源 · N」药丸可聚焦，OK 打开源管理对话框（启停多选 + 洛雪导入/管理）。
        binding.source.setOnClickListener(view -> showSourceDialog());
        binding.entryDaily.setOnClickListener(view -> openDaily());
        binding.entryPlaylists.setOnClickListener(view -> openEntryCategory("歌单"));
        binding.entryCharts.setOnClickListener(view -> openEntryCategory("榜单", "排行"));
        binding.entryArtists.setOnClickListener(view -> openEntryCategory("歌手"));
        binding.entryDownloaded.setOnClickListener(view -> {
            if (mode == Mode.DOWNLOADED) showHomeGrid();
            else showDownloaded();
        });
        binding.favEntry.setOnClickListener(view -> showFavorites());
        binding.recentEntry.setOnClickListener(view -> showRecent());
        binding.searchGo.setOnClickListener(view -> startSearch());
        // 搜索焦点框画在外层药丸容器上，与白药丸底同界同半径（21dp）；
        // 焦点仍在 searchInput（打字/软键盘不变），容器只随焦点开关 foreground。
        binding.searchInput.setOnFocusChangeListener((view, hasFocus) -> {
            if (binding == null) return;
            binding.searchBox.setForeground(hasFocus
                    ? androidx.core.content.ContextCompat.getDrawable(
                            requireContext(), R.drawable.shape_music_focus_search)
                    : null);
        });
        // 监听挂上前已聚焦时补画一次，免得首帧无框。
        if (binding.searchInput.hasFocus()) {
            binding.searchBox.setForeground(androidx.core.content.ContextCompat.getDrawable(
                    requireContext(), R.drawable.shape_music_focus_search));
        }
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
            // A4：清空后按钮本身隐藏，焦点救回五入口，不消失。
            restoreFocus(binding.entryDaily);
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
                // 3 列网格：滚到最后一行（剩 3 项）即预加载下一页。
                if (grid.findLastVisibleItemPosition() >= browseItems.size() - 3) loadMore();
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
        // 已启用源集合变了（配置导入新站默认启用/别处停用）：旧混排含未启用源内容，清掉重拉；
        // 没变则保留已加载混排/分类。还没加载成功过也（重新）拉统一首页。
        boolean sourcesChanged = !currentAudioSiteKeys().equals(audioSiteKeys);
        // 非浏览态源变了也要清首页缓存：五入口封面/分类/每日推荐热歌在
        // 收藏/最近/已下载页签上仍可达，只标 homeLoaded=false 会残留停用源内容；
        // 搜索态旧结果同理，回来直接按原关键词重搜（startSearch 先清旧列表）。
        if (sourcesChanged && mode != Mode.BROWSE) {
            clearBrowseCache();
            if (mode == Mode.SEARCH && !TextUtils.isEmpty(searchKeyword)) startSearch();
        }
        if (sourcesChanged && mode == Mode.BROWSE) {
            currentCategoryId = "";
            searchKeyword = "";
            loadHome();
        } else if (!homeLoaded && !loading && mode == Mode.BROWSE) {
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

    // ---------- 全部源药丸 + 源管理 ----------

    /** 已启用源集合串（点播站 key + 洛雪源 id），检测启停变化后清旧缓存。 */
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

    /** 源集合变了/无可用源时清旧混排、热歌与分类，未启用源内容不残留。 */
    private void clearBrowseCache() {
        // 在途分类页/搜索/分类直达播放是旧源集合的结果，一并作废，
        // 防迟到回调把停用源内容带回网格或直接开播放页播停用源队列。
        cancelPageAndSearch();
        cancelToken(playToken);
        playToken = null;
        playIntentGeneration++;
        autoPlayCategory = false;
        browseItems.clear();
        homeItems = new ArrayList<>();
        hotPlayable = new ArrayList<>();
        categories = new ArrayList<>();
        homeLoaded = false;
        homeEntryCovers = MusicEntryCovers.empty();
        categoryPlaylistCover = MusicEntryCovers.Cover.EMPTY;
        categoryChartCover = MusicEntryCovers.Cover.EMPTY;
        categoryArtistCover = MusicEntryCovers.Cover.EMPTY;
        applyEntryCovers();
        if (binding != null) {
            buildCategories();
            if (mode == Mode.BROWSE) refreshPlaylistAdapter();
        }
    }

    /** 顶栏「全部源 · N」：N = 已启用点播音乐源数 + 已启用洛雪源数（逐个计，与手机一致）。 */
    private void refreshSource() {
        if (binding == null) return;
        int count = 0;
        for (Site site : MusicT4.allMusicSites()) if (MusicT4.isSiteEnabled(site)) count++;
        count += MusicSourceManager.enabledSources().size();
        binding.source.setText("全部源 · " + count);
    }

    /**
     * 源管理对话框：全部点播音乐源启用/停用多选（点行切换，立即生效），
     * 洛雪音源在电视端直接导入/管理（已导入源启停、长按删除，推荐源一键导入、
     * 自定义链接、本地 .js 文件），不再要求去手机端导入——手机导入的源电视用不了，
     * 两端数据不互通。有改动时关框后回首页重新拉取混排与热歌榜；焦点回全部源药丸。
     */
    private void showSourceDialog() {
        invalidatePlayIntent();
        Context context = requireContext();
        float density = getResources().getDisplayMetrics().density;
        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * density);
        container.setPadding(pad, (int) (8 * density), pad, (int) (8 * density));
        boolean[] changed = {false};
        boolean[] importing = {false};
        android.app.Dialog[] dialogHolder = {null};
        // 导入/删除后原地重建列表（不关框），焦点按 container 的 tag 落回对应行，
        // 不跳回顶部。rebuild 自引用经数组持有，lambda 内不重声明外层局部变量。
        Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            fillSourceContainer(container, density, changed, importing, rebuild[0], dialogHolder);
            container.post(() -> focusSourceDialog(container));
        };
        fillSourceContainer(container, density, changed, importing, rebuild[0], dialogHolder);

        // 与手机全部源面板同类：NestedScrollView 承载全量源行，焦点上下移动时
        // 滚动跟随双向到头；容器本身不抢遥控焦点（焦点只落在源行/导入行/完成钮），
        // 免得滚到下面后上键落到容器上像滑不回去。不设 maxHeight：
        // AlertDialog 已给自定义区限高，CustomNestedScrollView 的限高会覆盖更小的
        // 传入规格、把标题/完成钮挤出对话框。
        CustomNestedScrollView scroll = new CustomNestedScrollView(context);
        scroll.setFillViewport(true);
        scroll.setFocusable(false);
        scroll.addView(container);
        android.app.Dialog dialog = new MaterialAlertDialogBuilder(context)
                .setTitle("音乐源管理")
                .setView(scroll)
                .setPositiveButton("完成", null)
                .create();
        dialogHolder[0] = dialog;
        dialog.setOnDismissListener(d -> {
            if (binding == null) return;
            refreshSource();
            if (changed[0]) reloadAfterSourceChange();
            restoreFocus(binding.source);
        });
        dialog.show();
        // 遥控初始落点：第一行可聚焦行，方向键由对话框框架移焦。
        container.post(() -> focusSourceDialog(container));
    }

    /** 源集合改动后回首页清旧混排重新拉取（关源管理框 / 本地文件导入成功共用）。 */
    private void reloadAfterSourceChange() {
        if (binding == null) return;
        mode = Mode.BROWSE;
        currentCategoryId = "";
        searchKeyword = "";
        // 分类也清：否则无可用源报错时旧分类入口还能拉已停用源。
        clearBrowseCache();
        updateChrome();
        binding.recycler.setLayoutManager(browseLayoutManager());
        binding.recycler.setAdapter(playlistAdapter);
        refreshPlaylistAdapter();
        loadHome();
    }

    /** 焦点落点：container tag 指定的行优先，其次首个洛雪源行，再次首个可聚焦行。 */
    private void focusSourceDialog(LinearLayout container) {
        Object tag = container.getTag();
        View fallback = null;
        View lxFirst = null;
        for (int i = 0; i < container.getChildCount(); i++) {
            View child = container.getChildAt(i);
            if (!child.isFocusable()) continue;
            if (fallback == null) fallback = child;
            if ("lx-first".equals(child.getTag()) && lxFirst == null) lxFirst = child;
            if (tag != null && tag.equals(child.getTag())) {
                child.requestFocus();
                return;
            }
        }
        if (lxFirst != null) lxFirst.requestFocus();
        else if (fallback != null) fallback.requestFocus();
    }

    /** 源管理框内容：点播源启停行 + 洛雪已导入行 + 导入入口行（推荐/链接/本地文件）。 */
    private void fillSourceContainer(LinearLayout container, float density, boolean[] changed,
                                     boolean[] importing, Runnable rebuild,
                                     android.app.Dialog[] dialogHolder) {
        Context context = container.getContext();
        container.removeAllViews();
        List<Site> sites = MusicT4.allMusicSites();
        if (sites.isEmpty()) {
            container.addView(sourceRowText(context, "暂无点播音乐源，请先导入订阅配置", false));
        }
        for (Site site : sites) {
            container.addView(siteToggleRow(context, site, density, changed));
        }

        List<MusicSource> sources = MusicSourceManager.getSources();
        int lxEnabledCount = MusicSourceManager.enabledSources().size();
        TextView lxTitle = sourceRowText(context, "洛雪音源（已导入 " + sources.size()
                + " 个 · 启用 " + lxEnabledCount + "）", true);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleParams.topMargin = (int) (18 * density);
        lxTitle.setLayoutParams(titleParams);
        container.addView(lxTitle);
        if (sources.isEmpty()) {
            container.addView(sourceRowText(context,
                    "还没有导入洛雪音源，点下方推荐源一键导入，或用链接 / 本地文件导入，导入后网易·QQ·酷我·酷狗·咪咕一起搜索",
                    false));
        }
        for (int i = 0; i < sources.size(); i++) {
            View row = lxSourceRow(context, sources.get(i), density, changed, rebuild, container);
            if (i == 0) row.setTag("lx-first");
            container.addView(row);
        }

        // 推荐源一键导入：遥控点一下即导，不用在电视上敲长链接。
        // 链接失效时可用下方自定义链接换新源（与发给用户的三条一致）。
        container.addView(lxImportRow(context, density, "＋ 一键导入：1010 音源（手机版）",
                "gcore.jsdelivr.net · 五平台", importing[0],
                view -> {
                    container.setTag("lx-rec-1010");
                    importLxFromUrl("https://gcore.jsdelivr.net/gh/Lingeng27/lx-music-1010-source@main/1010-mobile.js",
                            changed, importing, rebuild);
                }, "lx-rec-1010"));
        container.addView(lxImportRow(context, density, "＋ 一键导入：聚合源",
                "gcore.jsdelivr.net · 四源合一五平台", importing[0],
                view -> {
                    container.setTag("lx-rec-juhe");
                    importLxFromUrl("https://gcore.jsdelivr.net/gh/liuyunss/LX-source@master/juhe.js",
                            changed, importing, rebuild);
                }, "lx-rec-juhe"));
        container.addView(lxImportRow(context, density, "＋ 一键导入：Fish 源",
                "gcore.jsdelivr.net · 五平台", importing[0],
                view -> {
                    container.setTag("lx-rec-fish");
                    importLxFromUrl("https://gcore.jsdelivr.net/gh/liuyunss/LX-source@master/fish-music.js",
                            changed, importing, rebuild);
                }, "lx-rec-fish"));
        container.addView(lxImportRow(context, density, "＋ 导入洛雪源（自定义链接）",
                "粘贴 https://…js 链接导入", importing[0],
                view -> showLxUrlDialog(container, changed, importing, rebuild), "lx-custom"));
        container.addView(lxImportRow(context, density, "＋ 导入洛雪源（本地 .js 文件）",
                "从电视存储 / U 盘选 .js 文件", false,
                view -> {
                    // 先关源管理框再开文件选择器，回来焦点与刷新走导入回调 / onResume。
                    if (dialogHolder[0] != null) dialogHolder[0].dismiss();
                    FileChooser.from(lxFileLauncher).show();
                }, "lx-file"));
    }

    /** 已导入洛雪源一行：勾选框 + 名/状态 + 已启用/停用，点行切换启停，长按 OK 删除。 */
    private View lxSourceRow(Context context, MusicSource source, float density,
                             boolean[] changed, Runnable rebuild, LinearLayout container) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setFocusable(true);
        row.setClickable(true);
        row.setLongClickable(true);
        row.setForeground(androidx.core.content.ContextCompat.getDrawable(
                context, R.drawable.selector_music_light_focus_row));
        row.setBackgroundResource(R.drawable.shape_music_light_row);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = (int) (10 * density);
        row.setLayoutParams(params);
        row.setPadding((int) (16 * density), (int) (12 * density),
                (int) (16 * density), (int) (12 * density));

        CheckBox check = new CheckBox(context);
        check.setFocusable(false);
        check.setClickable(false);
        check.setChecked(source.isEnabled());
        check.setButtonTintList(ColorStateList.valueOf(
                themeColor(androidx.appcompat.R.attr.colorPrimary)));
        row.addView(check);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textParams.setMarginStart((int) (10 * density));
        texts.setLayoutParams(textParams);
        texts.addView(sourceRowText(context, source.displayName(), true));
        StringBuilder sub = new StringBuilder(source.isEnabled() ? "已启用 · 参与搜索容灾" : "已停用");
        if (!TextUtils.isEmpty(source.version)) sub.append(" · v").append(source.version);
        if (!TextUtils.isEmpty(source.author)) sub.append(" · ").append(source.author);
        sub.append(" · 长按删除");
        TextView subView = sourceRowText(context, sub.toString(), false);
        subView.setTextSize(13);
        texts.addView(subView);
        row.addView(texts);

        TextView state = sourceRowText(context, source.isEnabled() ? "已启用" : "停用", true);
        state.setTextColor(themeColor(source.isEnabled()
                ? androidx.appcompat.R.attr.colorPrimary
                : com.google.android.material.R.attr.colorOnSurfaceVariant));
        row.addView(state);

        row.setOnClickListener(view -> {
            boolean enabled = !source.isEnabled();
            MusicSourceManager.setEnabled(source.id, enabled);
            source.enabled = enabled;
            check.setChecked(enabled);
            state.setText(enabled ? "已启用" : "停用");
            state.setTextColor(themeColor(enabled
                    ? androidx.appcompat.R.attr.colorPrimary
                    : com.google.android.material.R.attr.colorOnSurfaceVariant));
            changed[0] = true;
            refreshSource();
        });
        row.setOnLongClickListener(view -> {
            new MaterialAlertDialogBuilder(context)
                    .setTitle("删除音源")
                    .setMessage("删除「" + source.displayName() + "」？删除后不再参与搜索，可重新导入。")
                    .setPositiveButton("删除", (dialog, which) -> {
                        MusicSourceManager.delete(source);
                        Notify.show("已删除音源：" + source.displayName());
                        changed[0] = true;
                        refreshSource();
                        container.setTag("lx-first");
                        rebuild.run();
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return true;
        });
        return row;
    }

    /** 洛雪导入入口行：标题/说明 + 导入（导入中…），整行可聚焦点击。 */
    private View lxImportRow(Context context, float density, String title, String sub,
                             boolean importing, View.OnClickListener click, String tag) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setFocusable(true);
        row.setClickable(true);
        row.setTag(tag);
        row.setForeground(androidx.core.content.ContextCompat.getDrawable(
                context, R.drawable.selector_music_light_focus_row));
        row.setBackgroundResource(R.drawable.shape_music_light_row);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = (int) (10 * density);
        row.setLayoutParams(params);
        row.setPadding((int) (16 * density), (int) (12 * density),
                (int) (16 * density), (int) (12 * density));

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        texts.addView(sourceRowText(context, title, true));
        TextView subView = sourceRowText(context, sub, false);
        subView.setTextSize(13);
        texts.addView(subView);
        row.addView(texts);

        TextView state = sourceRowText(context, importing ? "导入中…" : "导入", true);
        state.setTextColor(themeColor(androidx.appcompat.R.attr.colorPrimary));
        row.addView(state);
        row.setOnClickListener(click);
        return row;
    }

    /** 链接导入洛雪源（推荐源 / 自定义链接共用）：防重复点，成功后原地重建列表。 */
    private void importLxFromUrl(String url, boolean[] changed, boolean[] importing, Runnable rebuild) {
        if (importing[0]) {
            Notify.show("正在导入洛雪音源，请稍候");
            return;
        }
        importing[0] = true;
        rebuild.run();
        MusicSourceManager.importFromUrlAsync(url, new MusicSourceManager.ImportCallback() {
            @Override
            public void onImported(MusicSource source) {
                importing[0] = false;
                changed[0] = true;
                refreshSource();
                Notify.show("洛雪音源已导入：" + source.displayName() + "，已并入全部源");
                rebuild.run();
            }

            @Override
            public void onError(String message) {
                importing[0] = false;
                Notify.show("导入失败：" + message);
                rebuild.run();
            }
        });
    }

    /** 自定义链接导入框：输入框 + 导入/取消，空链接不关框，软键盘自动弹出。 */
    private void showLxUrlDialog(LinearLayout container, boolean[] changed,
                                 boolean[] importing, Runnable rebuild) {
        Context context = container.getContext();
        float density = getResources().getDisplayMetrics().density;
        EditText input = new EditText(context);
        input.setHint("粘贴洛雪音源链接（https://…js）");
        input.setSingleLine(true);
        input.setTextSize(16);
        input.setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface));
        input.setHintTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant));
        int pad = (int) (20 * density);
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, (int) (8 * density), pad, 0);
        box.addView(input);
        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                .setTitle("导入洛雪音源")
                .setMessage("粘贴音源链接，导入后并入全部源一起搜索")
                .setView(box)
                .setPositiveButton("导入", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String url = input.getText().toString().trim();
                if (TextUtils.isEmpty(url)) {
                    Notify.show("请先粘贴洛雪音源链接");
                    input.requestFocus();
                    return;
                }
                dialog.dismiss();
                container.setTag("lx-custom");
                importLxFromUrl(url, changed, importing, rebuild);
            });
            input.requestFocus();
            InputMethodManager imm = (InputMethodManager) context
                    .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        });
        input.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                android.widget.Button positive = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
                if (positive != null) positive.performClick();
                return true;
            }
            return false;
        });
        dialog.show();
    }

    /** 源管理一行：勾选框 + 站名/类型 + 已启用/停用，整行可聚焦点击切换。 */
    private View siteToggleRow(Context context, Site site, float density, boolean[] changed) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setFocusable(true);
        row.setClickable(true);
        row.setForeground(androidx.core.content.ContextCompat.getDrawable(
                context, R.drawable.selector_music_light_focus_row));
        row.setBackgroundResource(R.drawable.shape_music_light_row);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = (int) (10 * density);
        row.setLayoutParams(params);
        row.setPadding((int) (16 * density), (int) (12 * density),
                (int) (16 * density), (int) (12 * density));

        CheckBox check = new CheckBox(context);
        check.setFocusable(false);
        check.setClickable(false);
        check.setChecked(MusicT4.isSiteEnabled(site));
        check.setButtonTintList(ColorStateList.valueOf(
                themeColor(androidx.appcompat.R.attr.colorPrimary)));
        row.addView(check);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textParams.setMarginStart((int) (10 * density));
        texts.setLayoutParams(textParams);
        texts.addView(sourceRowText(context, MusicT4.displayName(site), true));
        TextView type = sourceRowText(context, MusicT4.typeLabel(site), false);
        type.setTextSize(13);
        texts.addView(type);
        row.addView(texts);

        TextView state = sourceRowText(context, check.isChecked() ? "已启用" : "停用", true);
        state.setTextColor(themeColor(check.isChecked()
                ? androidx.appcompat.R.attr.colorPrimary
                : com.google.android.material.R.attr.colorOnSurfaceVariant));
        row.addView(state);

        row.setOnClickListener(view -> {
            boolean enabled = !MusicT4.isSiteEnabled(site);
            MusicT4.setSiteEnabled(site, enabled);
            check.setChecked(enabled);
            state.setText(enabled ? "已启用" : "停用");
            state.setTextColor(themeColor(enabled
                    ? androidx.appcompat.R.attr.colorPrimary
                    : com.google.android.material.R.attr.colorOnSurfaceVariant));
            changed[0] = true;
            refreshSource();
        });
        return row;
    }

    private TextView sourceRowText(Context context, String text, boolean bold) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(16);
        view.setTextColor(themeColor(bold
                ? com.google.android.material.R.attr.colorOnSurface
                : com.google.android.material.R.attr.colorOnSurfaceVariant));
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    // ---------- 五入口动作 ----------

    /** 每日推荐：热歌榜队列直达播放；热歌未到则退到榜单分类直达播放。 */
    private void openDaily() {
        invalidatePlayIntent();
        // 源集合变过（别处停用后从收藏/已下载点每日推荐）不播旧热歌缓存，先清再拉。
        if (!currentAudioSiteKeys().equals(audioSiteKeys)) {
            clearBrowseCache();
            mode = Mode.BROWSE;
            currentCategoryId = "";
            searchKeyword = "";
            updateChrome();
            binding.recycler.setLayoutManager(browseLayoutManager());
            binding.recycler.setAdapter(playlistAdapter);
            loadHome();
            Notify.show("每日推荐加载中，稍后再试");
            return;
        }
        hotPlayable = MusicUnified.prunePlayableTracks(hotPlayable);
        if (!hotPlayable.isEmpty()) {
            playAndOpen(new ArrayList<>(hotPlayable), 0);
            return;
        }
        if (!openEntryCategory("榜单", "排行", "推荐")) {
            Notify.show("每日推荐加载中，稍后再试");
        }
    }

    private boolean openEntryCategory(String... keywords) {
        // 分类缓存是旧源集合的（别处停用后从本地页签点入口）：不拿旧分类拉停用源，
        // 清缓存回首页重拉，分类到齐后再点。返回 true 表示已处理，不再叠加提示。
        if (!currentAudioSiteKeys().equals(audioSiteKeys)) {
            clearBrowseCache();
            mode = Mode.BROWSE;
            currentCategoryId = "";
            searchKeyword = "";
            updateChrome();
            binding.recycler.setLayoutManager(browseLayoutManager());
            binding.recycler.setAdapter(playlistAdapter);
            loadHome();
            Notify.show("分类加载中，稍后再试");
            return true;
        }
        for (String keyword : keywords) {
            for (int i = 0; i < categories.size(); i++) {
                if (categories.get(i).name != null && categories.get(i).name.contains(keyword)) {
                    selectCategory(i, true, false);
                    return true;
                }
            }
        }
        Notify.show("暂无「" + keywords[0] + "」分类");
        return false;
    }

    /** 本地模式返回浏览时焦点落回的入口（收藏/最近已在左列深条内，浏览态可见，直接落回对应项）。 */
    private View entryForMode(Mode target) {
        if (binding == null) return null;
        if (target == Mode.DOWNLOADED) return binding.entryDownloaded;
        if (target == Mode.FAVORITES) return binding.favEntry;
        if (target == Mode.RECENT) return binding.recentEntry;
        return null;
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

    /** 作废在途「加载完进播放页」意图：切页签/回首页/方向键浏览后迟到回调不再自动打开播放。 */
    private void invalidatePlayIntent() {
        playIntentGeneration++;
        autoPlayCategory = false;
        cancelToken(playToken);
        playToken = null;
    }

    // ---------- 本地页签：收藏 / 最近 / 已下载 ----------

    private void showFavorites() {
        generation++;
        cancelPageAndSearch();
        loading = false;
        cancelLoadingMore();
        autoAdvanceCategory = false;
        invalidatePlayIntent();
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
        invalidatePlayIntent();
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
        invalidatePlayIntent();
        retryAction = null;
        mode = Mode.DOWNLOADED;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        binding.recycler.setAdapter(downloadAdapter);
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
        new MaterialAlertDialogBuilder(requireContext()) // 对话框随主程序主题，不写死浅色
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

    // ---------- 浏览：歌单广场网格 + 热歌榜 / 分类网格 ----------

    /** 首页网格布局：右列歌单 3 列大卡（3x2），热歌标题/行整行 span=3。 */
    private GridLayoutManager browseLayoutManager() {
        GridLayoutManager manager = new GridLayoutManager(requireContext(), 3);
        manager.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override
            public int getSpanSize(int position) {
                return playlistAdapter != null && playlistAdapter.isFullSpan(position) ? 3 : 1;
            }
        });
        return manager;
    }

    private boolean isHomeGrid() {
        return mode == Mode.BROWSE && currentCategoryId.isEmpty();
    }

    /**
     * 恢复缓存/分页追加前修剪来源已被停用的项与热歌（新数据逻辑层已过滤，旧页靠这里）：
     * 合并歌手停用来源的徽标/源数重建、主项停用提升启用来源，热歌候选同样修剪。
     */
    private void pruneDisabledItems() {
        List<MusicUnified.Item> prunedBrowse = MusicUnified.pruneDisabledItems(browseItems);
        browseItems.clear();
        browseItems.addAll(prunedBrowse);
        homeItems = MusicUnified.pruneDisabledItems(homeItems);
        hotPlayable = MusicUnified.prunePlayableTracks(hotPlayable);
    }

    /** 回首页：歌单广场混排 + 热歌榜（分类网格/本地/搜索返回逐级先到这里）。 */
    private void showHomeGrid() {
        mode = Mode.BROWSE;
        generation++;
        loading = false;
        cancelLoadingMore();
        cancelPageAndSearch();
        invalidatePlayIntent();
        autoAdvanceCategory = false;
        currentCategoryId = "";
        searchKeyword = "";
        page = 1;
        hasMore = false;
        updateChrome();
        if (pendingCategoriesBuild) {
            pendingCategoriesBuild = false;
            buildCategories();
        }
        binding.recycler.setLayoutManager(browseLayoutManager());
        binding.recycler.setAdapter(playlistAdapter);
        if (!currentAudioSiteKeys().equals(audioSiteKeys)) {
            // 源集合变过：不恢复旧缓存，loadHome 先清旧歌单/热歌/分类再拉。
            loadHome();
            ensureVisibleFocus();
            return;
        }
        pruneDisabledItems();
        browseItems.clear();
        browseItems.addAll(homeItems);
        refreshPlaylistAdapter();
        if (!browseItems.isEmpty() || !hotPlayable.isEmpty()) setStatus("");
        else if (!homeLoaded && !loading) loadHome();
        ensureVisibleFocus();
    }

    private void showBrowse() {
        if (!currentAudioSiteKeys().equals(audioSiteKeys)) {
            showHomeGrid();
            return;
        }
        mode = Mode.BROWSE;
        generation++;
        loading = false;
        cancelLoadingMore();
        invalidatePlayIntent();
        updateChrome();
        if (pendingCategoriesBuild) {
            pendingCategoriesBuild = false;
            buildCategories();
        }
        binding.recycler.setLayoutManager(browseLayoutManager());
        binding.recycler.setAdapter(playlistAdapter);
        pruneDisabledItems();
        if (!browseItems.isEmpty()) {
            // 保留之前浏览内容（首页混排或某分类）：本地页签/搜索回来直接恢复网格，不空白。
            refreshPlaylistAdapter();
            setStatus("");
        } else if (!homeItems.isEmpty()) {
            browseItems.addAll(homeItems);
            refreshPlaylistAdapter();
            setStatus("");
        } else if (!categories.isEmpty() && !currentCategoryId.isEmpty()) {
            int index = categoryIndex(currentCategoryId);
            selectCategory(index >= 0 ? index : 0);
        } else {
            // 首页混排还没到：等 loadHome 回调填充（网格含热歌榜），不自动跳分类。
            refreshPlaylistAdapter();
            if (!homeLoaded && !loading) loadHome();
        }
    }

    /** 五入口选中态：白行上选中标题蓝、常态深墨（不走主题色，免浅底白字）；副标题灰色由布局定，不动。 */
    private void updateEntryStyles() {
        if (binding == null) return;
        int active = COLOR_ENTRY_ACTIVE;
        int normal = COLOR_INK;
        int index = categoryIndex(currentCategoryId);
        String categoryName = index >= 0 && categories.get(index).name != null
                ? categories.get(index).name : "";
        styleEntryLabel(binding.entryDaily, isHomeGrid(), active, normal);
        styleEntryLabel(binding.entryPlaylists,
                mode == Mode.BROWSE && categoryName.contains("歌单"), active, normal);
        styleEntryLabel(binding.entryCharts, mode == Mode.BROWSE
                && (categoryName.contains("榜单") || categoryName.contains("排行")), active, normal);
        styleEntryLabel(binding.entryArtists,
                mode == Mode.BROWSE && categoryName.contains("歌手"), active, normal);
        styleEntryLabel(binding.entryDownloaded, mode == Mode.DOWNLOADED, active, normal);
    }

    private void styleEntryLabel(View entry, boolean selected, int active, int normal) {
        // v6 入口行：child0 封面 FrameLayout + child1 LinearLayout(标题+副标题) + child2 ›，
        // 标题是 child1 内第一个 TextView；只给标题设色，副标题/› 不动。
        if (entry instanceof ViewGroup group && group.getChildCount() > 1
                && group.getChildAt(1) instanceof ViewGroup texts && texts.getChildCount() > 0
                && texts.getChildAt(0) instanceof TextView label) {
            label.setTextColor(selected ? active : normal);
        } else if (entry instanceof ViewGroup oldGroup && oldGroup.getChildCount() > 1
                && oldGroup.getChildAt(1) instanceof TextView oldLabel) {
            // 旧行结构兜底（child1 直接是标题），布局切换前后都不丢选中色。
            oldLabel.setTextColor(selected ? active : normal);
        }
    }

    /** 主题属性取色：背景/文字随主程序主题，不写死颜色。 */
    private int themeColor(int attr) {
        return com.google.android.material.color.MaterialColors.getColor(
                requireContext(), attr, 0xFF888888);
    }

    /** 按当前模式切换各区块显隐与返回键拦截。 */
    private void updateChrome() {
        if (binding == null) return;
        boolean browse = mode == Mode.BROWSE;
        boolean detail = mode == Mode.DETAIL;
        // 顶栏已合并一行：搜索胶囊隐藏用 INVISIBLE 占位，全部源药丸仍靠右、行高不变。
        binding.searchRow.setVisibility(browse || mode == Mode.SEARCH ? View.VISIBLE : View.INVISIBLE);
        binding.entriesRow.setVisibility(detail ? View.GONE : View.VISIBLE);
        binding.sectionHeader.setVisibility(browse ? View.VISIBLE : View.GONE);
        binding.categoryScroll.setVisibility(browse && !extraCategories.isEmpty()
                ? View.VISIBLE : View.GONE);
        if (browse) {
            int index = categoryIndex(currentCategoryId);
            binding.sectionTitle.setText(index >= 0
                    ? categories.get(index).name + " · 全部源" : "歌单广场");
        }
        binding.detailHeader.setVisibility(detail ? View.VISIBLE : View.GONE);
        if (!detail) binding.flagScroll.setVisibility(View.GONE);
        if (mode != Mode.RECENT) binding.clearRecent.setVisibility(View.GONE);
        if (mode != Mode.DOWNLOADED) {
            binding.downloadBar.setVisibility(View.GONE);
            if (downloadAdapter != null && downloadAdapter.isSelecting()) downloadAdapter.setSelecting(false);
        }
        // 返回逐级：非浏览或分类网格先回首页，首页根部不拦截（退出音乐页）。
        if (backCallback != null) backCallback.setEnabled(!browse || !currentCategoryId.isEmpty());
        updateEntryStyles();
        updateCategoryStyles();
    }

    /**
     * 统一首页：全部真音乐源并行拉取、陆续混排回调。未选分类时网格即首页混排；
     * 已选分类/在搜索/本地页签时只更新分类与首页快照，不抢当前网格与焦点。
     */
    private void loadHome() {
        cancelToken(homeToken);
        cancelLoadingMore();
        String signature = currentAudioSiteKeys();
        boolean sourcesChanged = !signature.equals(audioSiteKeys);
        audioSiteKeys = signature;
        if (sourcesChanged) clearBrowseCache();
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
                homeItems = MusicUnified.pruneDisabledItems(snapshot.items);
                hotPlayable = new ArrayList<>();
                for (MusicUnified.UnifiedTrack track
                        : MusicUnified.pruneDisabledTracks(snapshot.hotTracks)) {
                    hotPlayable.add(track.toPlayableTrack());
                }
                homeComplete = snapshot.complete;
                boolean categoriesChanged = !sameCategoryNames(categories, snapshot.categories);
                categories = snapshot.categories == null ? new ArrayList<>() : snapshot.categories;
                if (categoriesChanged && mode == Mode.BROWSE) buildCategories();
                else if (categoriesChanged) pendingCategoriesBuild = true; // 本地/搜索页不重建页签抢焦点，回浏览再建
                else updateCategoryStyles();
                homeLoaded = !categories.isEmpty() || !homeItems.isEmpty() || !hotPlayable.isEmpty();
                homeEntryCovers = MusicEntryCovers.fromHome(homeItems, hotEntryCovers());
                applyEntryCovers();
                if (mode == Mode.BROWSE && currentCategoryId.isEmpty() && TextUtils.isEmpty(searchKeyword)) {
                    browseItems.clear();
                    browseItems.addAll(homeItems);
                    refreshPlaylistAdapter();
                    if (!browseItems.isEmpty() || !hotPlayable.isEmpty()) setStatus("");
                    ensureVisibleFocus();
                }
                if (!snapshot.complete) return;
                loading = false;
                if (mode != Mode.BROWSE || !currentCategoryId.isEmpty()
                        || !TextUtils.isEmpty(searchKeyword)) return;
                if (browseItems.isEmpty() && hotPlayable.isEmpty() && categories.isEmpty()) {
                    setRetryStatus(failedText("暂无可用音乐内容", snapshot.failedSources));
                } else if (browseItems.isEmpty() && hotPlayable.isEmpty()) {
                    // 首页无混排歌单也无热歌但有分类：自动落第一个分类（不自动播，空了往后找）。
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
                // 无可用源（全部停用）时旧歌单/热歌/分类下屏，不停用后还显示。
                clearBrowseCache();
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

    /** 当前浏览网格是否已有可点卡片（首页含热歌行，分类只算混排卡片）。 */
    private boolean hasBrowseCards() {
        return mode == Mode.BROWSE
                && (!browseItems.isEmpty() || (isHomeGrid() && !hotPlayable.isEmpty()));
    }

    private void setRetryStatus(String text) {
        // 竞态/残留守卫：分类网格与取歌是并行回调，取歌失败（单歌单暂无歌曲/
        // 分类汇总为空）可能在卡片上屏之后才到。已有卡片时这不是整页空状态，
        // 不在卡片上方留「暂无歌曲 点击重试」；改瞬时提示，卡片仍可点、再点即重试。
        // 不清 retryAction：并行分类页若随后真空，handleEmptyCategory 还要用它重试。
        if (hasBrowseCards()) {
            setStatus("");
            Notify.show(text);
            return;
        }
        setStatus(text + "\n点击重试");
        // 只有可重试的失败文案可聚焦，OK 才有动作（A4）。
        if (binding != null) {
            binding.status.setFocusable(true);
            binding.status.setClickable(true);
        }
    }

    /**
     * 五入口之外的分类（新碟/专辑等）小药丸行：歌单/榜单/歌手已由五入口承载不重复，
     * 其余分类保留入口，点按同样直达播放。无额外分类时整行隐藏。
     */
    private void buildCategories() {
        binding.categories.removeAllViews();
        categoryButtons.clear();
        extraCategories.clear();
        for (int i = 0; i < categories.size(); i++) {
            MusicUnified.Category category = categories.get(i);
            String name = category.name == null ? "" : category.name;
            if (name.contains("歌单") || name.contains("榜单")
                    || name.contains("排行") || name.contains("歌手")) continue;
            int index = i;
            com.google.android.material.button.MaterialButton button = chip(name);
            button.setOnClickListener(view -> selectCategory(index, true, false));
            categoryButtons.add(button);
            extraCategories.add(category);
            binding.categories.addView(button);
        }
        updateChrome();
        wireRowLeftRight(chipRowViews());
        // 重建药丸会带走旧焦点：焦点丢失/脱离时救回可见控件。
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
        // 从收藏/最近/已下载/搜索点分类也要回浏览网格。
        if (mode != Mode.BROWSE) {
            mode = Mode.BROWSE;
            binding.recycler.setLayoutManager(browseLayoutManager());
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
        updateChrome();
        if (autoPlay) playCategoryTracks(category, categoryPlayToken);
        loadCategoryPage(category, 1, false);
    }

    private void updateCategoryStyles() {
        for (int i = 0; i < categoryButtons.size() && i < extraCategories.size(); i++) {
            boolean selected = mode == Mode.BROWSE && TextUtils.isEmpty(searchKeyword)
                    && extraCategories.get(i).id.equals(currentCategoryId);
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
                            browseItems.addAll(MusicUnified.pruneDisabledItems(snapshot.items));
                        } else if (snapshot.complete) {
                            // 追加只在整页到齐时做一次，避免陆续回调把同一页重复追加。
                            for (MusicUnified.Item item
                                    : MusicUnified.pruneDisabledItems(snapshot.items)) {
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
                        pruneDisabledItems();
                        hasMore = snapshot.hasMore;
                        refreshPlaylistAdapter();
                        captureCategoryEntryCover(category);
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
                for (MusicUnified.UnifiedTrack track
                        : MusicUnified.pruneDisabledTracks(snapshot.tracks)) {
                    // 多源候选挂在 playable 上，播放解析逐个容灾；行徽标由 adapter 读候选来源。
                    list.add(track.toPlayableTrack());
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

    // ---------- 五入口真实封面 ----------

    /** 热歌封面序列（每日推荐/排行榜/歌手入口的候选，按榜单名次序）。 */
    private List<MusicEntryCovers.Cover> hotEntryCovers() {
        List<MusicEntryCovers.Cover> covers = new ArrayList<>();
        for (MusicTrack track : hotPlayable) {
            if (track != null && !TextUtils.isEmpty(track.effectiveCover())) {
                covers.add(new MusicEntryCovers.Cover(track.name, track.effectiveCover()));
            }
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

    /** 五入口封面上屏：分类代表封面优先于首页挑的，挑不到的保留玻璃占位底+音符。 */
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

    private void refreshPlaylistAdapter() {
        // 最后一道上屏过滤：网格与热歌区块里停用源项/候选/合并徽标不显示，
        // 就地修剪 browseItems 使点开歌单的 id 查找与上屏项一致。
        pruneDisabledItems();
        List<MusicPlaylist> items = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (MusicUnified.Item item : browseItems) {
            items.add(item.toPlaylist());
            labels.add(item.sourceLabel);
        }
        // 热歌榜只在首页网格下方展示；分类网格不带热歌区块。
        playlistAdapter.setItems(items, labels, isHomeGrid() ? hotPlayable : null);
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
                if (binding == null || !resumed || mode != Mode.BROWSE
                        || playIntent != playIntentGeneration) return;
                if (list == null || list.isEmpty()) {
                    // 与取歌失败同口径：网格还有卡片时只瞬时提示，不留空状态残留。
                    setRetryStatus(getString(R.string.music_empty));
                    return;
                }
                setStatus("");
                playAndOpen(list);
            }

            @Override
            public void onError(String message) {
                if (binding == null || !resumed || mode != Mode.BROWSE
                        || playIntent != playIntentGeneration) return;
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
        // 已打开播放页：作废其它在途意图，迟到回调不再叠开第二个播放页。
        invalidatePlayIntent();
        // 进播放页前作废在途加载更多，返回时标志已清、页码未推进可重试同一页。
        cancelLoadingMore();
        tracks = list;
        MusicPlayer.play(list, position);
        startActivity(new Intent(requireContext(), MusicPlayerActivity.class));
    }

    // ---------- TV 遥控焦点图（MusicActivity.dispatchKeyEvent 转发，只处理按下） ----------
    //
    // 结构（只含当前可见区；左列在详情隐藏，其余模式可见）：
    //   顶栏行   搜索框 + 搜索按钮 + 全部源·N 药丸合并一行（OK 打开源管理；
    //            收藏/最近/已下载/详情搜索胶囊 INVISIBLE，只剩全部源）
    //   左列     每日推荐/歌单/排行榜/歌手/已下载五入口竖排白行
    //            + 底部收藏·最近深条（收藏左半 ↔ 最近右半）
    //   右列     歌单广场标题/说明（不可聚焦）→ 分类药丸行（五入口外分类，无则隐藏）
    //            → 中间行（详情头/多选栏/清空最近/重试文案）→ 网格
    //   网格     首页/分类歌单 3 列大卡 + 热歌榜全宽列表（标题行不可聚焦）；
    //            搜索/收藏/最近/已下载双列
    //   播放条   整条（OK 进播放页）↔ 关闭 X ↔ 暂停 ↔ 下一首（没歌时隐藏）
    //
    // 上下：顶栏上→播放条（隐藏自锁），下→左列首入口（左列隐藏的详情态
    //   →右列上方行/网格首行）；五入口上下顺序移动，首入口上→顶栏就近，
    //   末入口下→收藏，收藏/最近上→末入口、下→播放条（隐藏自锁）；
    //   药丸上→顶栏就近，下→中间行/网格首行就近列；中间行上下在
    //   药丸↔中间行↔网格间逐行走；网格首行上→右列上方行（中间行末行/
    //   药丸，无则顶栏就近）；网格行间上下同列（末行不满落最后一项）；
    //   歌单末行下→热歌第一首，热歌逐首上下、首首上回歌单末项（无歌单
    //   时同网格首行上）、末首下→播放条；分类还有下一页/加载中时末行
    //   下先加载更多自锁，不掉进播放条；播放条上/返回/菜单→回原位置，下自锁。
    // 左右：顶栏/药丸/中间行/播放条行内逐个移动、两端自锁；五入口左自锁、
    //   右→网格首行首列（网格空→中间行/药丸/播放条/自锁，保重试与分类可达）；
    //   收藏左自锁、右→最近，最近左→收藏、右→网格首行首列（空同上）；
    //   网格行内移动不换行，第一列/热歌行左→左列按纵坐标就近
    //   （入口/收藏/最近，左列隐藏时自锁），行尾右自锁；
    //   搜索框左右在搜索框↔搜索按钮链内（不移光标，遥控以移焦为先）。
    // 菜单：任意位置跳播放条暂停键并存原位置，条内再按菜单回原位置；条隐藏不拦截。
    // 返回：播放条内回原位置；搜索态退搜索；搜索框有未提交文字先清空；
    //   其余逐级走 backCallback（多选取消→本地/详情/分类回首页→首页根部退出）。
    // 源管理/删除确认框是独立窗口，按键不进本方法，返回关框由其自身处理。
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
                // 方向键移焦浏览 = 改主意看列表：作废在途直达播放意图，
                // 迟到回调不再在列表里自动打开播放页。
                invalidatePlayIntent();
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

    // ----- 区域定义（顶栏行 / 左列五入口+收藏·最近 / 右列药丸+中间行 /
    //       网格/热歌列表 / 播放条） -----

    /** 顶栏合并行，左右序与视觉一致：搜索框 → 搜索按钮 → 全部源药丸；搜索隐藏时只剩全部源。 */
    private List<View> topRowViews() {
        List<View> row = new ArrayList<>();
        if (binding == null) return row;
        if (binding.searchRow.isShown()) {
            row.add(binding.searchInput);
            row.add(binding.searchGo);
        }
        if (binding.source.isShown()) row.add(binding.source);
        return row;
    }

    /** 左列五入口，自上而下与视觉一致；左列隐藏（详情态）时为空。 */
    private List<View> entryColumnViews() {
        List<View> column = new ArrayList<>();
        if (binding == null || !binding.entriesRow.isShown()) return column;
        column.add(binding.entryDaily);
        column.add(binding.entryPlaylists);
        column.add(binding.entryCharts);
        column.add(binding.entryArtists);
        column.add(binding.entryDownloaded);
        return column;
    }

    /** 左列底部收藏·最近深条，左右序与视觉一致；随左列显隐（详情隐藏，其余模式可见）。 */
    private List<View> favRecentViews() {
        List<View> row = new ArrayList<>();
        if (binding == null || !binding.entriesRow.isShown()) return row;
        if (binding.favEntry.isShown()) row.add(binding.favEntry);
        if (binding.recentEntry.isShown()) row.add(binding.recentEntry);
        return row;
    }

    /** 左列全部可聚焦项（五入口 + 收藏/最近），网格第一列左键按纵坐标就近落焦用。 */
    private List<View> leftColumnViews() {
        List<View> column = entryColumnViews();
        column.addAll(favRecentViews());
        return column;
    }

    private List<View> chipRowViews() {
        List<View> row = new ArrayList<>();
        if (binding == null || !binding.categoryScroll.isShown()) return row;
        for (View view : categoryButtons) if (view.isShown()) row.add(view);
        return row;
    }

    /** 右列网格上方的全部可见行（分类药丸 → 中间行），按布局顺序；标题/说明不可聚焦不在内。 */
    private List<List<View>> rightRowsAboveGrid() {
        List<List<View>> rows = new ArrayList<>();
        if (!chipRowViews().isEmpty()) rows.add(chipRowViews());
        rows.addAll(middleRows());
        return rows;
    }

    /** 网格上方的可选行：详情头、多选栏、清空最近、重试文案。 */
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
        row.add(miniBar.closeView());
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

    /**
     * 左列 nextFocus 兜底链（按键拦截的显式移焦为主）：五入口上下顺序链、
     * 左自锁、右指网格（ViewGroup 落焦进首个可聚焦子项）；首入口上指搜索框
     * （搜索隐藏的模式靠显式移焦落全部源），末入口下指收藏；
     * 收藏左自锁/右指最近，最近左指收藏/右指网格，两者上指末入口、下自锁
     * （下进播放条由显式移焦处理，播放条子项无稳定 id 不在此接）。
     */
    private void wireLeftColumnFocus() {
        if (binding == null) return;
        List<View> entries = new ArrayList<>();
        entries.add(binding.entryDaily);
        entries.add(binding.entryPlaylists);
        entries.add(binding.entryCharts);
        entries.add(binding.entryArtists);
        entries.add(binding.entryDownloaded);
        for (int i = 0; i < entries.size(); i++) {
            View entry = entries.get(i);
            entry.setNextFocusLeftId(entry.getId());
            entry.setNextFocusRightId(binding.recycler.getId());
            entry.setNextFocusUpId(i > 0 ? entries.get(i - 1).getId()
                    : binding.searchInput.getId());
            entry.setNextFocusDownId(i + 1 < entries.size() ? entries.get(i + 1).getId()
                    : binding.favEntry.getId());
        }
        binding.favEntry.setNextFocusLeftId(binding.favEntry.getId());
        binding.favEntry.setNextFocusRightId(binding.recentEntry.getId());
        binding.favEntry.setNextFocusUpId(binding.entryDownloaded.getId());
        binding.favEntry.setNextFocusDownId(binding.favEntry.getId());
        binding.recentEntry.setNextFocusLeftId(binding.favEntry.getId());
        binding.recentEntry.setNextFocusRightId(binding.recycler.getId());
        binding.recentEntry.setNextFocusUpId(binding.entryDownloaded.getId());
        binding.recentEntry.setNextFocusDownId(binding.recentEntry.getId());
    }

    // ----- 上下移动 -----

    private boolean moveVertical(View focus, boolean down) {
        if (miniBar.containsFocus(focus)) {
            if (!down) restoreFocusBeforeMini();
            return true;
        }
        if (focus.getParent() == binding.recycler) {
            moveGridVertical(focus, down);
            return true;
        }
        // 顶栏：上跳播放条（隐藏自锁）；下进左列首入口，左列隐藏（详情）
        // 则进右列上方首行/网格首行，不丢焦。
        if (topRowViews().contains(focus)) {
            if (!down) {
                if (miniBar.isBarVisible()) jumpToMiniBar(focus);
            } else if (!entryColumnViews().isEmpty()) {
                binding.entryDaily.requestFocus();
            } else {
                focusRightFirstRowOrGrid(focus);
            }
            return true;
        }
        // 左列五入口：上下顺序移动；首入口上回顶栏就近，末入口下进收藏
        // （收藏不可见时退到网格首行/播放条/自锁）。
        List<View> entries = entryColumnViews();
        int entryIndex = entries.indexOf(focus);
        if (entryIndex >= 0) {
            if (!down) {
                if (entryIndex > 0) entries.get(entryIndex - 1).requestFocus();
                else focusNearest(topRowViews(), focus);
            } else if (entryIndex + 1 < entries.size()) {
                entries.get(entryIndex + 1).requestFocus();
            } else if (binding.favEntry.isShown()) {
                binding.favEntry.requestFocus();
            } else {
                focusGridFirstRowOrMini(focus);
            }
            return true;
        }
        // 收藏·最近深条：上回末入口，下进播放条（隐藏自锁）。
        if (favRecentViews().contains(focus)) {
            if (!down) {
                if (!entries.isEmpty()) entries.get(entries.size() - 1).requestFocus();
                else focusNearest(topRowViews(), focus);
            } else if (miniBar.isBarVisible()) {
                jumpToMiniBar(focus);
            }
            return true;
        }
        // 右列上方行（药丸 → 中间行）：上下逐行走，上出顶栏就近，
        // 下出网格首行就近列（网格空进播放条/自锁）。
        List<List<View>> rows = rightRowsAboveGrid();
        for (int i = 0; i < rows.size(); i++) {
            if (!rows.get(i).contains(focus)) continue;
            if (!down) {
                if (i > 0) focusNearest(rows.get(i - 1), focus);
                else focusNearest(topRowViews(), focus);
            } else if (i + 1 < rows.size()) {
                focusNearest(rows.get(i + 1), focus);
            } else {
                focusGridFirstRowOrMini(focus);
            }
            return true;
        }
        return false;
    }

    /** 进右列：上方首行就近落焦，无上方行则网格首行/播放条/自锁。 */
    private void focusRightFirstRowOrGrid(View from) {
        List<List<View>> rows = rightRowsAboveGrid();
        if (!rows.isEmpty()) focusNearest(rows.get(0), from);
        else focusGridFirstRowOrMini(from);
    }

    /** 网格首行/首首热歌上键：右列上方末行就近，无则顶栏就近，再无则左列首入口，不丢焦。 */
    private void focusAboveGrid(View from) {
        List<List<View>> rows = rightRowsAboveGrid();
        if (!rows.isEmpty()) {
            focusNearest(rows.get(rows.size() - 1), from);
        } else if (!topRowViews().isEmpty()) {
            focusNearest(topRowViews(), from);
        } else if (!entryColumnViews().isEmpty()) {
            binding.entryDaily.requestFocus();
        }
    }

    private void moveGridVertical(View focus, boolean down) {
        int position = binding.recycler.getChildAdapterPosition(focus);
        int count = binding.recycler.getAdapter() == null ? 0 : binding.recycler.getAdapter().getItemCount();
        if (position == RecyclerView.NO_POSITION || count <= 0) {
            ensureVisibleFocusNow();
            return;
        }
        int span = gridSpan();
        // 热歌行（全宽列表）：上下逐首移动；首首上回歌单网格末项，末首下进播放条/自锁。
        if (mode == Mode.BROWSE && playlistAdapter.isHotTrack(position)) {
            if (!down) {
                if (position > playlistAdapter.firstHotPosition()) focusGridPosition(position - 1);
                else if (playlistAdapter.playlistCount() > 0) {
                    focusGridPosition(playlistAdapter.playlistCount() - 1);
                } else {
                    // 无歌单只有热歌：首首上同网格首行上，回右列上方行/顶栏。
                    focusAboveGrid(focus);
                }
            } else if (position + 1 < count) {
                focusGridPosition(position + 1);
            } else if (miniBar.isBarVisible()) {
                jumpToMiniBar(focus);
            }
            return;
        }
        if (!down) {
            if (position >= span) {
                focusGridPosition(position - span);
            } else {
                // 网格首行上：右列上方行（中间行/药丸），无可聚焦行回顶栏就近。
                focusAboveGrid(focus);
            }
            return;
        }
        int playlistCount = mode == Mode.BROWSE ? playlistAdapter.playlistCount() : count;
        int target = position + span;
        if (target < playlistCount) {
            focusGridPosition(target);
        } else if (playlistCount > 0 && position / span < (playlistCount - 1) / span) {
            // 本列下方无项但还有下一行（末行不满）：落到歌单最后一项，不掉出网格。
            focusGridPosition(playlistCount - 1);
        } else if (mode == Mode.BROWSE && playlistAdapter.hasHot()) {
            // 歌单末行下进热歌榜第一首（跳过不可聚焦的标题行）。
            focusGridPosition(playlistAdapter.firstHotPosition());
        } else if (hasMorePages()) {
            // 真正末行但还有下一页：先加载更多并原地自锁，焦点不掉进播放条。
            if (!loading && !loadingMore) loadMore();
        } else if (miniBar.isBarVisible()) {
            jumpToMiniBar(focus);
        }
        // 无播放条时末行下自锁，焦点留在原项。
    }

    /**
     * 进网格首行就近列（出发点在左列时横坐标在网格左侧，列号钳到首列）；
     * 网格为空（空收藏/加载失败等）则去迷你条或自锁。
     */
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
        int target = Math.min(column, count - 1);
        // 首页无歌单只有热歌时首行是不可聚焦的标题行，落第一首热歌。
        if (mode == Mode.BROWSE && playlistAdapter.playlistCount() == 0
                && playlistAdapter.hasHot()) {
            target = playlistAdapter.firstHotPosition();
        }
        focusGridPosition(target);
    }

    /**
     * 左列（五入口/最近）右键进右列：网格非空落首行首列；网格为空先落右列
     * 上方行——中间行（重试文案等）优先、其次分类药丸，保空态下重试/换分类
     * 可达；上方行也没有才去迷你条或自锁。
     */
    private void focusGridFromLeft(View from) {
        int count = binding.recycler.getAdapter() == null ? 0 : binding.recycler.getAdapter().getItemCount();
        if (count > 0) {
            focusGridFirstRowOrMini(from);
            return;
        }
        List<List<View>> middle = middleRows();
        if (!middle.isEmpty()) {
            focusNearest(middle.get(middle.size() - 1), from);
        } else if (!chipRowViews().isEmpty()) {
            focusNearest(chipRowViews(), from);
        } else if (miniBar.isBarVisible()) {
            jumpToMiniBar(from);
        }
        // 右列无可聚焦项且无播放条时自锁，焦点留在左列原项。
    }

    /** 网格第一列/热歌行左键回左列：按纵坐标就近选入口/收藏/最近，无则首入口；左列隐藏自锁。 */
    private void focusLeftColumnNearest(View from) {
        List<View> column = leftColumnViews();
        if (!column.isEmpty()) focusNearestByY(column, from);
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
            // 热歌全宽行：左回左列就近（左列隐藏自锁），右自锁，不按网格列算。
            if (mode == Mode.BROWSE && playlistAdapter.isHotTrack(position)) {
                if (!right) focusLeftColumnNearest(focus);
                return true;
            }
            int span = gridSpan();
            int column = position % span;
            int limit = mode == Mode.BROWSE ? playlistAdapter.playlistCount() : count;
            if (right && column < span - 1 && position + 1 < limit) {
                focusGridPosition(position + 1);
            } else if (!right && column > 0) {
                focusGridPosition(position - 1);
            } else if (!right && column == 0) {
                // 第一列左回左列按纵坐标就近（左列隐藏的详情态自锁），不换行。
                focusLeftColumnNearest(focus);
            }
            // 行尾右自锁，不换行不丢焦。
            return true;
        }
        // 左列五入口：左自锁，右进网格首行首列（空见 focusGridFromLeft）。
        if (entryColumnViews().contains(focus)) {
            if (right) focusGridFromLeft(focus);
            return true;
        }
        // 收藏·最近深条：收藏左自锁/右到最近，最近左回收藏/右进网格。
        if (focus == binding.favEntry && binding.entriesRow.isShown()) {
            if (right && binding.recentEntry.isShown()) binding.recentEntry.requestFocus();
            else if (right) focusGridFromLeft(focus);
            return true;
        }
        if (focus == binding.recentEntry && binding.entriesRow.isShown()) {
            if (!right && binding.favEntry.isShown()) binding.favEntry.requestFocus();
            else if (right) focusGridFromLeft(focus);
            return true;
        }
        // 顶栏/分类药丸/中间行/播放条：行内逐个移动、两端自锁（禁用项跳过）。
        List<List<View>> rows = new ArrayList<>();
        if (!topRowViews().isEmpty()) rows.add(topRowViews());
        rows.addAll(rightRowsAboveGrid());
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

    private static int centerY(View view) {
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return location[1] + view.getHeight() / 2;
    }

    /**
     * 落到一列中纵坐标离出发控件最近的控件；收藏/最近同高并列时取后者
     * （最近靠网格侧），故等距也更新。列内无可聚焦项时退到首入口 entryDaily。
     */
    private void focusNearestByY(List<View> column, View from) {
        View best = null;
        int bestDistance = Integer.MAX_VALUE;
        int fromY = centerY(from);
        for (View view : column) {
            if (!view.isShown() || !view.isFocusable() || !view.isEnabled()) continue;
            int distance = Math.abs(centerY(view) - fromY);
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = view;
            }
        }
        if (best != null) best.requestFocus();
        else if (binding.entryDaily.isShown()) binding.entryDaily.requestFocus();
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

    /** 下一帧把焦点救回网格原位（无原位落首项），网格为空落五入口。 */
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

    /** 回跳迷你条前的位置：原控件还在用原控件，网格项被回收则按位置找回，都不行落网格原位/首项/入口。 */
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
        button.setTextSize(14);
        button.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        button.setCornerRadius((int) (17 * density));
        button.setPadding((int) (14 * density), 0, (int) (14 * density), 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, (int) (34 * density));
        params.setMarginEnd((int) (8 * density));
        button.setLayoutParams(params);
        button.setFocusable(true);
        if (button.getId() == View.NO_ID) button.setId(View.generateViewId());
        button.setForeground(androidx.core.content.ContextCompat.getDrawable(
                requireContext(), R.drawable.selector_music_focus_chip));
        styleChip(button, false);
        return button;
    }

    private void styleChip(com.google.android.material.button.MaterialButton button, boolean selected) {
        // v6 浅色药丸：未选白底深墨字，选中深藏青底白字（不走主题色，免浅底白字）；
        // 焦点环仍是 chip() 挂的蓝圈 foreground，不在此改。
        button.setBackgroundTintList(ColorStateList.valueOf(selected
                ? COLOR_CHIP_SELECTED : 0xFFFFFFFF));
        button.setTextColor(selected ? 0xFFFFFFFF : COLOR_INK);
        button.setStrokeColor(ColorStateList.valueOf(0x00000000));
        button.setStrokeWidth(0);
    }

    /** 初始焦点：已下载落已下载入口，其余落每日推荐（五入口首项）。 */
    private void requestInitialFocus() {
        if (binding == null) return;
        if (mode == Mode.DOWNLOADED && binding.entryDownloaded.isShown()) {
            binding.entryDownloaded.requestFocus();
        } else if (binding.entryDaily.isShown()) {
            binding.entryDaily.requestFocus();
        } else if (binding.source.isShown()) {
            binding.source.requestFocus();
        }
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

    /** 网格首项（已布局时）或五入口首项，作为操作后焦点落点。 */
    private View firstGridItemOrTab(Mode target) {
        if (binding != null) {
            RecyclerView.ViewHolder holder = binding.recycler.findViewHolderForAdapterPosition(0);
            if (holder != null && holder.itemView.isShown()
                    && holder.itemView.isFocusable()) return holder.itemView;
        }
        if (binding == null) return null;
        if (target == Mode.DOWNLOADED && binding.entryDownloaded.isShown()) {
            return binding.entryDownloaded;
        }
        return binding.entryDaily.isShown() ? binding.entryDaily : binding.source;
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

    /** 当前焦点有效则不动；丢失/隐藏/脱离时落到五入口或初始焦点。 */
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
