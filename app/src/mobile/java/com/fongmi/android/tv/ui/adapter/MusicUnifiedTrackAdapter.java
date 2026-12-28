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
 * 热歌榜/统一搜索合并行（壁纸上玻璃卡）：同歌多源合并为一行，右侧徽标逐源标音质
 * （如 易听 320K / 洛雪·网易云 自动）。紧凑模式（首页热歌榜）只显一个平台徽标、不显时长。
 * 聚合搜索模式（heroFirst）：第一条大封面横卡（封面左、信息右、播放按钮醒目），
 * 其余紧凑列表；徽标首枚「可直接播放 · N源」或「仅试听30秒」，再跟各源/Apple 区标签
 * （合计封顶，见 searchBadgeLabels）。仅试听卡另显「外部播放·需VPN」+「分享」小按钮：
 * 外部播放点按出选择（YouTube/Spotify 免费版优先、Apple Music 官方页保留，
 * 限制标注见 MusicExternalPlay），长按直达 YouTube 搜索；分享 Apple 商店页链接。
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

        /** 仅试听卡分享按钮（分享 Apple 商店页）；首页热歌不显此按钮，默认无操作。 */
        default void onShareClick(MusicUnified.UnifiedTrack track) {
        }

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

    /** 搜索徽标上限（状态徽标之外）：紧凑行最多 3 枚其余，hero 大卡最多 5 枚，超出「+N」收尾。 */
    private static final int MAX_OTHER_BADGES = 3;
    private static final int MAX_HERO_OTHER_BADGES = 5;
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

    /** 首页热歌榜紧凑模式：右侧只显一个平台徽标（如 网易云/QQ音乐），不显时长。 */
    public void setCompactBadges(boolean compactBadges) {
        this.compactBadges = compactBadges;
    }

    /** 聚合搜索 C 大封面版：第一条大封面横卡，其余紧凑列表。 */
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
        holder.binding.duration.setText(!compactBadges && item.durationMs > 0
                ? MusicTrackAdapter.format(item.durationMs) : "");
        holder.binding.duration.setVisibility(compactBadges ? View.GONE : View.VISIBLE);
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        bindBadges(holder.itemView, holder.binding.badges, item, false);
        bindPreviewActions(null, holder.binding.share, holder.binding.external, item);
        holder.itemView.setOnClickListener(view -> playFrom(holder));
    }

    private void bindHero(HeroHolder holder, MusicUnified.UnifiedTrack item) {
        holder.binding.title.setText(item.name);
        bindSubtitle(holder.binding.subtitle, item);
        holder.binding.duration.setText(item.durationMs > 0
                ? MusicTrackAdapter.format(item.durationMs) : "");
        ImgUtil.load(item.name, item.cover, holder.binding.cover);
        bindBadges(holder.itemView, holder.binding.badges, item, true);
        bindPreviewActions(holder.binding.previewActions, holder.binding.share, holder.binding.external, item);
        holder.itemView.setOnClickListener(view -> playFrom(holder));
        holder.binding.play.setOnClickListener(view -> playFrom(holder));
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
     * 「外部播放·需VPN」+「分享」只在仅试听卡出现；可播卡/首页热歌不占位。
     * 外部播放点按出选择（YouTube/Spotify 免费版/Apple）、长按直达 YouTube，
     * 只开官方入口不抽流媒体；无 Apple 商店地址时分享隐藏，外部播放照常。
     */
    private void bindPreviewActions(View row, View share, View external, MusicUnified.UnifiedTrack item) {
        boolean preview = !compactBadges && item.isPreviewOnly();
        if (row != null) row.setVisibility(preview ? View.VISIBLE : View.GONE);
        boolean showShare = preview && !TextUtils.isEmpty(item.appleTrackUrl);
        share.setVisibility(showShare ? View.VISIBLE : View.GONE);
        share.setOnClickListener(showShare ? view -> listener.onShareClick(item) : null);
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
                            MusicUnified.UnifiedTrack item, boolean hero) {
        badges.removeAllViews();
        float density = itemView.getResources().getDisplayMetrics().density;
        // 紧凑模式单徽标自适应宽；搜索多徽标限宽换行，不挤压歌名；大卡徽标占满信息列。
        ViewGroup.LayoutParams badgesParams = badges.getLayoutParams();
        if (hero) {
            badgesParams.width = ViewGroup.LayoutParams.MATCH_PARENT;
        } else {
            badgesParams.width = compactBadges ? ViewGroup.LayoutParams.WRAP_CONTENT : (int) (168 * density);
        }
        badges.setLayoutParams(badgesParams);
        List<String> labels = compactBadges ? compactBadgeLabels(item) : searchBadgeLabels(item, hero);
        for (int i = 0; i < labels.size(); i++) {
            TextView badge = new TextView(itemView.getContext());
            badge.setText(labels.get(i));
            badge.setTextColor(0xFFFFFFFF);
            badge.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            badge.setTextSize(12);
            badge.setSingleLine(true);
            GradientDrawable bg = new GradientDrawable();
            // 首枚状态徽标（可播/仅试听）底色更实，与来源小标签区分；其余半透明黑底白字。
            boolean status = !compactBadges && i == 0;
            bg.setColor(status ? 0xCC000000 : 0x66000000);
            bg.setCornerRadius(14 * density);
            badge.setBackground(bg);
            badge.setPadding((int) (12 * density), (int) (5 * density), (int) (12 * density), (int) (5 * density));
            ViewGroup.MarginLayoutParams params = new ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (hero) params.setMarginEnd((int) (6 * density));
            else params.setMarginStart((int) (6 * density));
            params.topMargin = (int) (4 * density);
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
     * 聚合搜索徽标（合计封顶，紧凑行不被撑高）：首枚状态
     * （可直接播放 · N源 / 仅试听30秒），其余最多 3 枚（hero 大卡 5 枚），
     * 超出以「+N」收尾（N 为未展示的其余徽标数），即紧凑行至多 5 枚、
     * hero 至多 7 枚。Apple 三区合并为一枚（如「Apple美区·港区·中国区」）
     * 并预留展示位，不被国内源徽标挤掉；国内源按音质序展示、余下计入 +N。
     */
    static List<String> searchBadgeLabels(MusicUnified.UnifiedTrack item, boolean hero) {
        List<String> labels = new ArrayList<>();
        if (item.isPlayable()) labels.add("可直接播放 · " + item.playableSourceCount() + "源");
        else if (item.isPreviewOnly()) labels.add("仅试听30秒");
        List<String> sources = sourceBadgeLabels(item);
        String apple = appleBadgeLabel(item);
        int limit = hero ? MAX_HERO_OTHER_BADGES : MAX_OTHER_BADGES;
        int totalOthers = sources.size() + (apple.isEmpty() ? 0 : 1);
        int shownSources = Math.min(sources.size(), limit - (apple.isEmpty() ? 0 : 1));
        for (int i = 0; i < shownSources; i++) labels.add(sources.get(i));
        if (!apple.isEmpty()) labels.add(apple);
        int hidden = totalOthers - shownSources - (apple.isEmpty() ? 0 : 1);
        if (hidden > 0) labels.add("+" + hidden);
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

    /** 每源一个徽标（同源只留最高音质候选，候选已按音质降序），洛雪标平台名；封顶在 searchBadgeLabels。 */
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
