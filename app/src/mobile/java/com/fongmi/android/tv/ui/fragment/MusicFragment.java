package com.fongmi.android.tv.ui.fragment;

import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.FragmentMusicBinding;
import com.fongmi.android.tv.music.MusicFavorites;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicRecent;
import com.fongmi.android.tv.music.MusicSource;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.music.MusicSourceManager;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.music.api.MusicApi;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicAlbum;
import com.fongmi.android.tv.music.bean.MusicArtist;
import com.fongmi.android.tv.music.bean.MusicChart;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.activity.MusicPlaylistActivity;
import com.fongmi.android.tv.ui.activity.MusicSearchActivity;
import com.fongmi.android.tv.ui.activity.MusicT4Activity;
import com.fongmi.android.tv.ui.adapter.MusicAlbumAdapter;
import com.fongmi.android.tv.ui.adapter.MusicArtistAdapter;
import com.fongmi.android.tv.ui.adapter.MusicChartAdapter;
import com.fongmi.android.tv.ui.adapter.MusicPlaylistAdapter;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** 羊壳式音乐首页：平台切换、搜索、音源、歌单/榜单/歌手/新碟/收藏/最近与迷你播放条。 */
public class MusicFragment extends BaseFragment {

    private enum Tab {PLAYLISTS, CHARTS, ARTISTS, ALBUMS, FAVORITES, RECENT}

    private interface ApiCall<T> {
        List<T> run(MusicApi api) throws Exception;
    }

    private interface ApiApply<T> {
        void apply(List<T> result, boolean current);
    }

