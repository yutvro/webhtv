package com.fongmi.android.tv.ui.activity;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.databinding.ActivityMusicArtistBinding;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.MusicSource;
import com.fongmi.android.tv.music.MusicSourceManager;
import com.fongmi.android.tv.music.MusicT4;
import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.ui.adapter.MusicUnifiedTrackAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.MusicExternalPlay;
import com.fongmi.android.tv.ui.custom.MusicMiniBar;
import com.fongmi.android.tv.utils.Notify;

import java.util.ArrayList;
import java.util.List;

/**
 * 歌手全部歌曲页（手机）：播放页/搜索卡点歌手名进入，标题为歌手名，
 * 用歌手名走聚合搜索（国内五平台 + T4 + 洛雪 + Apple 三区，
 * MusicUnified.search(includeApple)，相关性排序/徽标/补搜与搜索页一致），
 * 只保留歌手匹配的歌（别名/繁简形态靠 MusicUnified.singerMatches，
 * 代表歌手或任一候选歌手命中即可），同名同歌手已在聚合层合并去重。
 * 点可播歌队列 = 本页可播曲，点仅试听单曲队列 + 「外部播放·需VPN」，
 * 与搜索页口径一致；成人屏蔽在聚合层过滤、本页再复查一遍。
 * Token + 代次号丢弃迟到回调，快速返回不自动打开播放；背景透壁纸随主题。
 * 独立 Activity 而非复用搜索页：无关键词框/全部源药丸，返回即回上一页
 * （播放页点进来返回播放页，播放不中断）。
 */
public class MusicArtistActivity extends BaseActivity {

    public static final String EXTRA_SINGER = "singer";

    private ActivityMusicArtistBinding binding;
    private MusicUnifiedTrackAdapter adapter;
    private MusicMiniBar miniBar;
    private MusicUnified.Token searchToken;
    /** 已上屏快照的最大已搜源数：防旧快照迟到覆盖新快照（post 顺序竞态）。 */
    private int lastSnapshotDone = -1;
    private String singer = "";
    private int generation;
    /** 上次搜索时的已启用源集合串，回前台发现变了就重搜，旧结果不残留停用源。 */
    private String sourceSignature = "";

    /** 入口统一走这里：占位名由调用方 span 层已拦，成人明确词歌手名在此再拦一次。 */
    public static void start(Context context, String singer) {
        if (context == null || TextUtils.isEmpty(singer)) return;
        String name = singer.trim();
        if (name.isEmpty()) return;
        if (AdultFilter.isEnabled() && AdultFilter.matchesExplicit(name)) {
            Notify.show("该歌手已被成人内容屏蔽");
            return;
        }
        Intent intent = new Intent(context, MusicArtistActivity.class);
        intent.putExtra(EXTRA_SINGER, name);
        context.startActivity(intent);
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = ActivityMusicArtistBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        singer = getIntent() == null ? "" : getIntent().getStringExtra(EXTRA_SINGER);
        if (singer == null) singer = "";
        binding.title.setText(singer);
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
                MusicExternalPlay.showChooser(MusicArtistActivity.this, track);
            }

            @Override
            public void onExternalLongClick(MusicUnified.UnifiedTrack track) {
                MusicExternalPlay.openYouTube(MusicArtistActivity.this, track);
            }

