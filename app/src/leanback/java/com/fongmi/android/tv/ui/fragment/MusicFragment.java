package com.fongmi.android.tv.ui.fragment;

import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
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
    private boolean homeLoaded;
    private int page = 1;
    private int pageCount = 1;
    private String currentTid = "";
    private String searchKeyword = "";
    private int generation;
    // 空/失败自动重试与默认分类回退（不缓存空结果，避免切回来永远空白）。
    private int autoRetryCount;
    private boolean autoAdvanceCategory;
    private Runnable retryAction;
    // 用户点分类页签时置位：分类歌曲加载完直接进播放页播第一首，队列为该分类全部歌曲。
    private boolean autoPlayCategory;
    // 跳迷你条前的焦点（菜单键/顶行上/网格末行下进入时保存，返回/菜单/上键恢复原位置）。
    private View focusBeforeMini;
    private int focusBeforeMiniPosition = RecyclerView.NO_POSITION;
    private Mode focusBeforeMiniMode;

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
                    restoreFocus(firstGridItemOrTab(Mode.DOWNLOADED));
                } else {
                    showBrowse();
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
        binding.detailBack.setOnClickListener(view -> showBrowse());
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
            // A4：多选栏隐藏后焦点救回已下载列表首项（空则页签）。
            restoreFocus(firstGridItemOrTab(Mode.DOWNLOADED));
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
        if (binding == null) return;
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
        // 离开音乐页（切页签/进播放页）不拦截返回键，回来 onResume 再恢复。
        if (backCallback != null) backCallback.setEnabled(false);
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        generation++;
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
        loadingMore = false;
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
        retryAction = null;
        mode = Mode.FAVORITES;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicFavorites.all();
        trackAdapter.setItems(list);
        setStatus(list.isEmpty() ? getString(R.string.music_favorites_empty) : "");
    }

    private void showRecent() {
        generation++;
        retryAction = null;
        mode = Mode.RECENT;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicRecent.all();
        trackAdapter.setItems(list);
        binding.clearRecent.setVisibility(list.isEmpty() ? View.GONE : View.VISIBLE);
        setStatus(list.isEmpty() ? getString(R.string.music_recent_empty) : "");
    }

    /** 已下载页：本地文件列表，点击跳播放页离线播放（队列为已下载列表），长按多选批量删除。 */
    private void showDownloaded() {
        generation++;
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
                        restoreFocus(firstGridItemOrTab(Mode.DOWNLOADED));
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
        loadingMore = false;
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
        loading = true;
        autoRetryCount = 0;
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
                        // 默认选第一个有内容的分类（歌单优先），空分类自动往后找。
                        autoAdvanceCategory = true;
                        selectCategory(0);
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
                        autoAdvanceCategory = true;
                        selectCategory(0);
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
            button.setOnClickListener(view -> selectCategory(index, true));
            categoryButtons.add(button);
            binding.categories.addView(button);
        }
        // 同一行接 收藏 / 最近 / 已下载（羊壳式单行页签，顺序固定）。
        buildTabs();
        updateCategoryStyles();
        // 重建页签会带走旧焦点：无焦点时落到第一个分类页签。
        if (binding != null) binding.getRoot().post(() -> {
            if (binding == null) return;
            View focus = binding.getRoot().findFocus();
            // A4：旧页签被 removeAllViews 带走时 findFocus 可能指向已脱离/隐藏控件。
            if (focus == null || !focus.isShown() || !focus.isAttachedToWindow()) requestInitialFocus();
        });
    }

    private void selectCategory(int index) {
        selectCategory(index, false);
    }

    private void selectCategory(int index, boolean autoPlay) {
        if (index < 0 || index >= categories.size()) return;
        // 从收藏/最近/已下载点分类也要回首页：先切浏览模式+网格，
        // 否则 loadCategory 回调因 mode 不是 BROWSE 被丢弃，首页空白，
        // 还得再点一次本地页签才能回来。
        if (mode != Mode.BROWSE) {
            mode = Mode.BROWSE;
            loading = false;
            loadingMore = false;
            updateChrome();
            binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
            binding.recycler.setAdapter(playlistAdapter);
        }
        autoRetryCount = 0;
        autoPlayCategory = autoPlay;
        retryAction = () -> selectCategory(index, autoPlay);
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
        if (target == null) return;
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
                Result result = SiteApi.categoryContent(target.getKey(), tid, requestPage, false, new HashMap<>());
                App.post(() -> {
                    if (binding == null || token != generation || mode != Mode.BROWSE) return;
                    loading = false;
                    loadingMore = false;
                    pageCount = Math.max(page, result.getPageCount());
                    List<Vod> list = result.getList() == null ? new ArrayList<>() : result.getList();
                    if (!more && list.isEmpty()) {
                        handleEmptyCategory();
                        return;
                    }
                    autoAdvanceCategory = false;
                    showVods(list, more);
                    if (!more && autoPlayCategory) {
                        autoPlayCategory = false;
                        playCategoryTracks(new ArrayList<>(list), token);
                    }
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || token != generation) return;
                    loading = false;
                    loadingMore = false;
                    if (more) Notify.show(getString(R.string.music_t4_load_failed, messageOf(e)));
                    else if (autoRetryCount < 1) {
                        autoRetryCount++;
                        loadCategory(false);
                    } else if (!advanceCategory()) {
                        setRetryStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                    }
                });
            }
        });
    }

    /** 分类空结果：先自动重试一次，再自动切下一个分类，都不行给点击重试。不缓存空。 */
    private void handleEmptyCategory() {
        if (autoRetryCount < 1) {
            autoRetryCount++;
            loadCategory(false);
            return;
        }
        if (advanceCategory()) return;
        vods.clear();
        playlistAdapter.setItems(new ArrayList<>());
        setRetryStatus("源加载失败：各分类暂无内容，可点右上角切换数据源");
    }

    private boolean advanceCategory() {
        if (!autoAdvanceCategory) return false;
        int current = -1;
        for (int i = 0; i < categories.size(); i++) {
            if (categories.get(i).getTypeId().equals(currentTid)) current = i;
        }
        if (current >= 0 && current + 1 < categories.size()) {
            selectCategory(current + 1, autoPlayCategory);
            return true;
        }
        autoAdvanceCategory = false;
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
        autoRetryCount = 0;
        autoAdvanceCategory = false;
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
        if (target == null) return;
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
                Result result = SiteApi.searchContent(target, keyword, false, requestPage);
                App.post(() -> {
                    if (binding == null || token != generation || mode != Mode.BROWSE) return;
                    loading = false;
                    loadingMore = false;
                    pageCount = Math.max(page, result.getPageCount());
                    List<Vod> list = result.getList() == null ? new ArrayList<>() : result.getList();
                    if (!more && list.isEmpty() && autoRetryCount < 1) {
                        autoRetryCount++;
                        loadSearch(false);
                        return;
                    }
                    showVods(list, more);
                    if (!more && list.isEmpty()) setRetryStatus(getString(R.string.music_empty));
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || token != generation) return;
                    loading = false;
                    loadingMore = false;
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
        page++;
        if (!TextUtils.isEmpty(searchKeyword)) loadSearch(true);
        else if (!TextUtils.isEmpty(currentTid)) loadCategory(true);
    }

    private void showVods(List<Vod> list, boolean append) {
        if (!append) vods.clear();
        if (list != null) {
            for (Vod vod : list) if (vod != null && !TextUtils.isEmpty(vod.getId())) vods.add(vod);
        }
        refreshPlaylistAdapter();
        if (mode == Mode.BROWSE) setStatus(vods.isEmpty() ? getString(R.string.music_empty) : "");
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
        setStatus(""); // 加载中不显示「正在加载…」文字，无提示（失败/空结果仍显示）
        Site targetSite = site;
        int token = ++generation;
        String id = target.getId();
        Vod fallback = target;
        Task.execute(() -> {
            try {
                Result result = SiteApi.detailContent(targetSite.getKey(), id);
                App.post(() -> {
                    if (binding == null || token != generation) return;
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
                    setRetryStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                });
            }
        });
    }

    /**
     * 点分类直接播放：逐个拉该分类歌单详情，汇总全部歌曲为播放队列，
     * 进播放页播第一首。歌单过多时只汇总前 30 个，避免长时间等待。
     */
    private void playCategoryTracks(List<Vod> list, int token) {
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
        binding.detailSubtitle.setText(getString(R.string.music_track_count, tracks.size()));
        setStatus(tracks.isEmpty() ? getString(R.string.music_empty) : "");
    }


    // ---------- 迷你条焦点捷径（遥控够不着播放键的修复） ----------

    /**
     * 列表页按键拦截（MusicActivity.dispatchKeyEvent 转发，只处理按下）：
     * - 菜单键：焦点直达迷你条播放键；已在迷你条时再按菜单回列表原位置；
     * - 顶行（页签/源药丸/搜索行）向上无处可去时直达迷你条播放键，向下照常进网格；
     * - 网格最后一行向下到迷你条（还有下一页时不拦截，照常滚动加载）；
     * - 迷你条内向上/返回回列表原位置，左右在整条/播放/下一首间移焦（见 MusicMiniBar 焦点链）。
     * 没歌迷你条隐藏时不拦截。返回 true 表示已消费。
     */
    public boolean handleMiniBarKey(KeyEvent event) {
        if (binding == null || miniBar == null || event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (!miniBar.isBarVisible()) return false;
        View focus = binding.getRoot().findFocus();
        boolean inMini = miniBar.containsFocus(focus);
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_MENU -> {
                if (inMini) restoreFocusBeforeMini();
                else jumpToMiniBar(focus);
                return true;
            }
            case KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                // 只在迷你条且有原位置可回时拦截返回，其余走逐级返回。
                if (inMini && focusBeforeMiniMode == mode
                        && (focusBeforeMini != null || focusBeforeMiniPosition != RecyclerView.NO_POSITION)) {
                    restoreFocusBeforeMini();
                    return true;
                }
                return false;
            }
            case KeyEvent.KEYCODE_DPAD_UP -> {
                if (inMini) {
                    restoreFocusBeforeMini();
                    return true;
                }
                if (isTopRowFocus(focus)) {
                    jumpToMiniBar(focus);
                    return true;
                }
                return false;
            }
            case KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (!inMini && isGridLastRowFocus(focus) && !hasMorePages()) {
                    jumpToMiniBar(focus);
                    return true;
                }
                return false;
            }
            default -> {
                return false;
            }
        }
    }

    /** 保存当前焦点后直达迷你条播放键（蓝圈焦点环在播放键上）。 */
    private void jumpToMiniBar(View focus) {
        focusBeforeMini = focus;
        focusBeforeMiniMode = mode;
        focusBeforeMiniPosition = RecyclerView.NO_POSITION;
        // getChildAdapterPosition 只接受 recycler 的直接子项，非网格焦点先判父级防抛异常。
        if (focus != null && focus.getParent() == binding.recycler) {
            focusBeforeMiniPosition = binding.recycler.getChildAdapterPosition(focus);
        }
        miniBar.playView().requestFocus();
    }

    /** 回跳迷你条前的位置：原控件还在用原控件，网格项被回收则按位置找回，都不行落首项/页签。 */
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
            RecyclerView.ViewHolder holder = binding.recycler.findViewHolderForAdapterPosition(position);
            if (holder != null && holder.itemView.isShown()) {
                holder.itemView.requestFocus();
                return;
            }
            // 原位置已滚出屏幕：滚回去再落焦。
            binding.recycler.scrollToPosition(position);
            binding.recycler.post(() -> {
                if (binding == null) return;
                RecyclerView.ViewHolder target = binding.recycler.findViewHolderForAdapterPosition(position);
                if (target != null && target.itemView.isShown()) target.itemView.requestFocus();
                else ensureVisibleFocusNow();
            });
            return;
        }
        restoreFocus(firstGridItemOrTab(mode));
    }

    /** 焦点是否在顶部行：分类/本地页签、源药丸、搜索框/搜索按钮、详情头按钮。 */
    private boolean isTopRowFocus(View focus) {
        if (focus == null) return false;
        if (focus == binding.source || focus == binding.searchInput || focus == binding.searchGo
                || focus == binding.detailBack || focus == binding.playAll
                || focus == binding.clearRecent) return true;
        return categoryButtons.contains(focus) || tabButtons.contains(focus) || flagButtons.contains(focus);
    }

    /** 焦点是否在网格最后一行。 */
    private boolean isGridLastRowFocus(View focus) {
        if (focus == null || binding.recycler.getAdapter() == null) return false;
        if (focus.getParent() != binding.recycler) return false;
        int position = binding.recycler.getChildAdapterPosition(focus);
        if (position == RecyclerView.NO_POSITION) return false;
        int count = binding.recycler.getAdapter().getItemCount();
        if (count <= 0) return false;
        RecyclerView.LayoutManager manager = binding.recycler.getLayoutManager();
        int span = manager instanceof GridLayoutManager grid ? grid.getSpanCount() : 1;
        return position / span >= (count - 1) / span;
    }

    /** 浏览网格还有下一页时末行向下先滚动加载，不跳迷你条（菜单键仍可直达）。 */
    private boolean hasMorePages() {
        return mode == Mode.BROWSE && page < pageCount;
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

    /** 初始焦点：第一个分类页签，其次本地页签，再次右上源药丸。 */
    private void requestInitialFocus() {
        if (binding == null) return;
        if (!categoryButtons.isEmpty()) categoryButtons.get(0).requestFocus();
        else if (!tabButtons.isEmpty()) tabButtons.get(0).requestFocus();
        else binding.source.requestFocus();
    }

    private void setStatus(String text) {
        if (binding == null) return;
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
        // A4：普通空状态文案不可聚焦/不可点，空收藏按 OK 无旧动作；
        // 可重试文案由 setRetryStatus 再打开聚焦。
        binding.status.setFocusable(false);
        binding.status.setClickable(false);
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
