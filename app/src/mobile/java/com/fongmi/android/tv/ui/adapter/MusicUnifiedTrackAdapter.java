package com.fongmi.android.tv.ui.adapter;

import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterMusicUnifiedHeroBinding;
import com.fongmi.android.tv.databinding.AdapterMusicUnifiedTrackBinding;
import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.custom.MusicSingerNames;
import com.fongmi.android.tv.utils.ImgUtil;
import com.google.android.flexbox.FlexboxLayout;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 热歌榜/统一搜索合并行（壁纸上玻璃卡）：封面左固定尺寸，右侧歌名（两行）/
 * 歌手（一行）占满剩余宽，徽标小号横排一行在歌手下方（状态 + 来源 + 时长），
 * 不再右侧竖列挤歌名。紧凑模式（首页热歌榜）徽标行只显一个平台徽标、不显时长。
 * 聚合搜索模式（heroFirst）：第一条首卡与普通行同结构、封面略大、底部播放按钮，
 * 其余紧凑列表；徽标首枚「可播·N源」或「仅试听30秒」，再跟一枚来源标签
 * （见 searchBadgeLabels）。仅试听卡另显紧凑「外部播放·需VPN」按钮（底部一行右侧）：
 * 点按出选择（YouTube/Spotify 免费版优先、Apple Music 官方页保留，
 * 限制标注见 MusicExternalPlay），长按直达 YouTube 搜索。
 * 歌手名可点（setSingerClickable，搜索/歌手页开、首页热歌关）进歌手全部歌曲页，
 * 多歌手逐个可点，与整卡点播不冲突（只歌手名区域拦截）。
 * 排序由 MusicUnified 相关性主排序决定，首卡即排序第一（同档可播压试听）。
 * 队列口径：点可直接播放的歌，队列只含可直接播放曲（不自动连播试听）；
 * 点仅试听卡，只播该首试听（单曲队列）。toPlayableTrack 带全部候选，
 * MusicService 自动容灾/直出试听。
 */
public class MusicUnifiedTrackAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    public interface Listener {
        void onTrackClick(List<MusicTrack> queue, int position);

        /** 仅试听卡「外部播放·需VPN」点按：出 YouTube/Spotify 免费版/Apple 选择；首页热歌不显。 */
        default void onExternalClick(MusicUnified.UnifiedTrack track) {
        }

        /** 长按「外部播放·需VPN」：直达 YouTube 搜索；默认无操作。 */
        default void onExternalLongClick(MusicUnified.UnifiedTrack track) {
        }

