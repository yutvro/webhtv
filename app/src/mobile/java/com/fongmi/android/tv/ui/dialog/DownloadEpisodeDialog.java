package com.fongmi.android.tv.ui.dialog;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;
import androidx.viewpager2.adapter.FragmentStateAdapter;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.databinding.DialogDownloadEpisodeBinding;
import com.fongmi.android.tv.download.DownloadCenter;
import com.fongmi.android.tv.ui.activity.DownloadActivity;
import com.fongmi.android.tv.ui.fragment.EpisodeFragment;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.tabs.TabLayoutMediator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 下载选集面板（Bilibili 式）：点一集就下载那一集，底部“全部下载”下载全部集。
 * 与播放用的 {@link EpisodeGridDialog} 共用选集网格分页结构，但不复用它的点击行为：
 * 这里点集是下载，不切集播放。解析队列由 {@link DownloadCenter#enqueueBatch} 在后台跑，
 * 对话框关掉也不中断。
 */
public class DownloadEpisodeDialog extends BaseBottomSheetDialog {

    private final List<String> titles;
    private DialogDownloadEpisodeBinding binding;
    private History history;
    private String siteKey;
    private String flagName;
    private List<Episode> episodes;
    private boolean reverse;
    private int spanCount;
    private int itemCount;

    public DownloadEpisodeDialog() {
        this.titles = new ArrayList<>();
        this.spanCount = 5;
    }

    public static DownloadEpisodeDialog create() {
        return new DownloadEpisodeDialog();
    }

    public DownloadEpisodeDialog history(History history) {
        this.history = history;
        return this;
    }

    public DownloadEpisodeDialog siteKey(String siteKey) {
        this.siteKey = siteKey;
        return this;
    }

    public DownloadEpisodeDialog flagName(String flagName) {
        this.flagName = flagName;
        return this;
    }

    public DownloadEpisodeDialog episodes(List<Episode> episodes) {
        this.episodes = episodes;
        return this;
    }

    public DownloadEpisodeDialog reverse(boolean reverse) {
        this.reverse = reverse;
        return this;
    }

    public void show(FragmentActivity activity) {
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof DownloadEpisodeDialog) return;
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogDownloadEpisodeBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        setSpanCount();
        setTitles();
        setPager();
    }

    @Override
    protected void initEvent() {
        binding.list.setOnClickListener(view -> {
            DownloadActivity.start(requireActivity());
            dismiss();
        });
        binding.downloadAll.setOnClickListener(view -> {
            if (DownloadCenter.enqueueBatch(requireContext(), history, siteKey, flagName, episodes)) dismiss();
        });
        getChildFragmentManager().setFragmentResultListener("result", this, (requestKey, bundle) -> {
            Episode episode = bundle.getParcelable("episode");
            if (episode == null) return;
            if (DownloadCenter.enqueueBatch(requireContext(), history, siteKey, flagName, Collections.singletonList(episode))) dismiss();
        });
    }

    private void setSpanCount() {
        int avg = (int) Math.ceil(episodes.stream().mapToInt(e -> e.getName().length()).average().orElse(0));
        if (avg >= 12) spanCount = 1;
        else if (avg >= 8) spanCount = 2;
        else if (avg >= 4) spanCount = 3;
        else if (avg >= 2) spanCount = 4;
        itemCount = spanCount * (ResUtil.isLand(requireActivity()) ? 5 : 10);
    }

    private void setTitles() {
        if (reverse) for (int i = episodes.size(); i > 0; i -= itemCount) titles.add(i + " - " + Math.max(i - itemCount - 1, 1));
        else for (int i = 0; i < episodes.size(); i += itemCount) titles.add((i + 1) + " - " + Math.min(i + itemCount, episodes.size()));
    }

    private void setPager() {
        binding.pager.setAdapter(new PageAdapter(this));
        new TabLayoutMediator(binding.tabs, binding.pager, (tab, position) -> tab.setText(titles.get(position))).attach();
        setCurrentPage();
    }

    private void setCurrentPage() {
        for (int i = 0; i < episodes.size(); i++) {
            if (episodes.get(i).isSelected()) {
                binding.pager.setCurrentItem(i / itemCount);
                break;
            }
        }
    }

    class PageAdapter extends FragmentStateAdapter {

        public PageAdapter(@NonNull Fragment fragment) {
            super(fragment);
        }

        @NonNull
        @Override
        public Fragment createFragment(int position) {
            return EpisodeFragment.newInstance(spanCount, episodes.subList(position * itemCount, Math.min(position * itemCount + itemCount, episodes.size())));
        }

        @Override
        public int getItemCount() {
            return titles.size();
        }
    }
}
