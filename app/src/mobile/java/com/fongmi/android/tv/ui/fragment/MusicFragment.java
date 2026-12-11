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
import com.fongmi.android.tv.music.MusicSource;
import com.fongmi.android.tv.music.MusicSourceManager;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicChart;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.ui.activity.MusicPlaylistActivity;
import com.fongmi.android.tv.ui.activity.MusicSearchActivity;
import com.fongmi.android.tv.ui.adapter.MusicChartAdapter;
import com.fongmi.android.tv.ui.adapter.MusicPlaylistAdapter;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Task;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** 羊壳式音乐首页：平台切换、搜索、音源、歌单/榜单与迷你播放条。 */
public class MusicFragment extends BaseFragment {

    private final ActivityResultLauncher<String[]> fileLauncher = registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::onSourceFileSelected);

    private FragmentMusicBinding binding;
    private MusicPlaylistAdapter playlistAdapter;
    private MusicChartAdapter chartAdapter;
    private MusicMiniBar miniBar;
    private List<MusicPlaylist> playlists;
    private List<MusicChart> charts;
    private boolean showingCharts;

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
        miniBar = new MusicMiniBar(binding.mini);
        buildPlatformChips();
        refreshSource();
        showPlaylists();
    }

    /** 平台切换条：网易云 / QQ音乐 / 酷我 / 酷狗 / 咪咕，切换后歌单榜单按新平台重载。 */
    private void buildPlatformChips() {
        binding.platforms.removeAllViews();
        String current = MusicPlatforms.currentId();
        int margin = (int) (8 * getResources().getDisplayMetrics().density);
        for (MusicPlatforms.Platform platform : MusicPlatforms.all()) {
            com.google.android.material.button.MaterialButton chip = new com.google.android.material.button.MaterialButton(requireContext(), null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            chip.setText(platform.name);
            chip.setAllCaps(false);
            chip.setMinHeight(0);
            boolean selected = platform.id.equals(current);
            chip.setAlpha(selected ? 1f : 0.6f);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (40 * getResources().getDisplayMetrics().density));
            params.setMarginEnd(margin);
            chip.setLayoutParams(params);
            chip.setOnClickListener(view -> {
                if (platform.id.equals(MusicPlatforms.currentId())) return;
                MusicPlatforms.setCurrentId(platform.id);
                playlists = null;
                charts = null;
                buildPlatformChips();
                if (showingCharts) showCharts();
                else showPlaylists();
            });
            binding.platforms.addView(chip);
        }
    }

    @Override
    protected void initEvent() {
        binding.source.setOnClickListener(view -> showSourceManager());
        binding.search.setOnClickListener(view -> startActivity(new Intent(requireContext(), MusicSearchActivity.class)));
        binding.tabPlaylists.setOnClickListener(view -> showPlaylists());
        binding.tabCharts.setOnClickListener(view -> showCharts());
    }

    @Override
    public void onResume() {
        super.onResume();
        if (binding != null) refreshSource();
    }

    @Override
    public void onDestroyView() {
        if (miniBar != null) miniBar.release();
        miniBar = null;
        binding = null;
        super.onDestroyView();
    }

    private void showPlaylists() {
        showingCharts = false;
        updateTabs();
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 3));
        binding.recycler.setAdapter(playlistAdapter);
        if (playlists != null) {
            playlistAdapter.setItems(playlists);
            setStatus(playlists.isEmpty() ? getString(R.string.music_empty) : "");
            return;
        }
        setStatus(getString(R.string.music_loading));
        String platformId = MusicPlatforms.currentId();
        Task.execute(() -> {
            try {
                List<MusicPlaylist> result = MusicPlatforms.api(platformId).playlists();
                App.post(() -> {
                    if (binding == null || !platformId.equals(MusicPlatforms.currentId())) return;
                    playlists = result;
                    if (!showingCharts) {
                        playlistAdapter.setItems(result);
                        setStatus(result.isEmpty() ? getString(R.string.music_empty) : "");
                    }
                });
            } catch (Exception e) {
                App.post(() -> setStatus("歌单加载失败：" + e.getMessage()));
            }
        });
    }

    private void showCharts() {
        showingCharts = true;
        updateTabs();
        binding.recycler.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.recycler.setAdapter(chartAdapter);
        if (charts != null) {
            chartAdapter.setItems(charts);
            setStatus(charts.isEmpty() ? getString(R.string.music_empty) : "");
            return;
        }
        setStatus(getString(R.string.music_loading));
        String platformId = MusicPlatforms.currentId();
        Task.execute(() -> {
            try {
                List<MusicChart> result = MusicPlatforms.api(platformId).charts();
                App.post(() -> {
                    if (binding == null || !platformId.equals(MusicPlatforms.currentId())) return;
                    charts = result;
                    if (showingCharts) {
                        chartAdapter.setItems(result);
                        setStatus(result.isEmpty() ? getString(R.string.music_empty) : "");
                    }
                });
            } catch (Exception e) {
                App.post(() -> setStatus("榜单加载失败：" + e.getMessage()));
            }
        });
    }

    private void updateTabs() {
        binding.tabPlaylists.setEnabled(showingCharts);
        binding.tabCharts.setEnabled(!showingCharts);
        binding.tabPlaylists.setAlpha(showingCharts ? 0.65f : 1f);
        binding.tabCharts.setAlpha(showingCharts ? 1f : 0.65f);
    }

    private void openPlaylist(MusicPlaylist item) {
        MusicPlaylistActivity.start(requireContext(), MusicPlatforms.currentId(), item.id, item.name, item.cover, item.description);
    }

    private void openChart(MusicChart item) {
        MusicPlaylistActivity.start(requireContext(), MusicPlatforms.currentId(), item.id, item.name, item.cover, item.description);
    }

    private void refreshSource() {
        MusicSource active = MusicSourceManager.getActive();
        binding.source.setText(active == null ? getString(R.string.music_no_source) : active.displayName() + "|音乐");
    }

    private void showSourceManager() {
        List<MusicSource> sources = MusicSourceManager.getSources();
        MusicSource active = MusicSourceManager.getActive();
        String[] names = new String[sources.size()];
        for (int i = 0; i < sources.size(); i++) {
            MusicSource source = sources.get(i);
            names[i] = (active != null && active.id.equals(source.id) ? "● " : "○ ") + source.displayName()
                    + (TextUtils.isEmpty(source.version) ? "" : "  v" + source.version);
        }
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.music_source_title)
                .setMessage(sources.isEmpty() ? "尚未导入音源。应用不内置音源，请导入你自己的洛雪音源脚本。" : getString(R.string.music_source_current, active == null ? "无" : active.displayName()))
                .setPositiveButton(R.string.music_source_import_url, (dialog, which) -> showImportUrl())
                .setNeutralButton(R.string.music_source_import_file, (dialog, which) -> fileLauncher.launch(new String[]{"*/*"}))
                .setNegativeButton(android.R.string.cancel, null);
        if (!sources.isEmpty()) builder.setItems(names, (dialog, which) -> showSourceOptions(sources.get(which)));
        builder.show();
    }

    private void showSourceOptions(MusicSource source) {
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(source.displayName())
                .setItems(new String[]{"使用这个音源", "删除音源"}, (dialog, which) -> {
                    if (which == 0) {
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
