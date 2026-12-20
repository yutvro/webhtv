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
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.databinding.FragmentMusicBinding;
import com.fongmi.android.tv.music.MusicDownloads;
import com.fongmi.android.tv.music.MusicFavorites;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicRecent;
import com.fongmi.android.tv.music.MusicT4;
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
import java.util.HashMap;
import java.util.List;

/**
 * 羊壳式音乐首页（浅色流光版）：源药丸默认显示当前 T4 源，点开数据源弹窗在首页内切换，
 * 切换后分类页签 + 歌单网格直接刷新，不跳下一层界面。
 * 歌单点开是首页内二级视图（歌曲列表，返回回网格）；收藏/最近/已下载为本地页签，
 * 已下载点播本地文件、长按多选批量删除。只保留 T4 源（洛雪界面已去掉）。
 * TV 适配：歌单 5 列、歌曲/已下载双列，页签/药丸/列表项均可遥控聚焦（3dp 蓝圈 #0A84FF），
 * 已下载长按 OK 多选（key 计时，见 MusicDownloadAdapter），返回逐级由 backCallback 处理。
 */
public class MusicFragment extends BaseFragment {

    private enum Mode {BROWSE, DETAIL, FAVORITES, RECENT, DOWNLOADED}

    private FragmentMusicBinding binding;
    private MusicPlaylistAdapter playlistAdapter;
    private MusicTrackAdapter trackAdapter;
    private MusicDownloadAdapter downloadAdapter;
    private MusicMiniBar miniBar;
    private OnBackPressedCallback backCallback;

