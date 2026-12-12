package com.fongmi.android.tv.ui.fragment;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 羊壳式音乐首页：右上药丸默认显示当前 T4 源，点开数据源弹窗在首页内切换，
 * 切换后分类页签 + 歌单网格直接刷新，不跳下一层界面。
 * 歌单点开是首页内二级视图（歌曲列表，返回回网格）；收藏/最近/已下载为本地页签，
 * 已下载点播本地文件、长按多选批量删除。只保留 T4 源（洛雪界面已去掉）。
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

    private boolean loading;
    private boolean loadingMore;
    private boolean homeLoaded;
    private int page = 1;
    private int pageCount = 1;
    private String currentTid = "";
    private String searchKeyword = "";
    private int generation;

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
                MusicPlayer.play(list, position);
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
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        // 详情/本地页签时返回键先回浏览网格，不退出音乐页。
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
        if (hasAudioSite()) loadHome();
        else setStatus(getString(R.string.music_t4_no_site));
    }

    @Override
    protected void initEvent() {
        binding.source.setOnClickListener(view -> showSourceManager());
        binding.searchGo.setOnClickListener(view -> startSearch());
        binding.searchInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startSearch();
                return true;
            }
            return false;
        });
        binding.detailBack.setOnClickListener(view -> showBrowse());
        binding.playAll.setOnClickListener(view -> {
            if (!tracks.isEmpty()) MusicPlayer.play(tracks, 0);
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
        if (siteChanged || (!homeLoaded && hasAudioSite())) {
            site = current;
            if (mode == Mode.BROWSE || mode == Mode.DETAIL) {
                mode = Mode.BROWSE;
                updateChrome();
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

    /** 数据源弹窗：只列 T4 音频站（配置里 key 以 Music 开头的全列），点选在首页内切换并刷新。 */
    private void showSourceManager() {
        List<Site> t4Sites = MusicT4.audioSites();
        float density = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(requireContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF14151B);
        root.setPadding((int) (20 * density), (int) (18 * density), (int) (20 * density), (int) (20 * density));

        LinearLayout header = new LinearLayout(requireContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.TextView title = new android.widget.TextView(requireContext());
        title.setText("选择数据源");
        title.setTextColor(0xFFF2F3F7);
        title.setTextSize(22);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        android.widget.TextView count = new android.widget.TextView(requireContext());
        count.setText(t4Sites.size() + " 个可选项");
        count.setTextColor(0xFF8B93A7);
        count.setTextSize(15);
        header.addView(title);
        header.addView(count);
        root.addView(header);

        com.google.android.material.bottomsheet.BottomSheetDialog dialog =
                new com.google.android.material.bottomsheet.BottomSheetDialog(requireContext());

        if (t4Sites.isEmpty()) {
            android.widget.TextView empty = new android.widget.TextView(requireContext());
            empty.setText(R.string.music_t4_no_site);
            empty.setTextColor(0xFF8B93A7);
            empty.setTextSize(15);
            empty.setPadding(0, (int) (20 * density), 0, (int) (8 * density));
            root.addView(empty);
        }
        for (Site item : t4Sites) {
            boolean selected = item.getKey().equals(MusicT4.siteKey());
            root.addView(sourceRow(MusicT4.displayName(item), "网络源", selected, density, view -> {
                dialog.dismiss();
                switchSite(item);
            }));
        }

        android.widget.ScrollView scroll = new android.widget.ScrollView(requireContext());
        scroll.addView(root);
        dialog.setContentView(scroll);
        dialog.show();
    }

    /** 首页内切换源：药丸更新，分类+网格直接刷新，不跳下一层。 */
    private void switchSite(Site item) {
        if (item == null) return;
        boolean same = site != null && item.getKey().equals(site.getKey());
        MusicT4.setT4Site(item);
        site = item;
        refreshSource();
        mode = Mode.BROWSE;
        searchKeyword = "";
        if (binding != null) binding.searchInput.setText("");
        updateChrome();
        if (!same || !homeLoaded) loadHome();
    }

    private LinearLayout sourceRow(String name, String sub, boolean selected, float density,
                                   View.OnClickListener click) {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding((int) (16 * density), (int) (16 * density), (int) (16 * density), (int) (16 * density));
        if (selected) {
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xFF1D2B4F);
            bg.setCornerRadius(16 * density);
            row.setBackground(bg);
        }
        android.widget.TextView radio = new android.widget.TextView(requireContext());
        radio.setText(selected ? "✓" : "");
        radio.setTextColor(0xFFFFFFFF);
        radio.setTextSize(16);
        radio.setGravity(android.view.Gravity.CENTER);
        android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable();
        circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        if (selected) circle.setColor(0xFF4D7CFF);
        else circle.setStroke((int) (2 * density), 0xFF4A4E5E);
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
        nameView.setTextColor(selected ? 0xFF9DB8FF : 0xFFF2F3F7);
        nameView.setTextSize(20);
        if (selected) nameView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        android.widget.TextView subView = new android.widget.TextView(requireContext());
        subView.setText(sub);
        subView.setTextColor(0xFF8B93A7);
        subView.setTextSize(14);
        texts.addView(nameView);
        texts.addView(subView);
        row.addView(texts);

        if (click != null) row.setOnClickListener(click);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = (int) (6 * density);
        row.setLayoutParams(rowParams);
        return row;
    }

    // ---------- 本地页签：收藏 / 最近 / 已下载 ----------

    private void buildTabs() {
        binding.tabs.removeAllViews();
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
            binding.tabs.addView(button);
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
        mode = Mode.FAVORITES;
        updateChrome();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicFavorites.all();
        trackAdapter.setItems(list);
        setStatus(list.isEmpty() ? getString(R.string.music_favorites_empty) : "");
    }

    private void showRecent() {
        mode = Mode.RECENT;
        updateChrome();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicRecent.all();
        trackAdapter.setItems(list);
        binding.clearRecent.setVisibility(list.isEmpty() ? View.GONE : View.VISIBLE);
        setStatus(list.isEmpty() ? getString(R.string.music_recent_empty) : "");
    }

    /** 已下载页：本地文件列表，点播离线，长按多选批量删除。 */
    private void showDownloaded() {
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

    // ---------- 浏览：分类 + 歌单网格 ----------

    private void showBrowse() {
        mode = Mode.BROWSE;
        generation++;
        updateChrome();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        if (!homeLoaded && hasAudioSite()) loadHome();
        else setStatus(vods.isEmpty() && homeLoaded ? getString(R.string.music_empty) : "");
    }

    /** 按当前模式切换各区块显隐与返回键拦截。 */
    private void updateChrome() {
        if (binding == null) return;
        boolean browse = mode == Mode.BROWSE;
        boolean detail = mode == Mode.DETAIL;
        binding.searchRow.setVisibility(browse ? View.VISIBLE : View.GONE);
        binding.categoryScroll.setVisibility(browse ? View.VISIBLE : View.GONE);
        binding.detailHeader.setVisibility(detail ? View.VISIBLE : View.GONE);
        if (!detail) binding.flagScroll.setVisibility(View.GONE);
        if (mode != Mode.RECENT) binding.clearRecent.setVisibility(View.GONE);
        if (mode != Mode.DOWNLOADED) {
            binding.downloadBar.setVisibility(View.GONE);
            if (downloadAdapter != null && downloadAdapter.isSelecting()) downloadAdapter.setSelecting(false);
        }
        if (backCallback != null) backCallback.setEnabled(!browse);
        updateTabs();
    }

    private void loadHome() {
        if (site == null || site.isEmpty()) {
            setStatus(getString(R.string.music_t4_no_site));
            return;
        }
        Site target = site;
        int token = ++generation;
        loading = true;
        setStatus(getString(R.string.music_loading));
        Task.execute(() -> {
            try {
                Result result = SiteApi.homeContent(target);
                App.post(() -> {
                    if (binding == null || token != generation) return;
                    loading = false;
                    homeLoaded = true;
                    categories = result.getTypes() == null ? new ArrayList<>() : result.getTypes();
                    buildCategories();
                    List<Vod> homeList = result.getList() == null ? new ArrayList<>() : result.getList();
                    if (!homeList.isEmpty()) {
                        currentTid = "";
                        searchKeyword = "";
                        page = 1;
                        pageCount = 1;
                        updateCategoryStyles();
                        showVods(homeList, false);
                    } else if (!categories.isEmpty()) {
                        selectCategory(0);
                    } else {
                        showVods(new ArrayList<>(), false);
                    }
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || token != generation) return;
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
            boolean selected = TextUtils.isEmpty(searchKeyword)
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
            setStatus(getString(R.string.music_loading));
        }
        String tid = currentTid;
        String requestPage = String.valueOf(page);
        Task.execute(() -> {
            try {
                Result result = SiteApi.categoryContent(target.getKey(), tid, requestPage, false, new HashMap<>());
                App.post(() -> {
                    if (binding == null || token != generation) return;
                    loading = false;
                    loadingMore = false;
                    pageCount = Math.max(page, result.getPageCount());
                    showVods(result.getList(), more);
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || token != generation) return;
                    loading = false;
                    loadingMore = false;
                    if (more) Notify.show(getString(R.string.music_t4_load_failed, messageOf(e)));
                    else setStatus(getString(R.string.music_t4_load_failed, messageOf(e)));
                });
            }
        });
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
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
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
            setStatus(getString(R.string.music_loading));
        }
        String keyword = searchKeyword;
        String requestPage = String.valueOf(page);
        Task.execute(() -> {
            try {
                Result result = SiteApi.searchContent(target, keyword, false, requestPage);
                App.post(() -> {
                    if (binding == null || token != generation) return;
                    loading = false;
                    loadingMore = false;
                    pageCount = Math.max(page, result.getPageCount());
                    showVods(result.getList(), more);
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || token != generation) return;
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
        if (mode == Mode.BROWSE) setStatus(vods.isEmpty() ? getString(R.string.music_empty) : "");
    }

    // ---------- 详情：首页内二级视图 ----------

    private void openDetail(MusicPlaylist item) {
        Vod target = null;
        for (Vod vod : vods) if (vod.getId().equals(item.id)) target = vod;
        if (target == null || site == null) return;
        mode = Mode.DETAIL;
        updateChrome();
        binding.detailTitle.setText(target.getName());
        binding.detailSubtitle.setText(target.getRemarks());
        ImgUtil.load(target.getName(), target.getPic(), binding.detailCover);
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        trackAdapter.setItems(new ArrayList<>());
        setStatus(getString(R.string.music_loading));
        Site targetSite = site;
        int token = ++generation;
        String id = target.getId();
        Vod fallback = target;
        Task.execute(() -> {
            try {
                Result result = SiteApi.detailContent(targetSite.getKey(), id);
                App.post(() -> {
                    if (binding == null || token != generation || mode != Mode.DETAIL) return;
                    detailVod = result.getVod();
                    if (detailVod == null || TextUtils.isEmpty(detailVod.getName())) detailVod = fallback;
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
                    if (binding == null || token != generation || mode != Mode.DETAIL) return;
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
        if (index < 0 || index >= flags.size() || site == null || detailVod == null) return;
        for (int i = 0; i < flagButtons.size(); i++) styleChip(flagButtons.get(i), i == index);
        Flag flag = flags.get(index);
        tracks = new ArrayList<>();
        List<Episode> episodes = flag.getEpisodes() == null ? new ArrayList<>() : flag.getEpisodes();
        for (Episode episode : episodes) {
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
            track.cover = detailVod.getPic();
            tracks.add(track);
        }
        trackAdapter.setItems(tracks);
        binding.detailSubtitle.setText(getString(R.string.music_track_count, tracks.size()));
        setStatus(tracks.isEmpty() ? getString(R.string.music_empty) : "");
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
