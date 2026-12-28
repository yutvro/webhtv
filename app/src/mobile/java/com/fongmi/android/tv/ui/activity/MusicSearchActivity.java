package com.fongmi.android.tv.ui.activity;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivityMusicSearchBinding;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicSource;
import com.fongmi.android.tv.music.MusicSourceManager;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.adapter.MusicUnifiedTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.MusicExternalPlay;
import com.fongmi.android.tv.ui.custom.MusicLxSourceSheet;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;

import java.util.ArrayList;
import java.util.List;

/**
 * 聚合搜索页（手机）：并行搜全部真音乐站 + 洛雪五平台 + Apple iTunes 三区，
 * 同名同歌手同时长合并去重（一首歌一张卡），结果陆续到达陆续上屏；
 * 第一条大封面横卡（C 版），其余紧凑列表，徽标标「可直接播放 · N源」/
 * 「仅试听30秒」与各源/Apple 区标签；排序相关性为主、可播只在同档内排前，
 * 首卡即排序第一。点歌直接播（队列带多源候选自动容灾）并进播放页；
 * 仅试听卡点播 30 秒 preview，另有「外部播放·需VPN」（点按出选择：
 * YouTube/Spotify 免费版优先、Apple Music 官方页保留，长按直达 YouTube，
 * 限制标注见 MusicExternalPlay）与分享按钮。歌手名可点进歌手全部歌曲页。
 * 主源到齐后仅试听自动补搜国内源转可播，summary 显示补搜中。
 * 洛雪导入/管理只走顶部「全部源」药丸（底部常驻洛雪卡已删，免得键盘收起后
 * 在结果页底部冒出被误看成导入选框/误触半宽按钮真弹 sheet），导入后自动重搜并入。
 * 数据走 MusicUnified.search(includeApple)（主线程回调、Token 切页/新搜取消、
 * 迟到结果丢弃不自动打开播放、成人过滤不绕过、Apple 失败静默降级）。
 */
public class MusicSearchActivity extends BaseActivity implements MusicLxSourceSheet.Host {

    public static final String EXTRA_KEYWORD = "keyword";

    private ActivityMusicSearchBinding binding;
    private MusicUnifiedTrackAdapter adapter;
    private MusicMiniBar miniBar;
    private MusicUnified.Token searchToken;
    /** 已上屏快照的最大已搜源数：防旧快照迟到覆盖新快照（post 顺序竞态）。 */
    private int lastSnapshotDone = -1;
    private String lastKeyword = "";
    /** 上次搜索时的已启用源集合串，回前台发现变了就重搜，旧结果不残留停用源。 */
    private String sourceSignature = "";

