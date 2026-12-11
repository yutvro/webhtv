package com.fongmi.android.tv.ui.dialog;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.fragment.app.FragmentActivity;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.databinding.AdapterDownloadEpisodeBinding;
import com.fongmi.android.tv.databinding.DialogDownloadEpisodeBinding;
import com.fongmi.android.tv.download.DownloadCenter;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Collections;
import java.util.List;

/**
 * 下载选集面板（TV 端，Bilibili 式）：遥控器方向键移动焦点，OK 键下载该集，
 * 底部“全部下载”下载全部集。解析队列由 {@link DownloadCenter#enqueueBatch} 在后台跑，
 * 对话框关掉也不中断。
 */
public class DownloadEpisodeDialog extends BaseAlertDialog {

    private DialogDownloadEpisodeBinding binding;
    private History history;
    private String siteKey;
    private String flagName;
    private List<Episode> episodes;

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

    public void show(FragmentActivity activity) {
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = DialogDownloadEpisodeBinding.inflate(getLayoutInflater());
    }

    @Override
    protected MaterialAlertDialogBuilder getBuilder() {
        return builder().setView(getBinding().getRoot());
    }

    @Override
    public void onStart() {
        super.onStart();
        setWidth(0.8f);
    }

    @Override
    protected void initView() {
        binding.recycler.setHasFixedSize(true);
        binding.recycler.setItemAnimator(null);
        binding.recycler.setLayoutManager(new GridLayoutManager(requireContext(), 5));
        binding.recycler.setAdapter(new EpisodeAdapter(episodes));
        scrollToCurrent();
    }

    @Override
    protected void initEvent() {
        binding.downloadAll.setOnClickListener(view -> {
            if (DownloadCenter.enqueueBatch(requireContext(), history, siteKey, flagName, episodes)) dismiss();
        });
    }

    private void scrollToCurrent() {
        for (int i = 0; i < episodes.size(); i++) {
            if (episodes.get(i).isSelected()) {
                binding.recycler.scrollToPosition(i);
                break;
            }
        }
    }

    private void onEpisodeClick(Episode episode) {
        if (DownloadCenter.enqueueBatch(requireContext(), history, siteKey, flagName, Collections.singletonList(episode))) dismiss();
    }

    private class EpisodeAdapter extends RecyclerView.Adapter<EpisodeAdapter.ViewHolder> {

        private final List<Episode> items;

        EpisodeAdapter(List<Episode> items) {
            this.items = items;
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new ViewHolder(AdapterDownloadEpisodeBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            Episode item = items.get(position);
            holder.binding.text.setSelected(item.isSelected());
            holder.binding.text.setText(item.getDesc().concat(item.getName()));
            holder.binding.getRoot().setOnClickListener(view -> onEpisodeClick(item));
        }

        class ViewHolder extends RecyclerView.ViewHolder {

            private final AdapterDownloadEpisodeBinding binding;

            ViewHolder(@NonNull AdapterDownloadEpisodeBinding binding) {
                super(binding.getRoot());
                this.binding = binding;
            }
        }
    }
}