    private final ActivityResultLauncher<String[]> fileLauncher = registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::onSourceFileSelected);

    private FragmentMusicBinding binding;
    private MusicPlaylistAdapter playlistAdapter;
    private MusicChartAdapter chartAdapter;
    private MusicArtistAdapter artistAdapter;
    private MusicAlbumAdapter albumAdapter;
    private MusicTrackAdapter trackAdapter;
    private MusicMiniBar miniBar;
    private final List<com.google.android.material.button.MaterialButton> tabButtons = new ArrayList<>();
    private List<MusicPlaylist> playlists;
    private List<MusicChart> charts;
    private List<MusicArtist> artists;
    private List<MusicAlbum> albums;
    private Tab currentTab = Tab.PLAYLISTS;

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
        chartAdapter = new MusicChartAdapter(this::openChart);
        artistAdapter = new MusicArtistAdapter(this::openArtist);
        albumAdapter = new MusicAlbumAdapter(this::openAlbum);
        trackAdapter = new MusicTrackAdapter((tracks, position) -> MusicPlayer.play(tracks, position));
        miniBar = new MusicMiniBar(binding.mini);
        buildPlatformChips();
        buildTabs();
        refreshSource();
        showTab(Tab.PLAYLISTS);
    }

    /** 羊壳式页签行（横向可滚动）：歌单 / 榜单 / 歌手 / 新碟 / 收藏 / 最近。 */
    private void buildTabs() {
        binding.tabs.removeAllViews();
        tabButtons.clear();
        int[] labels = {R.string.music_playlists, R.string.music_charts, R.string.music_artists,
                R.string.music_new_albums, R.string.music_favorites, R.string.music_recent};
        Tab[] tabs = Tab.values();
        float density = getResources().getDisplayMetrics().density;
        for (int i = 0; i < tabs.length; i++) {
            Tab tab = tabs[i];
            com.google.android.material.button.MaterialButton button = new com.google.android.material.button.MaterialButton(requireContext());
            button.setText(labels[i]);
            button.setAllCaps(false);
            button.setMinHeight(0);
            button.setMinWidth(0);
            button.setTextSize(16);
            button.setCornerRadius((int) (12 * density));
            button.setPadding((int) (22 * density), 0, (int) (22 * density), 0);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, (int) (46 * density));
            if (i > 0) params.setMarginStart((int) (12 * density));
            button.setLayoutParams(params);
            button.setOnClickListener(view -> showTab(tab));
            tabButtons.add(button);
            binding.tabs.addView(button);
        }
        updateTabs();
    }

    /** 平台切换条：网易云 / QQ音乐 / 酷我 / 酷狗 / 咪咕，切换后歌单榜单按新平台重载。 */
    private void buildPlatformChips() {
        binding.platforms.removeAllViews();
        String current = MusicPlatforms.currentId();
        int margin = (int) (10 * getResources().getDisplayMetrics().density);
        for (MusicPlatforms.Platform platform : MusicPlatforms.all()) {
            com.google.android.material.button.MaterialButton chip = new com.google.android.material.button.MaterialButton(requireContext());
            chip.setText(platform.name);
            chip.setAllCaps(false);
            chip.setMinHeight(0);
            chip.setTextSize(15);
            chip.setCornerRadius((int) (12 * getResources().getDisplayMetrics().density));
            boolean selected = platform.id.equals(current);
            chip.setBackgroundTintList(android.content.res.ColorStateList.valueOf(selected ? 0xFF3A3F52 : 0xFF16171D));
            chip.setTextColor(selected ? 0xFFF2F3F7 : 0xFF8B93A7);
            chip.setStrokeColor(android.content.res.ColorStateList.valueOf(0xFF2A2C36));
            chip.setStrokeWidth(selected ? 0 : 1);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (44 * getResources().getDisplayMetrics().density));
            params.setMarginEnd(margin);
            chip.setLayoutParams(params);
            chip.setOnClickListener(view -> {
                if (platform.id.equals(MusicPlatforms.currentId())) return;
                MusicPlatforms.setCurrentId(platform.id);
                // 平台相关页签缓存失效重载；收藏/最近是本地数据，不随平台变。
                playlists = null;
                charts = null;
                artists = null;
                albums = null;
                buildPlatformChips();
                showTab(currentTab);
            });
            binding.platforms.addView(chip);
        }
    }

    @Override
    protected void initEvent() {
        binding.source.setOnClickListener(view -> showSourceManager());
        binding.search.setOnClickListener(view -> {
            if (MusicT4.isT4Mode()) MusicT4Activity.start(requireContext());
            else startActivity(new Intent(requireContext(), MusicSearchActivity.class));
        });
        binding.clearRecent.setOnClickListener(view -> {
            MusicRecent.clear();
            if (currentTab == Tab.RECENT) showRecent();
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        if (binding == null) return;
        refreshSource();
        // 从播放页回来时收藏/最近可能已变化，本地数据直接重读。
        if (currentTab == Tab.FAVORITES) showFavorites();
        else if (currentTab == Tab.RECENT) showRecent();
    }

    @Override
    public void onDestroyView() {
        if (miniBar != null) miniBar.release();
        miniBar = null;
        binding = null;
        super.onDestroyView();
    }

    private void showTab(Tab tab) {
        currentTab = tab;
        updateTabs();
        if (tab != Tab.RECENT) binding.clearRecent.setVisibility(View.GONE);
        switch (tab) {
            case PLAYLISTS -> showPlaylists();
            case CHARTS -> showCharts();
            case ARTISTS -> showArtists();
            case ALBUMS -> showAlbums();
            case FAVORITES -> showFavorites();
            case RECENT -> showRecent();
        }
    }

    private void showPlaylists() {
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        if (playlists != null) {
            playlistAdapter.setItems(playlists);
            setStatus(playlists.isEmpty() ? getString(R.string.music_empty) : "");
            return;
        }
        loadPlatform(Tab.PLAYLISTS, "歌单加载失败：", MusicApi::playlists, (result, current) -> {
            playlists = result;
            if (!current) return;
            playlistAdapter.setItems(result);
            setStatus(result.isEmpty() ? getString(R.string.music_empty) : "");
        });
    }

    private void showCharts() {
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(chartAdapter);
        if (charts != null) {
            chartAdapter.setItems(charts);
            setStatus(charts.isEmpty() ? getString(R.string.music_empty) : "");
            return;
        }
        loadPlatform(Tab.CHARTS, "榜单加载失败：", MusicApi::charts, (result, current) -> {
            charts = result;
            if (!current) return;
            chartAdapter.setItems(result);
            setStatus(result.isEmpty() ? getString(R.string.music_empty) : "");
        });
    }

    private void showArtists() {
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(artistAdapter);
        if (artists != null) {
            artistAdapter.setItems(artists);
            setStatus(artists.isEmpty() ? getString(R.string.music_empty) : "");
            return;
        }
        loadPlatform(Tab.ARTISTS, "歌手加载失败：", MusicApi::artists, (result, current) -> {
            artists = result;
            if (!current) return;
            artistAdapter.setItems(result);
            setStatus(result.isEmpty() ? getString(R.string.music_empty) : "");
        });
    }

    private void showAlbums() {
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(albumAdapter);
        if (albums != null) {
            albumAdapter.setItems(albums);
            setStatus(albums.isEmpty() ? getString(R.string.music_empty) : "");
            return;
        }
        loadPlatform(Tab.ALBUMS, "新碟加载失败：", MusicApi::newAlbums, (result, current) -> {
            albums = result;
            if (!current) return;
            albumAdapter.setItems(result);
            setStatus(result.isEmpty() ? getString(R.string.music_empty) : "");
        });
    }

    private void showFavorites() {
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicFavorites.all();
        trackAdapter.setItems(list);
        setStatus(list.isEmpty() ? getString(R.string.music_favorites_empty) : "");
    }

    private void showRecent() {
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(trackAdapter);
        List<MusicTrack> list = MusicRecent.all();
        trackAdapter.setItems(list);
        binding.clearRecent.setVisibility(list.isEmpty() ? View.GONE : View.VISIBLE);
        setStatus(list.isEmpty() ? getString(R.string.music_recent_empty) : "");
    }

    /** 平台数据异步加载：结果回来时平台已切换则丢弃；页签已切换则只存缓存不刷界面。 */
    private <T> void loadPlatform(Tab tab, String failLabel, ApiCall<T> call, ApiApply<T> apply) {
        setStatus(getString(R.string.music_loading));
        String platformId = MusicPlatforms.currentId();
        Task.execute(() -> {
            try {
                List<T> result = call.run(MusicPlatforms.api(platformId));
                App.post(() -> {
                    if (binding == null || !platformId.equals(MusicPlatforms.currentId())) return;
                    apply.apply(result, currentTab == tab);
                });
            } catch (Exception e) {
                App.post(() -> {
                    if (binding == null || !platformId.equals(MusicPlatforms.currentId())) return;
                    if (currentTab == tab) setStatus(failLabel + e.getMessage());
                });
            }
        });
    }

    private void updateTabs() {
        Tab[] tabs = Tab.values();
        for (int i = 0; i < tabButtons.size() && i < tabs.length; i++) {
            styleTab(tabButtons.get(i), tabs[i] == currentTab);
        }
    }

    private void styleTab(com.google.android.material.button.MaterialButton tab, boolean selected) {
        tab.setBackgroundTintList(android.content.res.ColorStateList.valueOf(selected ? 0xFF3A3F52 : 0xFF16171D));
        tab.setTextColor(selected ? 0xFFF2F3F7 : 0xFF8B93A7);
        tab.setStrokeColor(android.content.res.ColorStateList.valueOf(0xFF2A2C36));
        tab.setStrokeWidth(selected ? 0 : 1);
    }

    private void openPlaylist(MusicPlaylist item) {
        MusicPlaylistActivity.start(requireContext(), MusicPlatforms.currentId(), MusicPlaylistActivity.TYPE_PLAYLIST,
                item.id, item.name, item.cover, item.description);
    }

    private void openChart(MusicChart item) {
        MusicPlaylistActivity.start(requireContext(), MusicPlatforms.currentId(), MusicPlaylistActivity.TYPE_PLAYLIST,
                item.id, item.name, item.cover, item.description);
    }

    private void openArtist(MusicArtist item) {
        MusicPlaylistActivity.start(requireContext(), MusicPlatforms.currentId(), MusicPlaylistActivity.TYPE_ARTIST,
                item.id, item.name, item.cover, MusicPlatforms.nameOf(MusicPlatforms.currentId()));
    }

    private void openAlbum(MusicAlbum item) {
        MusicPlaylistActivity.start(requireContext(), MusicPlatforms.currentId(), MusicPlaylistActivity.TYPE_ALBUM,
                item.id, item.name, item.cover, item.artist);
    }

    private void refreshSource() {
        if (MusicT4.isT4Mode()) {
            String name = MusicT4.siteName();
            binding.source.setText((TextUtils.isEmpty(name) ? getString(R.string.music_t4_title) : name) + "|音乐");
            return;
        }
        MusicSource active = MusicSourceManager.getActive();
        binding.source.setText(active == null ? getString(R.string.music_no_source) : active.displayName() + "|音乐");
    }

    /** 羊壳式数据源选择：底部弹窗 + 单选列表，选中项高亮；长按可删除。 */
    private void showSourceManager() {
        List<MusicSource> sources = MusicSourceManager.getSources();
        MusicSource active = MusicSourceManager.getActive();
        List<Site> t4Sites = MusicT4.audioSites();
        boolean t4Mode = MusicT4.isT4Mode();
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
        count.setText((sources.size() + t4Sites.size()) + " 个可选项");
        count.setTextColor(0xFF8B93A7);
        count.setTextSize(15);
        header.addView(title);
        header.addView(count);
        root.addView(header);

        com.google.android.material.bottomsheet.BottomSheetDialog dialog = new com.google.android.material.bottomsheet.BottomSheetDialog(requireContext());

        // T4 站点区（羊壳式订阅音频源）：选中进入 T4 模式并打开浏览页。
        android.widget.TextView t4Label = new android.widget.TextView(requireContext());
        t4Label.setText(R.string.music_t4_section);
        t4Label.setTextColor(0xFF8B93A7);
        t4Label.setTextSize(15);
        t4Label.setPadding(0, (int) (20 * density), 0, (int) (4 * density));
        root.addView(t4Label);
        if (t4Sites.isEmpty()) {
            android.widget.TextView empty = new android.widget.TextView(requireContext());
            empty.setText(R.string.music_t4_no_site);
            empty.setTextColor(0xFF8B93A7);
            empty.setTextSize(15);
            empty.setPadding(0, (int) (12 * density), 0, (int) (8 * density));
            root.addView(empty);
        }
        for (Site site : t4Sites) {
            boolean selected = t4Mode && site.getKey().equals(MusicT4.siteKey());
            String sub = MusicT4.typeLabel(site) + (MusicT4.isAudioSite(site) ? " · 音频站点" : "");
            root.addView(sourceRow(site.getName(), sub, selected, density, view -> {
                MusicT4.setT4Site(site);
                refreshSource();
                Notify.show("已切换到 T4 站点：" + site.getName());
                dialog.dismiss();
                MusicT4Activity.start(requireContext());
            }, null));
        }

        android.widget.TextView lxLabel = new android.widget.TextView(requireContext());
        lxLabel.setText(R.string.music_lx_section);
        lxLabel.setTextColor(0xFF8B93A7);
        lxLabel.setTextSize(15);
        lxLabel.setPadding(0, (int) (20 * density), 0, (int) (4 * density));
        root.addView(lxLabel);
        if (sources.isEmpty()) {
            android.widget.TextView empty = new android.widget.TextView(requireContext());
            empty.setText("尚未导入音源。应用不内置音源，请导入你自己的洛雪音源脚本。");
            empty.setTextColor(0xFF8B93A7);
            empty.setTextSize(15);
            empty.setPadding(0, (int) (24 * density), 0, (int) (8 * density));
            root.addView(empty);
        }
        for (MusicSource source : sources) {
            boolean selected = !t4Mode && active != null && active.id.equals(source.id);
            LinearLayout row = new LinearLayout(requireContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding((int) (16 * density), (int) (16 * density), (int) (16 * density), (int) (16 * density));
            if (selected) {
                android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                bg.setColor(0xFF23242E);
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
            if (selected) circle.setColor(0xFF7C9BFF);
            else circle.setStroke((int) (2 * density), 0xFF4A4E5E);
            radio.setBackground(circle);
            radio.setLayoutParams(new LinearLayout.LayoutParams((int) (34 * density), (int) (34 * density)));
            row.addView(radio);

            LinearLayout texts = new LinearLayout(requireContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textsParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            textsParams.setMarginStart((int) (18 * density));
            texts.setLayoutParams(textsParams);
            android.widget.TextView name = new android.widget.TextView(requireContext());
            name.setText(source.displayName());
            name.setTextColor(selected ? 0xFF9DB8FF : 0xFFF2F3F7);
            name.setTextSize(20);
            if (selected) name.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            android.widget.TextView sub = new android.widget.TextView(requireContext());
            sub.setText("洛雪音源" + (TextUtils.isEmpty(source.version) ? "" : " · v" + source.version));
            sub.setTextColor(0xFF8B93A7);
            sub.setTextSize(14);
            texts.addView(name);
            texts.addView(sub);
            row.addView(texts);

            row.setOnClickListener(view -> {
                MusicT4.setLxMode();
                MusicSourceManager.setActive(source.id);
                refreshSource();
                Notify.show("已切换音源");
                dialog.dismiss();
            });
            row.setOnLongClickListener(view -> {
                dialog.dismiss();
                showSourceOptions(source);
                return true;
            });
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.topMargin = (int) (6 * density);
            row.setLayoutParams(rowParams);
            root.addView(row);
        }

        LinearLayout actions = new LinearLayout(requireContext());
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionsParams.topMargin = (int) (18 * density);
        actions.setLayoutParams(actionsParams);
        com.google.android.material.button.MaterialButton importUrl = new com.google.android.material.button.MaterialButton(requireContext());
        importUrl.setText(R.string.music_source_import_url);
        importUrl.setTextColor(0xFFF2F3F7);
        importUrl.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF23242E));
        importUrl.setCornerRadius((int) (12 * density));
        importUrl.setLayoutParams(new LinearLayout.LayoutParams(0, (int) (48 * density), 1));
        importUrl.setOnClickListener(view -> {
            dialog.dismiss();
            showImportUrl();
        });
        com.google.android.material.button.MaterialButton importFile = new com.google.android.material.button.MaterialButton(requireContext());
        importFile.setText(R.string.music_source_import_file);
        importFile.setTextColor(0xFFF2F3F7);
        importFile.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF23242E));
        importFile.setCornerRadius((int) (12 * density));
        LinearLayout.LayoutParams fileParams = new LinearLayout.LayoutParams(0, (int) (48 * density), 1);
        fileParams.setMarginStart((int) (12 * density));
        importFile.setLayoutParams(fileParams);
        importFile.setOnClickListener(view -> {
            dialog.dismiss();
            fileLauncher.launch(new String[]{"*/*"});
        });
        actions.addView(importUrl);
        actions.addView(importFile);
        root.addView(actions);

        android.widget.ScrollView scroll = new android.widget.ScrollView(requireContext());
        scroll.addView(root);
        dialog.setContentView(scroll);
        dialog.show();
    }

    /** 数据源弹窗单行（单选圆点 + 名称 + 副标题，选中高亮），T4 站点行复用。 */
    private LinearLayout sourceRow(String name, String sub, boolean selected, float density,
                                   View.OnClickListener click, View.OnLongClickListener longClick) {
        LinearLayout row = new LinearLayout(requireContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding((int) (16 * density), (int) (16 * density), (int) (16 * density), (int) (16 * density));
        if (selected) {
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xFF23242E);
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
        if (selected) circle.setColor(0xFF7C9BFF);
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
        if (longClick != null) row.setOnLongClickListener(longClick);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = (int) (6 * density);
        row.setLayoutParams(rowParams);
        return row;
    }

    private void showSourceOptions(MusicSource source) {
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(source.displayName())
                .setItems(new String[]{"使用这个音源", "删除音源"}, (dialog, which) -> {
                    if (which == 0) {
                        MusicT4.setLxMode();
                        MusicSourceManager.setActive(source.id);
                        refreshSource();
                        Notify.show("已切换音源");
                    } else {
                        MusicSourceManager.delete(source);
                        refreshSource();
                        Notify.show("音源已删除");
                    }
                })
                .show();
    }

    private void showImportUrl() {
        EditText input = new EditText(requireContext());
        input.setHint(R.string.music_source_url_hint);
        input.setSingleLine(true);
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        input.setPadding(padding, padding, padding, padding);
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.music_source_import_url)
                .setView(input)
                .setPositiveButton("导入", (dialog, which) -> importUrl(input.getText().toString().trim()))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void importUrl(String url) {
        if (TextUtils.isEmpty(url)) return;
        Notify.show(R.string.music_source_importing);
        Task.execute(() -> {
            try {
                MusicSourceManager.importFromUrl(url);
                App.post(() -> {
                    MusicT4.setLxMode();
                    if (binding != null) refreshSource();
                    Notify.show(R.string.music_source_imported);
                });
            } catch (Exception e) {
                App.post(() -> Notify.show("音源导入失败：" + e.getMessage()));
            }
        });
    }

    private void onSourceFileSelected(Uri uri) {
        if (uri == null) return;
        Notify.show(R.string.music_source_importing);
        android.content.Context context = requireContext().getApplicationContext();
        Task.execute(() -> {
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IllegalStateException("无法打开音源文件");
                MusicSourceManager.importFromStream(input);
                App.post(() -> {
                    MusicT4.setLxMode();
                    if (binding != null) refreshSource();
                    Notify.show(R.string.music_source_imported);
                });
            } catch (Exception e) {
                App.post(() -> Notify.show("音源导入失败：" + e.getMessage()));
            }
        });
    }

    private void setStatus(String text) {
        if (binding == null) return;
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }
}