    private final ActivityResultLauncher<String[]> lxFileLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) MusicLxSourceSheet.importPickedFile(this, uri);
            });

    @Override
    protected ViewBinding getBinding() {
        return binding = ActivityMusicSearchBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        adapter = new MusicUnifiedTrackAdapter(new MusicUnifiedTrackAdapter.Listener() {
            @Override
            public void onTrackClick(List<MusicTrack> queue, int position) {
                playAndOpen(queue, position);
            }

            @Override
            public void onShareClick(MusicUnified.UnifiedTrack track) {
                shareAppleTrack(track);
            }

            @Override
            public void onExternalClick(MusicUnified.UnifiedTrack track) {
                MusicExternalPlay.showChooser(MusicSearchActivity.this, track);
            }

            @Override
            public void onExternalLongClick(MusicUnified.UnifiedTrack track) {
                MusicExternalPlay.openYouTube(MusicSearchActivity.this, track);
            }

            @Override
            public void onSingerClick(String singer) {
                MusicArtistActivity.start(MusicSearchActivity.this, singer);
            }
        });
        adapter.setHeroFirst(true);
        adapter.setSingerClickable(true);
        binding.recycler.setLayoutManager(new LinearLayoutManager(this));
        binding.recycler.setAdapter(adapter);
        miniBar = new MusicMiniBar(binding.mini);
        refreshSourcePill();
        String keyword = getIntent() == null ? "" : getIntent().getStringExtra(EXTRA_KEYWORD);
        if (!TextUtils.isEmpty(keyword)) {
            binding.keyword.setText(keyword);
            binding.keyword.setSelection(keyword.length());
            search();
        } else {
            binding.keyword.requestFocus();
        }
    }

    @Override
    protected void initEvent() {
        binding.search.setOnClickListener(view -> search());
        binding.keyword.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                search();
                return true;
            }
            return false;
        });
        // 洛雪导入/管理唯一入口：顶部「全部源」药丸（与搜索行已拉开间距防误触）。
        binding.source.setOnClickListener(view -> MusicLxSourceSheet.show(this));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (binding != null) {
            refreshSourcePill();
            // 在别处（首页全部源等）停用/启用过源：旧搜索结果含停用源候选，
            // 有关键词就重搜一遍（search 先清旧列表），无关键词只更新签名。
            if (!sourceSignature.equals(currentSourceSignature())) {
                if (!TextUtils.isEmpty(lastKeyword)) search();
                else sourceSignature = currentSourceSignature();
            }
        }
    }

    /** 已启用源集合串（点播站 key + 洛雪源 id），与音乐首页口径一致。 */
    private String currentSourceSignature() {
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

    @Override
    protected void onDestroy() {
        if (searchToken != null) searchToken.cancel();
        if (miniBar != null) miniBar.release();
        super.onDestroy();
    }

    // ---------- 洛雪入口（MusicLxSourceSheet.Host） ----------

    @Override
    public Context context() {
        return this;
    }

    @Override
    public void pickJsFile() {
        lxFileLauncher.launch(new String[]{"*/*"});
    }

    @Override
    public void onSourcesChanged() {
        refreshSourcePill();
        // 导入/启停后并入搜索：已有关键词就自动重搜一遍。
        if (!TextUtils.isEmpty(lastKeyword)) search();
    }

    private void refreshSourcePill() {
        int count = MusicLxSourceSheet.allSourceCount(MusicLxSourceSheet.enabledSiteCount());
        binding.source.setText("全部源 · " + count);
    }

    // ---------- 统一搜索 ----------

    private void search() {
        String keyword = binding.keyword.getText().toString().trim();
        if (TextUtils.isEmpty(keyword)) return;
        lastKeyword = keyword;
        sourceSignature = currentSourceSignature();
        hideKeyboard();
        if (searchToken != null) searchToken.cancel();
        lastSnapshotDone = -1;
        // 先清旧结果：停用源后重搜，未启用源的旧结果不能在等待/无源报错时残留。
        adapter.setItems(new ArrayList<>());
        setStatus(""); // 加载中不显示「正在加载…」文字，靠 summary 报已搜源数
        setSummary("正在搜全部源…");
        searchToken = MusicUnified.search(keyword, new MusicUnified.SearchCallback() {
            // 聚合搜索：含 Apple 三区（手机先行，TV 不走此入口）。
            @Override
            public void onUpdate(MusicUnified.SearchResult snapshot) {
                if (binding == null || !keyword.equals(lastKeyword)) return;
                // 旧快照迟到（post 顺序竞态）不得覆盖已上屏的新快照。
                if (snapshot.doneSources < lastSnapshotDone) return;
                lastSnapshotDone = snapshot.doneSources;
                // 陆续到达陆续上屏：每份快照都是已合并去重的全量结果。
                adapter.setItems(snapshot.tracks);
                int previewOnly = 0;
                for (MusicUnified.UnifiedTrack track : snapshot.tracks) {
                    if (track.isPreviewOnly()) previewOnly++;
                }
                StringBuilder summary = new StringBuilder()
                        .append("已搜 ").append(snapshot.doneSources).append('/').append(snapshot.totalSources)
                        .append(" 源（含Apple三区）· 合并去重 · ").append(snapshot.tracks.size()).append(" 首");
                if (previewOnly > 0) summary.append(" · 仅试听 ").append(previewOnly).append(" 首");
                if (snapshot.backfilling) summary.append(" · 正在补搜可播源…");
                if (!snapshot.failedSources.isEmpty()) {
                    summary.append(" · ").append(snapshot.failedSources.size()).append(" 源失败");
                }
                setSummary(summary.toString());
                if (snapshot.complete && snapshot.tracks.isEmpty()) {
                    setStatus(getString(R.string.music_empty)
                            + (snapshot.failedSources.isEmpty() ? ""
                            : "\n失败来源：" + TextUtils.join("；", snapshot.failedSources)));
                } else {
                    setStatus("");
                }
            }

            @Override
            public void onError(String message) {
                if (binding == null || !keyword.equals(lastKeyword)) return;
                adapter.setItems(new ArrayList<>());
                setSummary("");
                setStatus("搜索失败：" + message);
            }
        }, true);
    }

    /** 仅试听卡分享：系统分享面板分享 Apple 商店页（trackViewUrl），不分享试听直链。 */
    private void shareAppleTrack(MusicUnified.UnifiedTrack track) {
        if (track == null || TextUtils.isEmpty(track.appleTrackUrl)) return;
        StringBuilder text = new StringBuilder();
        if (!TextUtils.isEmpty(track.name)) text.append(track.name);
        if (!TextUtils.isEmpty(track.singer)) {
            if (text.length() > 0) text.append(" - ");
            text.append(track.singer);
        }
        if (text.length() > 0) text.append('\n');
        text.append(track.appleTrackUrl);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, text.toString());
        startActivity(Intent.createChooser(intent, "分享歌曲"));
    }

    /** 点歌直接播并进播放页；队列每首带全部候选，解析失败自动换源/换音质，仅试听播 preview。 */
    private void playAndOpen(List<MusicTrack> queue, int position) {
        if (queue == null || queue.isEmpty() || position < 0 || position >= queue.size()) return;
        MusicPlayer.play(queue, position);
        startActivity(new Intent(this, MusicPlayerActivity.class));
    }

    private void hideKeyboard() {
        InputMethodManager manager = getSystemService(InputMethodManager.class);
        if (manager != null) manager.hideSoftInputFromWindow(binding.keyword.getWindowToken(), 0);
    }

    private void setSummary(String text) {
        binding.summary.setText(text);
        binding.summary.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }

    private void setStatus(String text) {
        binding.status.setText(text);
        binding.status.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }
}
