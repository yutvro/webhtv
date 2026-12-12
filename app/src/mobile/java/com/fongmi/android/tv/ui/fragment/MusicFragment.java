package com.fongmi.android.tv.ui.fragment;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.databinding.FragmentMusicBinding;
import com.fongmi.android.tv.music.MusicFavorites;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicRecent;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.activity.MusicT4Activity;
import com.fongmi.android.tv.ui.adapter.MusicTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.Notify;

import java.util.ArrayList;
import java.util.List;

/**
 * 羊壳式音乐首页：只保留 T4 方式的源（订阅配置里的音频站点）。
 * 打开音乐页自动进入 T4 浏览页（分类 chips + 歌单网格，见 MusicT4Activity），
 * 返回后停在本页的收藏/最近，不循环弹出；洛雪 LX 模式界面已彻底去掉（核心代码保留但不可达）。
 */
public class MusicFragment extends BaseFragment {

    private enum Tab {FAVORITES, RECENT}

    private FragmentMusicBinding binding;
    private MusicTrackAdapter trackAdapter;
    private MusicMiniBar miniBar;
    private final List<com.google.android.material.button.MaterialButton> tabButtons = new ArrayList<>();
    private Tab currentTab = Tab.FAVORITES;
    private boolean browseAutoOpened;

    public static MusicFragment newInstance() {
        return new MusicFragment();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = FragmentMusicBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        trackAdapter = new MusicTrackAdapter((tracks, position) -> MusicPlayer.play(tracks, position));
        miniBar = new MusicMiniBar(binding.mini);
        // 五平台 chips 行不再使用（LX 界面去掉），整行隐藏。
        binding.platforms.setVisibility(View.GONE);
        ensureT4Site();
        buildTabs();
        refreshSource();
        showTab(Tab.FAVORITES);
        // 首页主体直接进 T4 浏览；只自动打开一次，返回本页不循环弹。
        if (!browseAutoOpened && hasAudioSite()) {
            browseAutoOpened = true;
            binding.getRoot().post(() -> {
                if (binding != null && isAdded()) MusicT4Activity.start(requireContext());
            });
        }
    }

    /**
     * 强制 T4 模式：旧 Prefers 若停在 lx 模式也不能把用户卡在 LX 首页。
     * 已选站点在当前配置里仍存在则沿用（顺带把模式写回 t4），
     * 没选过或站点已被配置删除时自动选第一个音频站并记住。
     */
    private void ensureT4Site() {
        Site current = MusicT4.currentSite();
        if (current != null && !current.isEmpty()) {
            MusicT4.setT4Site(current);
            return;
        }
        List<Site> sites = MusicT4.audioSites();
        if (!sites.isEmpty()) MusicT4.setT4Site(sites.get(0));
    }

    private boolean hasAudioSite() {
        Site current = MusicT4.currentSite();
        return current != null && !current.isEmpty();
    }

    /** 页签只保留收藏 / 最近（T4 歌曲同样能收藏、进最近）。 */
    private void buildTabs() {
        binding.tabs.removeAllViews();
        tabButtons.clear();
        int[] labels = {R.string.music_favorites, R.string.music_recent};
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

    @Override
    protected void initEvent() {
        binding.source.setOnClickListener(view -> showSourceManager());
        // 搜索走 T4 浏览页的搜索（站点 searchContent）。
        binding.search.setOnClickListener(view -> {
            if (hasAudioSite()) MusicT4Activity.start(requireContext());
            else Notify.show(R.string.music_t4_no_site);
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
        ensureT4Site();
        refreshSource();
        // 从播放页/T4 浏览回来时收藏/最近可能已变化，本地数据直接重读。不自动重开浏览页。
        if (currentTab == Tab.FAVORITES) showFavorites();
        else showRecent();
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
        if (tab == Tab.FAVORITES) showFavorites();
        else showRecent();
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

    private void updateTabs() {
        Tab[] tabs = Tab.values();
        for (int i = 0; i < tabButtons.size() && i < tabs.length; i++) {
            styleTab(tabButtons.get(i), tabs[i] == currentTab);
        }
    }

    private void styleTab(com.google.android.material.button.MaterialButton tab, boolean selected) {
        tab.setBackgroundTintList(android.content.res.ColorStateList.valueOf(selected ? 0xFFD9D2FF : 0xFF16171D));
        tab.setTextColor(selected ? 0xFF241F3D : 0xFF8B93A7);
        tab.setStrokeColor(android.content.res.ColorStateList.valueOf(0xFF2A2C36));
        tab.setStrokeWidth(selected ? 0 : 1);
    }

    /** 药丸显示当前 T4 站名（如 易听|音乐）；无可用站点时提示先导入配置。 */
    private void refreshSource() {
        Site current = MusicT4.currentSite();
        if (current == null || current.isEmpty()) {
            binding.source.setText(R.string.music_t4_no_site);
            return;
        }
        String name = MusicT4.displayName(current);
        binding.source.setText(TextUtils.isEmpty(name) ? getString(R.string.music_t4_title) : withMusicSuffix(name));
    }

    private static String withMusicSuffix(String name) {
        return name.contains("|") ? name : name + "|音乐";
    }

    /** 羊壳式数据源选择：底部弹窗只列 T4 音频站点，选中高亮，点选切换并进浏览页。 */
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

        com.google.android.material.bottomsheet.BottomSheetDialog dialog = new com.google.android.material.bottomsheet.BottomSheetDialog(requireContext());

        if (t4Sites.isEmpty()) {
            android.widget.TextView empty = new android.widget.TextView(requireContext());
            empty.setText(R.string.music_t4_no_site);
            empty.setTextColor(0xFF8B93A7);
            empty.setTextSize(15);
            empty.setPadding(0, (int) (20 * density), 0, (int) (8 * density));
            root.addView(empty);
        }
        for (Site site : t4Sites) {
            boolean selected = site.getKey().equals(MusicT4.siteKey());
            root.addView(sourceRow(MusicT4.displayName(site), "网络源", selected, density, view -> {
                MusicT4.setT4Site(site);
                refreshSource();
                Notify.show("已切换到 T4 站点：" + MusicT4.displayName(site));
                dialog.dismiss();
                MusicT4Activity.start(requireContext());
            }));
        }

        android.widget.ScrollView scroll = new android.widget.ScrollView(requireContext());
        scroll.addView(root);
        dialog.setContentView(scroll);
        dialog.show();
    }

    /** 数据源弹窗单行（单选圆点 + 名称 + 副标题，选中高亮）。 */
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
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = (int) (6 * density);
        row.setLayoutParams(rowParams);
        return row;
    }

    private void setStatus(String text) {
        if (binding == null) return;
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }
}