        /** 歌手名点击进歌手全部歌曲页；未开 setSingerClickable 时不触发。 */
        default void onSingerClick(String singer) {
        }
    }

    private static final int TYPE_TRACK = 0;
    private static final int TYPE_HERO = 1;

    private final Listener listener;
    private final List<MusicUnified.UnifiedTrack> items = new ArrayList<>();
    private boolean compactBadges;
    private boolean heroFirst;
    private boolean singerClickable;

    public MusicUnifiedTrackAdapter(Listener listener) {
        this.listener = listener;
    }

    /** 首页热歌榜紧凑模式：徽标行只显一个平台徽标（如 网易云/QQ音乐），不显时长。 */
    public void setCompactBadges(boolean compactBadges) {
        this.compactBadges = compactBadges;
    }

    /** 聚合搜索 C 大封面版：第一条首卡（同结构、封面略大），其余紧凑列表。 */
    public void setHeroFirst(boolean heroFirst) {
        this.heroFirst = heroFirst;
    }

    /** 歌手名可点进歌手页（搜索/歌手页开；首页热歌不开，避免下划线点了没反应）。 */
    public void setSingerClickable(boolean singerClickable) {
        this.singerClickable = singerClickable;
    }

    public void setItems(List<MusicUnified.UnifiedTrack> list) {
        items.clear();
        if (list != null) items.addAll(list);
        notifyDataSetChanged();
    }

    @Override
    public int getItemViewType(int position) {
        return heroFirst && position == 0 ? TYPE_HERO : TYPE_TRACK;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inflater = LayoutInflater.from(parent.getContext());
        if (viewType == TYPE_HERO) {
            return new HeroHolder(AdapterMusicUnifiedHeroBinding.inflate(inflater, parent, false));
        }
        return new Holder(AdapterMusicUnifiedTrackBinding.inflate(inflater, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        MusicUnified.UnifiedTrack item = items.get(position);
        if (holder instanceof HeroHolder) bindHero((HeroHolder) holder, item);
        else bindTrack((Holder) holder, item);
    }

    private void bindTrack(Holder holder, MusicUnified.UnifiedTrack item) {
        holder.binding.title.setText(item.name);
        bindSubtitle(holder.binding.subtitle, item);
        bindDuration(holder.binding.duration, item);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        bindBadges(holder.itemView, holder.binding.badges, item);
        holder.binding.badgeRow.setVisibility(holder.binding.badges.getVisibility() == View.VISIBLE
                || holder.binding.duration.getVisibility() == View.VISIBLE ? View.VISIBLE : View.GONE);
        bindPreviewActions(holder.binding.external, item);
        holder.itemView.setOnClickListener(view -> playFrom(holder));
    }

    private void bindHero(HeroHolder holder, MusicUnified.UnifiedTrack item) {
        holder.binding.title.setText(item.name);
        bindSubtitle(holder.binding.subtitle, item);
        bindDuration(holder.binding.duration, item);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        bindBadges(holder.itemView, holder.binding.badges, item);
        holder.binding.badgeRow.setVisibility(holder.binding.badges.getVisibility() == View.VISIBLE
                || holder.binding.duration.getVisibility() == View.VISIBLE ? View.VISIBLE : View.GONE);
        bindPreviewActions(holder.binding.external, item);
        holder.itemView.setOnClickListener(view -> playFrom(holder));
        holder.binding.play.setOnClickListener(view -> playFrom(holder));
    }

    /** 时长在徽标行尾；紧凑模式/无时长隐藏不占位。 */
    private void bindDuration(TextView duration, MusicUnified.UnifiedTrack item) {
        boolean show = !compactBadges && item.durationMs > 0;
        duration.setText(show ? MusicTrackAdapter.format(item.durationMs) : "");
        duration.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /** 副标题：歌手名（可点时逐个 span）+「 · 专辑」不可点后缀；来源名冒充歌手时不可点。 */
    private void bindSubtitle(TextView subtitle, MusicUnified.UnifiedTrack item) {
        String singer = item.singer == null ? "" : item.singer;
        String suffix = "";
        if (!TextUtils.isEmpty(item.album) && !item.album.equals(item.name)) {
            suffix = singer.isEmpty() ? item.album : " · " + item.album;
        }
        MusicSingerNames.apply(subtitle, singer, suffix, item.sourceLabels(),
                singerClickable ? listener::onSingerClick : null);
        subtitle.setVisibility(singer.isEmpty() && suffix.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /**
     * 「外部播放·需VPN」只在仅试听卡出现（底部一行右侧紧凑按钮）；
     * 可播卡/首页热歌隐藏不占位。点按出选择（YouTube/Spotify 免费版/Apple）、
     * 长按直达 YouTube，只开官方入口不抽流媒体。
     */
    private void bindPreviewActions(View external, MusicUnified.UnifiedTrack item) {
        boolean preview = !compactBadges && item.isPreviewOnly();
        external.setVisibility(preview ? View.VISIBLE : View.GONE);
        external.setOnClickListener(preview ? view -> listener.onExternalClick(item) : null);
        external.setOnLongClickListener(preview ? view -> {
            listener.onExternalLongClick(item);
            return true;
        } : null);
    }

    /**
     * 点歌组队列：可直接播放的歌只带可直接播放曲入队（试听卡不进队列，
     * 不会被自动连播到），定位换算到过滤后下标；仅试听卡单曲队列只播该首。
     * 首页热歌全是可播曲，过滤后与整表一致，行为不变。
     */
    private void playFrom(RecyclerView.ViewHolder holder) {
        int current = holder.getBindingAdapterPosition();
        if (current == RecyclerView.NO_POSITION || current >= items.size()) return;
        MusicUnified.UnifiedTrack clicked = items.get(current);
        List<MusicTrack> queue = new ArrayList<>();
        if (!clicked.isPlayable()) {
            queue.add(clicked.toPlayableTrack());
            listener.onTrackClick(queue, 0);
            return;
        }
        int position = 0;
        for (int i = 0; i < items.size(); i++) {
            MusicUnified.UnifiedTrack track = items.get(i);
            if (!track.isPlayable()) continue;
            if (i == current) position = queue.size();
            queue.add(track.toPlayableTrack());
        }
        listener.onTrackClick(queue, position);
    }

    private void bindBadges(View itemView, FlexboxLayout badges,
                            MusicUnified.UnifiedTrack item) {
        badges.removeAllViews();
        float density = itemView.getResources().getDisplayMetrics().density;
        List<String> labels = compactBadges ? compactBadgeLabels(item) : searchBadgeLabels(item);
        for (int i = 0; i < labels.size(); i++) {
            TextView badge = new TextView(itemView.getContext());
            badge.setText(labels.get(i));
            badge.setTextColor(0xFFFFFFFF);
            badge.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            // 主程序小标签字号（同歌单卡曲数徽标 11sp），一行横排不撑高卡片。
            badge.setTextSize(11);
            badge.setSingleLine(true);
            badge.setEllipsize(TextUtils.TruncateAt.END);
            // 来源徽标限宽省略，状态徽标与行尾时长不被挤掉（360dp 窄屏保一行）。
            badge.setMaxWidth((int) (104 * density));
            GradientDrawable bg = new GradientDrawable();
            // 首枚状态徽标（可播/仅试听）底色更实，与来源小标签区分；其余半透明黑底白字，
            // 浅/深壁纸上都可读，卡片底仍是透壁纸玻璃不硬编码。
            boolean status = !compactBadges && i == 0 && (item.isPlayable() || item.isPreviewOnly());
            bg.setColor(status ? 0xCC000000 : 0x66000000);
            bg.setCornerRadius(10 * density);
            badge.setBackground(bg);
            badge.setPadding((int) (8 * density), (int) (2 * density), (int) (8 * density), (int) (2 * density));
            ViewGroup.MarginLayoutParams params = new ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMarginEnd((int) (6 * density));
            badge.setLayoutParams(params);
            badges.addView(badge);
        }
        badges.setVisibility(labels.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** 紧凑徽标：只取最高音质候选的平台/来源名（如 网易云、QQ音乐、小酷）。 */
    static List<String> compactBadgeLabels(MusicUnified.UnifiedTrack item) {
        List<String> labels = new ArrayList<>();
        for (String label : item.sourceLabels()) {
            if (!TextUtils.isEmpty(label)) {
                labels.add(label);
                break;
            }
        }
        return labels;
    }

    /**
     * 聚合搜索徽标一行封顶两枚：首枚状态（可播·N源 / 仅试听30秒），
     * 次枚一枚来源——实际可播源优先（最高音质候选，如 易听 320K /
     * 洛雪·网易云 自动），无可播源（仅试听）才显 Apple 区合并标签
     * （如「Apple美区·港区」）。多源数量已在状态徽标 N源 里，不再逐源堆徽标。
     */
    static List<String> searchBadgeLabels(MusicUnified.UnifiedTrack item) {
        List<String> labels = new ArrayList<>();
        if (item.isPlayable()) labels.add("可播·" + item.playableSourceCount() + "源");
        else if (item.isPreviewOnly()) labels.add("仅试听30秒");
        List<String> sources = sourceBadgeLabels(item);
        if (!sources.isEmpty()) {
            labels.add(sources.get(0));
        } else {
            String apple = appleBadgeLabel(item);
            if (!apple.isEmpty()) labels.add(apple);
        }
        return labels;
    }

    /** Apple 区徽标合并一枚：首区全名，后续区去掉「Apple」前缀以「·」相连。 */
    static String appleBadgeLabel(MusicUnified.UnifiedTrack item) {
        StringBuilder builder = new StringBuilder();
        Set<String> seen = new LinkedHashSet<>();
        for (String label : item.appleLabels) {
            if (TextUtils.isEmpty(label) || !seen.add(label)) continue;
            if (builder.length() == 0) {
                builder.append(label);
            } else {
                builder.append('·').append(label.startsWith("Apple")
                        ? label.substring("Apple".length()) : label);
            }
        }
        return builder.toString();
    }

    /** 每源一个标签（同源只留最高音质候选，候选已按音质降序），洛雪标平台名；展示取首枚，见 searchBadgeLabels。 */
    static List<String> sourceBadgeLabels(MusicUnified.UnifiedTrack item) {
        List<String> labels = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (MusicUnified.Candidate candidate : item.candidates) {
            String label = candidate.sourceLabel == null ? "" : candidate.sourceLabel;
            if (label.isEmpty() || !seen.add(label)) continue;
            String quality = candidate.qualityLabel == null ? "" : candidate.qualityLabel;
            if ("lx".equals(candidate.kind)) {
                String suffix = quality.contains("未导入") ? "未导入" : "自动";
                labels.add("洛雪·" + label + " " + suffix);
            } else {
                labels.add(TextUtils.isEmpty(quality) ? label : label + " " + quality);
            }
        }
        return labels;
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicUnifiedTrackBinding binding;

        Holder(AdapterMusicUnifiedTrackBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }

    static class HeroHolder extends RecyclerView.ViewHolder {
        final AdapterMusicUnifiedHeroBinding binding;

        HeroHolder(AdapterMusicUnifiedHeroBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