    private Site site;
    private Mode mode = Mode.BROWSE;
    private final List<Vod> vods = new ArrayList<>();
    private final List<com.google.android.material.button.MaterialButton> categoryButtons = new ArrayList<>();
    private final List<com.google.android.material.button.MaterialButton> flagButtons = new ArrayList<>();
    private final List<com.google.android.material.button.MaterialButton> tabButtons = new ArrayList<>();
    private List<Class> categories = new ArrayList<>();
    private List<Flag> flags = new ArrayList<>();
    private List<MusicTrack> tracks = new ArrayList<>();
    private Vod detailVod;
    private String detailCoverUrl = "";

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
    private int pageCount = 1;
    private String currentTid = "";
    private String searchKeyword = "";
    private int generation;
    // 空/失败自动重试与默认分类回退（不缓存空结果，避免切回来永远空白）。
    // autoAdvanceCategory 只由初始自动加载（loadHome 首个分类及其自动往后找）置位；
    // 手动点分类/搜索/本地页签/程序恢复一律清掉，空/失败只显示可重试，不自动跳下一分类。
    private int autoRetryCount;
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
        ensureT4Site();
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
                    showBrowse();
                    // 返回浏览后焦点落回刚才的本地页签（详情则回网格原位），不因 adapter 换绑丢失。
                    com.google.android.material.button.MaterialButton tab = tabButton(previous);
                    if (tab != null) restoreFocus(tab);
                    else restoreGridFocusLater(Mode.BROWSE);
                }
            }
        };
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), backCallback);
        if (hasAudioSite()) loadHome();
        else setStatus(getString(R.string.music_t4_no_site));
        binding.getRoot().post(this::requestInitialFocus);
    }

    @Override
    protected void initEvent() {
        wireRowLeftRight(sourceRowViews());
        binding.source.setOnClickListener(view -> showSourceManager());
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
                if (dy <= 0 || mode != Mode.BROWSE || loading || loadingMore || page >= pageCount) return;
                RecyclerView.LayoutManager manager = recyclerView.getLayoutManager();
                if (!(manager instanceof GridLayoutManager grid)) return;
                if (grid.findLastVisibleItemPosition() >= vods.size() - 6) loadMore();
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
        ensureT4Site();
        refreshSource();
        // 配置可能刚导入/切换：源变了或还没加载过就刷新首页内容。
        Site current = MusicT4.currentSite();
        boolean siteChanged = current != null && !current.isEmpty()
                && (site == null || !current.getKey().equals(site.getKey()));
        if (siteChanged) {
            site = current;
            // A2：源变了当前页签必须刷新/明确重载，本地页签也不能留旧网格。
            refreshAfterSiteChange();
        } else if (!homeLoaded && hasAudioSite()
                && (mode == Mode.BROWSE || mode == Mode.DETAIL)) {
            site = current;
            mode = Mode.BROWSE;
            updateChrome();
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
        if (binding != null && focusTracker != null) {
            binding.getRoot().getViewTreeObserver().removeOnGlobalFocusChangeListener(focusTracker);
        }
        focusTracker = null;
        if (miniBar != null) miniBar.release();
        miniBar = null;
        binding = null;
        super.onDestroyView();
    }

    // ---------- 源 ----------

    /** 强制 T4：已选站点仍在配置里则沿用，没选过自动选第一个音频站并记住。 */
    private void ensureT4Site() {
        Site current = MusicT4.currentSite();
        if (current != null && !current.isEmpty()) {
            MusicT4.setT4Site(current);
            if (site == null) site = current;
            return;
        }
        List<Site> sites = MusicT4.audioSites();
        if (!sites.isEmpty()) {
            MusicT4.setT4Site(sites.get(0));
            site = sites.get(0);
        }
    }

    private boolean hasAudioSite() {
        Site current = MusicT4.currentSite();
        return current != null && !current.isEmpty();
    }

    /** 药丸默认显示当前源（如 易听|音乐）。 */
    private void refreshSource() {
        if (binding == null) return;
        Site current = MusicT4.currentSite();
        if (current == null || current.isEmpty()) {
            binding.source.setText(R.string.music_t4_no_site);
            return;
        }
        String name = MusicT4.displayName(current);
        binding.source.setText(TextUtils.isEmpty(name) ? getString(R.string.music_t4_title)
                : name.contains("|") ? name : name + "|音乐");
    }

    /** 数据源下拉框：锚定源药丸正下方展开（lin 真机要求），宽与药丸相近略宽，
     * 8 个源上下选、焦点落当前源、OK 确认、返回/点外关闭回药丸，不居中不跑屏外。 */
    private void showSourceManager() {
        if (binding == null) return;
        List<Site> t4Sites = MusicT4.audioSites();
        float density = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(requireContext());
        root.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable sheetBg = new android.graphics.drawable.GradientDrawable();
        sheetBg.setColor(0xFFFFF7F0);
        sheetBg.setCornerRadius(20 * density);
        sheetBg.setStroke((int) density, 0xFFE8D5C8);
        root.setBackground(sheetBg);
        root.setPadding((int) (14 * density), (int) (12 * density), (int) (14 * density), (int) (14 * density));

        LinearLayout header = new LinearLayout(requireContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.TextView title = new android.widget.TextView(requireContext());
        title.setText("选择数据源");
        title.setTextColor(0xFF23202B);
        title.setTextSize(18);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        android.widget.TextView count = new android.widget.TextView(requireContext());
        count.setText(t4Sites.size() + " 个可选项");
        count.setTextColor(0xFF7A675C);
        count.setTextSize(13);
        header.addView(title);
        header.addView(count);
        root.addView(header);

        // PopupWindow 锚定药丸：showAsDropDown 在药丸正下方展开，系统保证不跑出屏幕。
        android.widget.PopupWindow popup = new android.widget.PopupWindow(requireContext());
        java.util.List<LinearLayout> rows = new java.util.ArrayList<>();
        LinearLayout selectedRow = null;
        if (t4Sites.isEmpty()) {
            android.widget.TextView empty = new android.widget.TextView(requireContext());
            empty.setText(R.string.music_t4_no_site);
            empty.setTextColor(0xFF7A675C);
            empty.setTextSize(16);
            empty.setFocusable(true);
            empty.setPadding(0, (int) (16 * density), 0, (int) (8 * density));
            root.addView(empty);
            empty.post(empty::requestFocus);
        }
        for (Site item : t4Sites) {
            boolean selected = item.getKey().equals(MusicT4.siteKey());
            LinearLayout row = sourceRow(MusicT4.displayName(item), "网络源", selected, density, view -> {
                popup.dismiss();
                switchSite(item);
            });
            rows.add(row);
            if (selected) selectedRow = row;
            root.addView(row);
        }
        for (int i = 0; i < rows.size(); i++) rows.get(i).setId(View.generateViewId());
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).setNextFocusUpId(rows.get(Math.max(0, i - 1)).getId());
            rows.get(i).setNextFocusDownId(rows.get(Math.min(rows.size() - 1, i + 1)).getId());
            rows.get(i).setNextFocusLeftId(rows.get(i).getId());
            rows.get(i).setNextFocusRightId(rows.get(i).getId());
        }
        // 返回键关下拉框（焦点在行上时拦截），关闭后焦点回药丸。
        root.setOnKeyListener((view, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE)) {
                popup.dismiss();
                return true;
            }
            return false;
        });
        for (LinearLayout row : rows) {
            row.setOnKeyListener((view, keyCode, event) -> {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE)) {
                    popup.dismiss();
                    return true;
                }
                return false;
            });
        }
        android.widget.ScrollView scroll = new android.widget.ScrollView(requireContext());
        scroll.setFocusable(false);
        scroll.setScrollbarFadingEnabled(true);
        scroll.addView(root);
        // 宽：药丸宽与 300dp 取大、上限 420dp；高：不超过药丸下方可用空间，超出滚动。
        int anchorWidth = binding.source.getWidth();
        int width = Math.min((int) (420 * density), Math.max(anchorWidth, (int) (300 * density)));
        int[] location = new int[2];
        binding.source.getLocationOnScreen(location);
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        int below = screenHeight - (location[1] + binding.source.getHeight()) - (int) (16 * density);
        int maxHeight = Math.max((int) (180 * density), below);
        popup.setContentView(scroll);
        popup.setWidth(width);
        popup.setHeight(ViewGroup.LayoutParams.WRAP_CONTENT);
        popup.setFocusable(true);
        popup.setOutsideTouchable(true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        popup.setElevation(12 * density);
        popup.setOnDismissListener(() -> {
            if (binding != null) restoreFocus(binding.source);
        });
        // 内容超高时限高滚动，保证下拉框完整在屏内。
        scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        if (scroll.getMeasuredHeight() > maxHeight) popup.setHeight(maxHeight);
        popup.showAsDropDown(binding.source, 0, (int) (8 * density));
        LinearLayout focusRow = selectedRow != null ? selectedRow
                : rows.isEmpty() ? null : rows.get(0);
        if (focusRow != null) {
            LinearLayout target = focusRow;
            target.post(() -> {
                target.requestFocus();
                // 当前源靠下时滚到可见。
                scroll.smoothScrollTo(0, Math.max(0, target.getTop() - (int) (60 * density)));
            });
        }
    }

    /** 首页内切换源：药丸更新，当前页签网格刷新/重载，不跳下一层（A2）。 */
    private void switchSite(Site item) {
        if (item == null) return;
        MusicT4.setT4Site(item);
        site = item;
        refreshSource();
        searchKeyword = "";
        if (binding != null) binding.searchInput.setText("");
        refreshAfterSiteChange();
    }

    /**
     * A2 刷新矩阵（切源/配置换源后）：
     * - 收藏/最近/已下载：留在当前页签，本地列表立即重读刷新；旧源分类/歌单
     *   失效清空（只留本地页签），离开本地页签回浏览时按新源 loadHome；
     * - 浏览/详情：回浏览网格，adapter 切回歌单并按新源明确重载。
     * 旧实现强制 mode=BROWSE 却不换 adapter，本地网格残留且同源时不重载。
     */
    private void refreshAfterSiteChange() {
        if (binding == null) return;
        generation++;
        loading = false;
        cancelLoadingMore();
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        homeLoaded = false;
        categories = new ArrayList<>();
        vods.clear();
        currentTid = "";
        if (mode == Mode.FAVORITES) {
            buildCategories();
            showFavorites();
        } else if (mode == Mode.RECENT) {
            buildCategories();
            showRecent();
        } else if (mode == Mode.DOWNLOADED) {
            buildCategories();
            showDownloaded();
        } else {
            mode = Mode.BROWSE;
            updateChrome();
            binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
            binding.recycler.setAdapter(playlistAdapter);
            playlistAdapter.setItems(new ArrayList<>());
            buildCategories();
            loadHome();
        }
        ensureVisibleFocus();
    }

    private LinearLayout sourceRow(String name, String sub, boolean selected, float density,
                                   View.OnClickListener click) {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding((int) (16 * density), (int) (16 * density), (int) (16 * density), (int) (16 * density));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(selected ? 0xFFE3F0FF : 0xB3FFFFFF);
        bg.setCornerRadius(16 * density);
        bg.setStroke((int) (1 * density), selected ? 0xFFB9D9FF : 0xB3FFFFFF);
        row.setBackground(bg);
        android.widget.TextView radio = new android.widget.TextView(requireContext());
        radio.setText(selected ? "✓" : "");
        radio.setTextColor(0xFFFFFFFF);
        radio.setTextSize(16);
        radio.setGravity(android.view.Gravity.CENTER);
        android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable();
        circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        if (selected) circle.setColor(0xFF0A84FF);
        else {
            circle.setColor(0xB3FFFFFF);
            circle.setStroke((int) (2 * density), 0xFFB9A99F);
        }
        radio.setBackground(circle);
        radio.setLayoutParams(new LinearLayout.LayoutParams((int) (34 * density), (int) (34 * density)));
        row.addView(radio);

        LinearLayout texts = new LinearLayout(requireContext());
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textsParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        textsParams.setMarginStart((int) (18 * density));
        texts.setLayoutParams(textsParams);
        android.widget.TextView nameView = new android.widget.TextView(requireContext());
        nameView.setText(name);
        nameView.setTextColor(selected ? 0xFF0A5CBD : 0xFF23202B);
        nameView.setTextSize(20);
        if (selected) nameView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        android.widget.TextView subView = new android.widget.TextView(requireContext());
        subView.setText(sub);
        subView.setTextColor(0xFF7A675C);
        subView.setTextSize(14);
        texts.addView(nameView);
        texts.addView(subView);
        row.addView(texts);

        row.setFocusable(true);
        row.setFocusableInTouchMode(true);
        row.setForeground(androidx.core.content.ContextCompat.getDrawable(
                requireContext(), R.drawable.selector_music_light_focus));
        if (click != null) row.setOnClickListener(click);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = (int) (8 * density);
        row.setLayoutParams(rowParams);
        return row;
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

    // ---------- 浏览：分类 + 歌单网格 ----------

    private void showBrowse() {
        mode = Mode.BROWSE;
        generation++;
        loading = false;
        cancelLoadingMore();
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
        binding.recycler.setAdapter(playlistAdapter);
        if (!vods.isEmpty()) {
            // 保留之前浏览内容：本地页签回来直接恢复网格，不空白。
            refreshPlaylistAdapter();
            setStatus("");
        } else if (!categories.isEmpty()) {
            // 分类已加载但歌单为空（之前加载被打断/失败）：重新加载当前分类。
            int index = 0;
            for (int i = 0; i < categories.size(); i++) {
                if (categories.get(i).getTypeId().equals(currentTid)) index = i;
            }
            selectCategory(index);
        } else if (hasAudioSite()) {
            loadHome();
        } else {
            setStatus(getString(R.string.music_t4_no_site));
        }
    }

    /** 按当前模式切换各区块显隐与返回键拦截。 */
    private void updateChrome() {
        if (binding == null) return;
        boolean browse = mode == Mode.BROWSE;
        boolean detail = mode == Mode.DETAIL;
        binding.searchRow.setVisibility(browse ? View.VISIBLE : View.GONE);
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

    private void loadHome() {
        // 每次加载同步最新选中源，防配置切换后 site 字段还是旧源导致加载不出来。
        ensureT4Site();
        Site current = MusicT4.currentSite();
        if (current != null && !current.isEmpty()) site = current;
        if (site == null || site.isEmpty()) {
            setRetryStatus(getString(R.string.music_t4_no_site));
            return;
        }
        Site target = site;
        int token = ++generation;
        cancelLoadingMore();
        loading = true;
        autoRetryCount = 0;
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        retryAction = this::loadHome;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        Task.execute(() -> {
            try {
                Result result = SiteApi.homeContent(target);
                App.post(() -> {
                    if (binding == null || token != generation || mode != Mode.BROWSE) return;
                    loading = false;
                    categories = result.getTypes() == null ? new ArrayList<>() : new ArrayList<>(result.getTypes());
                    sortCategories();
                    List<Vod> homeList = result.getList() == null ? new ArrayList<>() : result.getList();
                    // 空结果不缓存：homeLoaded 只在真有分类/内容时置位，切回来会重新加载。
                    homeLoaded = !categories.isEmpty() || !homeList.isEmpty();
                    buildCategories();
                    if (!categories.isEmpty()) {
                        // 初始自动加载：默认选第一个有内容的分类（歌单优先），空分类自动往后找。
                        selectCategory(0, false, true);
                    } else if (!homeList.isEmpty()) {
                        currentTid = "";
                        searchKeyword = "";
                        page = 1;
                        pageCount = 1;
                        updateCategoryStyles();
                        showVods(homeList, false);
                    } else if (autoRetryCount < 1) {
                        // 空结果也自动重试一次（源偶发返回空），不直接判死。
                        autoRetryCount++;
                        loadHomeRetry(token);
                    } else {
                        showVods(new ArrayList<>(), false);
                        setRetryStatus("源加载失败：暂无内容，可点右上角切换数据源");
                    }
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || token != generation || mode != Mode.BROWSE) return;
                    loading = false;
                    homeLoaded = false;
                    if (autoRetryCount < 1) {
                        autoRetryCount++;
                        loadHomeRetry(token);
                    } else {
                        setRetryStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                    }
                });
            }
        });
    }

    private void loadHomeRetry(int token) {
        // 自动重试一次（不重置 autoRetryCount）。
        Site target = site;
        if (target == null) return;
        loading = true;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        Task.execute(() -> {
            try {
                Result result = SiteApi.homeContent(target);
                App.post(() -> {
                    if (binding == null || token != generation || mode != Mode.BROWSE) return;
                    loading = false;
                    categories = result.getTypes() == null ? new ArrayList<>() : new ArrayList<>(result.getTypes());
                    sortCategories();
                    List<Vod> homeList = result.getList() == null ? new ArrayList<>() : result.getList();
                    homeLoaded = !categories.isEmpty() || !homeList.isEmpty();
                    buildCategories();
                    if (!categories.isEmpty()) {
                        selectCategory(0, false, true);
                    } else if (!homeList.isEmpty()) {
                        currentTid = "";
                        searchKeyword = "";
                        page = 1;
                        pageCount = 1;
                        updateCategoryStyles();
                        showVods(homeList, false);
                    } else {
                        showVods(new ArrayList<>(), false);
                        setRetryStatus("源加载失败：暂无内容，可点右上角切换数据源");
                    }
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || token != generation || mode != Mode.BROWSE) return;
                    loading = false;
                    homeLoaded = false;
                    setRetryStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                });
            }
        });
    }

    /** 页签固定顺序：歌单 / 榜单 / 歌手 / 新碟，其余分类保持源顺序排在后面。 */
    private void sortCategories() {
        categories.sort(java.util.Comparator.comparingInt(type -> {
            String name = type.getTypeName() == null ? "" : type.getTypeName();
            if (name.contains("歌单")) return 0;
            if (name.contains("榜单") || name.contains("排行")) return 1;
            if (name.contains("歌手")) return 2;
            if (name.contains("新碟") || name.contains("专辑")) return 3;
            return 4;
        }));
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
            Class type = categories.get(i);
            int index = i;
            com.google.android.material.button.MaterialButton button = chip(type.getTypeName());
            button.setOnClickListener(view -> selectCategory(index, true, false));
            categoryButtons.add(button);
            binding.categories.addView(button);
        }
        // 同一行接 收藏 / 最近 / 已下载（羊壳式单行页签，顺序固定）。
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
     * @param autoPlay         加载成功后是否直接播放（只有手动点分类为 true）
     * @param allowAutoAdvance 空/失败是否自动往后找分类（只有初始自动加载为 true；
     *                         手动点分类在初始加载窗口内介入时也由此清掉自动推进）
     */
    private void selectCategory(int index, boolean autoPlay, boolean allowAutoAdvance) {
        if (index < 0 || index >= categories.size()) return;
        cancelLoadingMore();
        // 从收藏/最近/已下载点分类也要回首页：先切浏览模式+网格，
        // 否则 loadCategory 回调因 mode 不是 BROWSE 被丢弃，首页空白，
        // 还得再点一次本地页签才能回来。
        if (mode != Mode.BROWSE) {
            mode = Mode.BROWSE;
            loading = false;
            updateChrome();
            binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
            binding.recycler.setAdapter(playlistAdapter);
        }
        autoRetryCount = 0;
        autoAdvanceCategory = allowAutoAdvance;
        autoPlayCategory = autoPlay;
        // 手动点分类发新播放意图 token；非自动播的切换作废旧意图，旧分类迟到回调不能再开播放页。
        categoryPlayToken = ++playIntentGeneration;
        // 点「点击重试」是手动重试本分类：成功照常按 autoPlay 处理，但不再自动跳下一分类。
        retryAction = () -> selectCategory(index, autoPlay, false);
        searchKeyword = "";
        currentTid = categories.get(index).getTypeId();
        page = 1;
        pageCount = 1;
        updateCategoryStyles();
        loadCategory(false);
    }

    private void updateCategoryStyles() {
        for (int i = 0; i < categoryButtons.size() && i < categories.size(); i++) {
            boolean selected = mode == Mode.BROWSE && TextUtils.isEmpty(searchKeyword)
                    && categories.get(i).getTypeId().equals(currentTid);
            styleChip(categoryButtons.get(i), selected);
        }
    }

    private void loadCategory(boolean more) {
        Site target = site;
        if (target == null) {
            if (more) cancelLoadingMore();
            return;
        }
        int token = more ? generation : ++generation;
        int moreToken = more ? beginLoadingMore() : 0;
        if (!more) {
            cancelLoadingMore();
            loading = true;
            setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        }
        String tid = currentTid;
        // 页码成功才推进：more 请求 page+1 但不预先改 page，失败/超时/取消下次重试同一页。
        int requestPage = more ? page + 1 : page;
        Task.execute(() -> {
            try {
                Result result = SiteApi.categoryContent(target.getKey(), tid, String.valueOf(requestPage), false, new HashMap<>());
                App.post(() -> {
                    // 迟到回调（已被取消/超时/新一轮取代）直接丢弃，不误清新一轮标志。
                    if (more && moreToken != loadingMoreGeneration) return;
                    if (binding == null || token != generation || mode != Mode.BROWSE) {
                        if (more) finishLoadingMore(moreToken);
                        return;
                    }
                    if (more) finishLoadingMore(moreToken);
                    loading = false;
                    List<Vod> list = result.getList() == null ? new ArrayList<>() : result.getList();
                    if (more) {
                        if (list.isEmpty()) {
                            // 空页视为到末尾：不推进页码，末行向下可进迷你条，不反复重试空页。
                            pageCount = page;
                            return;
                        }
                        page = requestPage;
                        pageCount = Math.max(page, result.getPageCount());
                        autoAdvanceCategory = false;
                        showVods(list, true);
                        return;
                    }
                    pageCount = Math.max(page, result.getPageCount());
                    if (list.isEmpty()) {
                        handleEmptyCategory();
                        return;
                    }
                    autoAdvanceCategory = false;
                    showVods(list, false);
                    if (autoPlayCategory) {
                        autoPlayCategory = false;
                        // 分类列表照常显示；只有仍在音乐页且播放意图未被作废才继续汇总进播放页。
                        if (resumed && categoryPlayToken == playIntentGeneration) {
                            playCategoryTracks(new ArrayList<>(list), token, categoryPlayToken);
                        }
                    }
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (more && moreToken != loadingMoreGeneration) return;
                    if (binding == null || token != generation || mode != Mode.BROWSE) {
                        if (more) finishLoadingMore(moreToken);
                        return;
                    }
                    if (more) finishLoadingMore(moreToken);
                    loading = false;
                    // more 失败 page 未推进，下次向下/滚动重试同一页，不跳页。
                    if (more) Notify.show(getString(R.string.music_t4_load_failed, messageOf(e)));
                    else if (autoRetryCount < 1) {
                        autoRetryCount++;
                        loadCategory(false);
                    } else if (!advanceCategory()) {
                        autoPlayCategory = false;
                        setRetryStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                    }
                });
            }
        });
    }

    /**
     * 分类空结果：先自动重试一次本分类；只有初始自动加载才再自动切下一个分类，
     * 手动点/程序恢复的分类停在本分类显示空状态可点击重试，不自动跳、不自动播下一分类。
     * 不缓存空。
     */
    private void handleEmptyCategory() {
        if (autoRetryCount < 1) {
            autoRetryCount++;
            loadCategory(false);
            return;
        }
        boolean wasAutoAdvance = autoAdvanceCategory;
        if (advanceCategory()) return;
        autoPlayCategory = false;
        vods.clear();
        playlistAdapter.setItems(new ArrayList<>());
        setRetryStatus(wasAutoAdvance
                ? "源加载失败：各分类暂无内容，可点右上角切换数据源"
                : "该分类暂无内容，可点右上角切换数据源");
    }

    private boolean advanceCategory() {
        if (!autoAdvanceCategory) return false;
        int current = -1;
        for (int i = 0; i < categories.size(); i++) {
            if (categories.get(i).getTypeId().equals(currentTid)) current = i;
        }
        if (current >= 0 && current + 1 < categories.size()) {
            // 自动往后找只发生在初始自动加载，永不自动播放找到的分类。
            selectCategory(current + 1, false, true);
            return true;
        }
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        return false;
    }

    private void startSearch() {
        if (!hasAudioSite()) {
            Notify.show(R.string.music_t4_no_site);
            return;
        }
        String keyword = binding.searchInput.getText().toString().trim();
        if (TextUtils.isEmpty(keyword)) return;
        mode = Mode.BROWSE;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
        binding.recycler.setAdapter(playlistAdapter);
        cancelLoadingMore();
        autoRetryCount = 0;
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        retryAction = this::startSearch;
        searchKeyword = keyword;
        currentTid = "";
        page = 1;
        pageCount = 1;
        updateCategoryStyles();
        loadSearch(false);
    }

    private void loadSearch(boolean more) {
        Site target = site;
        if (target == null) {
            if (more) cancelLoadingMore();
            return;
        }
        int token = more ? generation : ++generation;
        int moreToken = more ? beginLoadingMore() : 0;
        if (!more) {
            cancelLoadingMore();
            loading = true;
            setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        }
        String keyword = searchKeyword;
        // 页码成功才推进：more 请求 page+1 但不预先改 page，失败/超时/取消下次重试同一页。
        int requestPage = more ? page + 1 : page;
        Task.execute(() -> {
            try {
                Result result = SiteApi.searchContent(target, keyword, false, String.valueOf(requestPage));
                App.post(() -> {
                    // 迟到回调（已被取消/超时/新一轮取代）直接丢弃，不误清新一轮标志。
                    if (more && moreToken != loadingMoreGeneration) return;
                    if (binding == null || token != generation || mode != Mode.BROWSE) {
                        if (more) finishLoadingMore(moreToken);
                        return;
                    }
                    if (more) finishLoadingMore(moreToken);
                    loading = false;
                    List<Vod> list = result.getList() == null ? new ArrayList<>() : result.getList();
                    if (more) {
                        if (list.isEmpty()) {
                            // 空页视为到末尾：不推进页码，末行向下可进迷你条，不反复重试空页。
                            pageCount = page;
                            return;
                        }
                        page = requestPage;
                        pageCount = Math.max(page, result.getPageCount());
                        showVods(list, true);
                        return;
                    }
                    pageCount = Math.max(page, result.getPageCount());
                    if (list.isEmpty() && autoRetryCount < 1) {
                        autoRetryCount++;
                        loadSearch(false);
                        return;
                    }
                    showVods(list, false);
                    if (list.isEmpty()) setRetryStatus(getString(R.string.music_empty));
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (more && moreToken != loadingMoreGeneration) return;
                    if (binding == null || token != generation || mode != Mode.BROWSE) {
                        if (more) finishLoadingMore(moreToken);
                        return;
                    }
                    if (more) finishLoadingMore(moreToken);
                    loading = false;
                    // more 失败 page 未推进，下次向下/滚动重试同一页，不跳页。
                    if (more) Notify.show(getString(R.string.music_t4_search_failed, messageOf(e)));
                    else if (autoRetryCount < 1) {
                        autoRetryCount++;
                        loadSearch(false);
                    } else {
                        setRetryStatus(getString(R.string.music_t4_search_failed, messageOf(e)));
                    }
                });
            }
        });
    }

    private void loadMore() {
        if (loading || loadingMore) return;
        if (TextUtils.isEmpty(searchKeyword) && TextUtils.isEmpty(currentTid)) return;
        if (page >= pageCount) return;
        // 不预先 page++：请求 page+1，成功回调才把 page 推进到该页；
        // 失败/超时/取消 page 不动，下次重试同一页，不跳过一页。
        if (!TextUtils.isEmpty(searchKeyword)) loadSearch(true);
        else loadCategory(true);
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
        return true;
    }

    /**
     * 作废在途加载更多并清标志：onResume 返回、切分类/搜索/本地页签/切源、
     * 进播放页、销毁视图等路径统一走这里，迟到回调凭 token 失效被丢弃。
     */
    private void cancelLoadingMore() {
        loadingMoreGeneration++;
        loadingMore = false;
        cancelLoadingMoreTimeout();
    }

    private void cancelLoadingMoreTimeout() {
        if (loadingMoreTimeout != null) App.removeCallbacks(loadingMoreTimeout);
        loadingMoreTimeout = null;
    }

    private void showVods(List<Vod> list, boolean append) {
        if (!append) vods.clear();
        if (list != null) {
            for (Vod vod : list) if (vod != null && !TextUtils.isEmpty(vod.getId())) vods.add(vod);
        }
        refreshPlaylistAdapter();
        if (mode == Mode.BROWSE) setStatus(vods.isEmpty() ? getString(R.string.music_empty) : "");
        // 加载更多/换分类后焦点项被回收时按原位救回；焦点有效时不动，不抢焦。
        ensureVisibleFocus();
    }

    private void refreshPlaylistAdapter() {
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
    }

    // ---------- 详情：首页内二级视图 ----------

    /** 点歌单直接播放：拉详情取全部歌曲，进播放页播第一首，不再进二级选歌页。 */
    private void openDetail(MusicPlaylist item) {
        Vod target = null;
        for (Vod vod : vods) if (vod.getId().equals(item.id)) target = vod;
        if (target == null || site == null) return;
        // 手动点歌单介入：作废在途加载更多/分类自动推进，回来不卡标志、不自动跳分类。
        cancelLoadingMore();
        loading = false;
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        Site targetSite = site;
        int token = ++generation;
        int playToken = ++playIntentGeneration;
        String id = target.getId();
        Vod fallback = target;
        Task.execute(() -> {
            try {
                Result result = SiteApi.detailContent(targetSite.getKey(), id);
                App.post(() -> {
                    if (binding == null || token != generation) return;
                    // 已返回离开/进了播放页/点了别的：迟到结果丢弃，不叠开新播放页。
                    if (!resumed || playToken != playIntentGeneration) return;
                    Vod detail = result.getVod();
                    if (detail == null || TextUtils.isEmpty(detail.getName())) detail = fallback;
                    String cover = !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : fallback.getPic();
                    List<MusicTrack> list = buildTracks(targetSite, detail, cover);
                    if (list.isEmpty()) {
                        setStatus(getString(R.string.music_empty));
                        return;
                    }
                    setStatus("");
                    playAndOpen(list);
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || token != generation) return;
                    if (!resumed || playToken != playIntentGeneration) return;
                    setRetryStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                });
            }
        });
    }

    /**
     * 点分类直接播放：逐个拉该分类歌单详情，汇总全部歌曲为播放队列，
     * 进播放页播第一首。歌单过多时只汇总前 30 个，避免长时间等待。
     */
    private void playCategoryTracks(List<Vod> list, int token, int playToken) {
        Site targetSite = site;
        if (targetSite == null || list.isEmpty()) return;
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        Task.execute(() -> {
            List<MusicTrack> all = new ArrayList<>();
            int limit = Math.min(list.size(), 30);
            for (int i = 0; i < limit; i++) {
                Vod vod = list.get(i);
                if (vod == null || TextUtils.isEmpty(vod.getId())) continue;
                try {
                    Result result = SiteApi.detailContent(targetSite.getKey(), vod.getId());
                    Vod detail = result.getVod();
                    if (detail == null || TextUtils.isEmpty(detail.getName())) detail = vod;
                    String cover = !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : vod.getPic();
                    all.addAll(buildTracks(targetSite, detail, cover));
                } catch (Exception ignored) {
                    // 单个歌单拉取失败跳过，不挡整个分类播放。
                }
            }
            App.post(() -> {
                if (binding == null || token != generation || mode != Mode.BROWSE) return;
                // 加载期间已返回离开/进了播放页/点了别的分类：迟到汇总丢弃，不叠开新播放页。
                if (!resumed || playToken != playIntentGeneration) return;
                if (all.isEmpty()) {
                    setRetryStatus(getString(R.string.music_empty));
                    return;
                }
                setStatus("");
                playAndOpen(all);
            });
        });
    }

    /** 播第一首并打开播放页（MusicPlayer.play 本身只起服务不跳页）。 */
    private void playAndOpen(List<MusicTrack> list) {
        playAndOpen(list, 0);
    }

    /** 以 list 为队列从 position 首开始播并打开播放页（已下载点播定位到点击的那首）。 */
    private void playAndOpen(List<MusicTrack> list, int position) {
        if (list == null || list.isEmpty() || binding == null) return;
        if (position < 0 || position >= list.size()) return;
        // 进播放页前作废在途加载更多，返回时标志已清、页码未推进可重试同一页。
        cancelLoadingMore();
        tracks = list;
        MusicPlayer.play(list, position);
        startActivity(new Intent(requireContext(), MusicPlayerActivity.class));
    }

    /** 详情第一条线路的集数转歌曲列表（歌单直达播放与分类汇总共用）。 */
    private List<MusicTrack> buildTracks(Site targetSite, Vod detail, String coverUrl) {
        List<MusicTrack> list = new ArrayList<>();
        if (targetSite == null || detail == null) return list;
        List<Flag> detailFlags = detail.getFlags() == null ? new ArrayList<>() : detail.getFlags();
        if (detailFlags.isEmpty()) return list;
        Flag flag = detailFlags.get(0);
        List<Episode> episodes = flag.getEpisodes() == null ? new ArrayList<>() : flag.getEpisodes();
        for (int i = 0; i < episodes.size(); i++) {
            Episode episode = episodes.get(i);
            if (episode == null || TextUtils.isEmpty(episode.getUrl())) continue;
            MusicTrack track = new MusicTrack();
            track.source = "t4";
            track.t4SiteKey = targetSite.getKey();
            track.t4Flag = flag.getFlag();
            track.t4EpisodeUrl = episode.getUrl();
            track.id = targetSite.getKey() + "|" + flag.getFlag() + "|" + episode.getUrl();
            track.name = TextUtils.isEmpty(episode.getName()) ? detail.getName() : episode.getName();
            track.singer = !TextUtils.isEmpty(detail.getActor())
                    ? detail.getActor() : MusicT4.displayName(targetSite);
            track.album = detail.getName();
            track.cover = !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : coverUrl;
            track.playlistCover = coverUrl;
            fillFlagOptions(track, detailFlags, i, episode.getName());
            list.add(track);
        }
        return list;
    }

    /** 把详情全部线路（音质）挂到歌曲上：各线路按集名优先、序号兜底找同一首，播放页可切换。 */
    private void fillFlagOptions(MusicTrack track, List<Flag> allFlags, int index, String episodeName) {
        if (allFlags == null) return;
        for (Flag f : allFlags) {
            if (f == null) continue;
            List<Episode> eps = f.getEpisodes() == null ? new ArrayList<>() : f.getEpisodes();
            Episode match = null;
            if (!TextUtils.isEmpty(episodeName)) {
                for (Episode e : eps) if (e != null && episodeName.equals(e.getName())) { match = e; break; }
            }
            if (match == null && index >= 0 && index < eps.size()) match = eps.get(index);
            if (match == null || TextUtils.isEmpty(match.getUrl())) continue;
            track.t4FlagNames.add(TextUtils.isEmpty(f.getShow()) ? f.getFlag() : f.getShow());
            track.t4FlagKeys.add(f.getFlag() == null ? "" : f.getFlag());
            track.t4FlagUrls.add(match.getUrl());
        }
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
        if (index < 0 || index >= flags.size() || site == null || detailVod == null) return;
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
            track.singer = !TextUtils.isEmpty(detailVod.getActor())
                    ? detailVod.getActor() : MusicT4.displayName(site);
            track.album = detailVod.getName();
            track.cover = !TextUtils.isEmpty(detailVod.getPic()) ? detailVod.getPic() : detailCoverUrl;
            track.playlistCover = detailCoverUrl;
            fillFlagOptions(track, flags, i, episode.getName());
            tracks.add(track);
        }
        trackAdapter.setItems(tracks);
        ensureVisibleFocus();
        binding.detailSubtitle.setText(getString(R.string.music_track_count, tracks.size()));
        setStatus(tracks.isEmpty() ? getString(R.string.music_empty) : "");
    }


    // ---------- TV 遥控焦点图（MusicActivity.dispatchKeyEvent 转发，只处理按下） ----------
    //
    // 行结构（自上而下）：
    //   页签行   分类页签（歌单/榜单/歌手/新碟…）+ 收藏/最近/已下载，同一横行
    //   源搜索行 源药丸 + 搜索框 + 搜索按钮（本地页签只剩源药丸）
    //   中间行   详情头（返回/播放全部）→ 线路页签 → 多选栏（全选/删除/取消）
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
    // 菜单：任意位置（页签/源/搜索/中间行/网格/空状态）跳迷你条播放键并存原位置，
    //   迷你条内再按菜单回原位置；迷你条隐藏时不拦截。
    // 返回：迷你条内回列表原位置；搜索结果态退搜索回浏览；搜索框有未提交文字先清空；
    //   其余不拦截，逐级走 backCallback（多选取消→本地/详情回浏览→浏览根部退出）。
    // 源下拉框/删除确认框是独立窗口，按键不进本方法，返回关框由其自身处理。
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
                if (mode == Mode.BROWSE && !TextUtils.isEmpty(searchKeyword)) {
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

    /** 退出搜索结果态：清关键词回浏览网格，焦点回搜索框。 */
    private void exitSearch() {
        cancelLoadingMore();
        autoAdvanceCategory = false;
        autoPlayCategory = false;
        searchKeyword = "";
        binding.searchInput.setText("");
        updateCategoryStyles();
        if (!categories.isEmpty()) {
            int index = 0;
            for (int i = 0; i < categories.size(); i++) {
                if (categories.get(i).getTypeId().equals(currentTid)) index = i;
            }
            selectCategory(index);
        } else if (hasAudioSite()) {
            loadHome();
        }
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
        if (binding.source.isShown()) row.add(binding.source);
        if (binding.searchRow.isShown()) {
            row.add(binding.searchInput);
            row.add(binding.searchGo);
        }
        return row;
    }

    /** 网格上方的可选行，按布局顺序：详情头、线路页签、多选栏、清空最近、重试文案。 */
    private List<List<View>> middleRows() {
        List<List<View>> rows = new ArrayList<>();
        if (binding == null) return rows;
        if (binding.detailHeader.isShown()) {
            List<View> row = new ArrayList<>();
            row.add(binding.detailBack);
            row.add(binding.playAll);
            rows.add(row);
        }
        List<View> flagRow = new ArrayList<>();
        for (View view : flagButtons) if (view.isShown()) flagRow.add(view);
        if (!flagRow.isEmpty()) rows.add(flagRow);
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
            } else {
                focusNearest(sourceRowViews(), focus);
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
                else focusNearest(sourceRow, focus);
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
                else focusNearest(sourceRowViews(), focus);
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

    /** 下一帧把焦点救回网格原位（无原位落首项），网格为空落对应页签/源药丸。 */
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
        return mode == Mode.BROWSE && (page < pageCount || loadingMore);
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
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(selected ? 0xFF0A84FF : 0x00000000));
        button.setTextColor(selected ? 0xFFFFFFFF : 0xFF3F4652);
        button.setStrokeColor(android.content.res.ColorStateList.valueOf(0x00000000));
        button.setStrokeWidth(0);
    }

    /** 初始焦点：本地模式落对应页签；浏览落当前分类页签，其次第一个分类/本地页签，再次源药丸。 */
    private void requestInitialFocus() {
        if (binding == null) return;
        com.google.android.material.button.MaterialButton local = tabButton(mode);
        if (local != null && local.isShown()) {
            local.requestFocus();
            return;
        }
        for (int i = 0; i < categoryButtons.size() && i < categories.size(); i++) {
            if (categories.get(i).getTypeId().equals(currentTid) && categoryButtons.get(i).isShown()) {
                categoryButtons.get(i).requestFocus();
                return;
            }
        }
        if (!categoryButtons.isEmpty() && categoryButtons.get(0).isShown()) categoryButtons.get(0).requestFocus();
        else if (!tabButtons.isEmpty() && tabButtons.get(0).isShown()) tabButtons.get(0).requestFocus();
        else binding.source.requestFocus();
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
        return tab != null ? tab : binding == null ? null : binding.source;
    }

    /** post 到下一帧再落焦，等显隐/adapter 变更完成；目标不可见则退到页签/源药丸。 */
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