            @Override
            public void onSingerClick(String name) {
                // 本页歌手自己不再叠一层；合作歌手点开其全部歌曲，返回逐层回。
                if (!name.equals(singer)) MusicArtistActivity.start(MusicArtistActivity.this, name);
            }
        });
        adapter.setHeroFirst(true);
        adapter.setSingerClickable(true);
        binding.recycler.setLayoutManager(new LinearLayoutManager(this));
        binding.recycler.setAdapter(adapter);
        miniBar = new MusicMiniBar(binding.mini);
        if (TextUtils.isEmpty(singer)) {
            setSummary("");
            setStatus("歌手名为空");
            binding.retry.setVisibility(View.GONE);
        } else {
            load();
        }
    }

    @Override
    protected void initEvent() {
        binding.back.setOnClickListener(view -> finish());
        binding.retry.setOnClickListener(view -> load());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (binding != null && !TextUtils.isEmpty(singer)
                && !sourceSignature.equals(currentSourceSignature())) {
            load();
        }
    }

    @Override
    protected void onDestroy() {
        generation++;
        if (searchToken != null) searchToken.cancel();
        if (miniBar != null) miniBar.release();
        super.onDestroy();
    }

    /** 已启用源集合串（点播站 key + 洛雪源 id），与搜索页口径一致。 */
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

    private void load() {
        if (TextUtils.isEmpty(singer)) return;
        sourceSignature = currentSourceSignature();
        if (searchToken != null) searchToken.cancel();
        final int current = ++generation;
        lastSnapshotDone = -1;
        adapter.setItems(new ArrayList<>());
        setStatus(""); // 加载中不显示「正在加载…」文字，靠 summary 报已搜源数
        binding.retry.setVisibility(View.GONE);
        setSummary("正在搜全部源…");
        searchToken = MusicUnified.search(singer, new MusicUnified.SearchCallback() {
            @Override
            public void onUpdate(MusicUnified.SearchResult snapshot) {
                if (binding == null || current != generation) return;
                if (snapshot.doneSources < lastSnapshotDone) return;
                lastSnapshotDone = snapshot.doneSources;
                List<MusicUnified.UnifiedTrack> tracks = filterSingerTracks(snapshot.tracks);
                adapter.setItems(tracks);
                int previewOnly = 0;
                for (MusicUnified.UnifiedTrack track : tracks) {
                    if (track.isPreviewOnly()) previewOnly++;
                }
                StringBuilder summary = new StringBuilder()
                        .append("已搜 ").append(snapshot.doneSources).append('/').append(snapshot.totalSources)
                        .append(" 源（含Apple三区）· 该歌手 ").append(tracks.size()).append(" 首");
                if (previewOnly > 0) summary.append(" · 仅试听 ").append(previewOnly).append(" 首");
                if (snapshot.backfilling) summary.append(" · 正在补搜可播源…");
                if (!snapshot.failedSources.isEmpty()) {
                    summary.append(" · ").append(snapshot.failedSources.size()).append(" 源失败");
                }
                setSummary(summary.toString());
                if (snapshot.complete && tracks.isEmpty()) {
                    setStatus("没有搜到「" + singer + "」的歌曲"
                            + (snapshot.failedSources.isEmpty() ? ""
                            : "\n失败来源：" + TextUtils.join("；", snapshot.failedSources)));
                    binding.retry.setVisibility(View.VISIBLE);
                } else {
                    setStatus("");
                    binding.retry.setVisibility(View.GONE);
                }
            }

            @Override
            public void onError(String message) {
                if (binding == null || current != generation) return;
                adapter.setItems(new ArrayList<>());
                setSummary("");
                setStatus("搜索失败：" + message);
                binding.retry.setVisibility(View.VISIBLE);
            }
        }, true);
    }

    /**
     * 只留该歌手的歌：代表歌手或任一候选歌手与目标歌手匹配（别名/繁简/多歌手
     * 逐个比，见 MusicUnified.singerMatches）才保留，搜歌手名带出的同名歌、
     * 歌名含歌手名的噪声在此滤掉。成人屏蔽聚合层已过滤，这里再复查一遍，
     * 防屏蔽开启后旧快照残留。
     */
    private List<MusicUnified.UnifiedTrack> filterSingerTracks(List<MusicUnified.UnifiedTrack> tracks) {
        List<MusicUnified.UnifiedTrack> kept = new ArrayList<>();
        boolean blockAdult = AdultFilter.isEnabled();
        for (MusicUnified.UnifiedTrack track : tracks) {
            if (blockAdult && AdultFilter.matchesExplicit(track.name, track.singer, track.album)) {
                continue;
            }
            if (MusicUnified.singerMatches(track.singer, singer)) {
                kept.add(track);
                continue;
            }
            for (MusicUnified.Candidate candidate : track.candidates) {
                if (candidate.track != null
                        && MusicUnified.singerMatches(candidate.track.singer, singer)) {
                    kept.add(track);
                    break;
                }
            }
        }
        return kept;
    }

    /** 仅试听卡分享：系统分享面板分享 Apple 商店页，与搜索页一致。 */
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

    /** 点歌直接播并进播放页；队列口径由适配器组（可播队列/试听单曲），与搜索页一致。 */
    private void playAndOpen(List<MusicTrack> queue, int position) {
        if (queue == null || queue.isEmpty() || position < 0 || position >= queue.size()) return;
        MusicPlayer.play(queue, position);
        startActivity(new Intent(this, MusicPlayerActivity.class));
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
