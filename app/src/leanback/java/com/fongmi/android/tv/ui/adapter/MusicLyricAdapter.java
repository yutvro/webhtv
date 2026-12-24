package com.fongmi.android.tv.ui.adapter;

import android.graphics.Color;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterMusicLyricBinding;
import com.fongmi.android.tv.music.bean.MusicLyric;
import com.fongmi.android.tv.ui.activity.MusicSheets;

import java.util.ArrayList;
import java.util.List;

/**
 * 浅色流光播放页右侧大字歌词：当前行放大加粗深黑，已唱部分深黑、未唱部分灰
 * （按行内进度扫光变色）+ 蓝色下划线；其他行灰字、离当前行越远越淡。
 * 字号/加粗/对齐/行距仍跟歌词样式设置；旧默认色与白色/近白存量色在浅底上映射为
 * 深墨/灰（否则看不见），用户选的粉色等可读色保留。
 */
public class MusicLyricAdapter extends RecyclerView.Adapter<MusicLyricAdapter.Holder> {

    // MusicSheets 旧默认色（紫高亮/深灰普通），未自定义时映射为浅色版深黑/灰。
    private static final int OLD_DEFAULT_HIGHLIGHT = 0xFF7C5CFF;
    private static final int OLD_DEFAULT_NORMAL = 0xFF55565E;
    private static final int INK = Color.parseColor("#14161A");
    private static final int UNSUNG = Color.parseColor("#8A8F9C");
    private static final int GRAY = Color.parseColor("#7C7F8C");

    private final List<MusicLyric> items = new ArrayList<>();
    private int current = -1;
    /** 当前行已唱比例 0~1，驱动扫光变色。 */
    private float sweep;
    private MusicSheets.LyricStyle style = MusicSheets.lyricStyle();

    /** 歌词样式 sheet 保存后调用，立即按新样式重绘。 */
    public void refreshStyle() {
        style = MusicSheets.lyricStyle();
        notifyDataSetChanged();
    }

    public void setItems(List<MusicLyric> list) {
        items.clear();
        if (list != null) items.addAll(list);
        current = -1;
        sweep = 0f;
        notifyDataSetChanged();
    }

    public int updatePosition(long positionMs) {
        int next = -1;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).timeMs <= positionMs) next = i;
            else break;
        }
        if (next != current) {
            int old = current;
            current = next;
            sweep = 0f;
            if (old >= 0) notifyItemChanged(old);
            if (current >= 0) notifyItemChanged(current);
        }
        return current;
    }

    /** 当前行已唱比例变化时只重绘当前行（扫光）。 */
    public void setSweep(float fraction) {
        float value = Math.max(0f, Math.min(1f, fraction));
        if (current < 0 || Math.abs(value - sweep) < 0.02f) return;
        sweep = value;
        notifyItemChanged(current);
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(AdapterMusicLyricBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        MusicLyric item = items.get(position);
        boolean active = position == current;
        int distance = current < 0 ? 2 : Math.abs(position - current);
        String text = item.text == null ? "" : item.text;
        // 大字化：样式字号基础上放大（默认当前 32sp / 其他 23sp）。
        holder.binding.text.setTextSize(active ? style.highlightSize + 8 : style.normalSize + 4);
        boolean bold = active || distance == 1 || (active ? style.highlightBold : style.normalBold);
        holder.binding.text.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        int highlight = readableOnLight(
                style.highlightColor == OLD_DEFAULT_HIGHLIGHT ? INK : style.highlightColor, INK);
        int normal = readableOnLight(
                style.normalColor == OLD_DEFAULT_NORMAL ? GRAY : style.normalColor, GRAY);
        if (active && text.length() > 1) {
            // 扫光：已唱部分深黑，未唱部分灰。
            int sung = Math.max(0, Math.min(text.length(), Math.round(text.length() * sweep)));
            SpannableString span = new SpannableString(text);
            if (sung > 0) span.setSpan(new ForegroundColorSpan(highlight), 0, sung, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (sung < text.length()) span.setSpan(new ForegroundColorSpan(UNSUNG), sung, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            holder.binding.text.setText(span);
        } else {
            holder.binding.text.setText(text);
            holder.binding.text.setTextColor(active ? highlight : normal);
        }
        holder.binding.text.setAlpha(active ? 1f : distance == 1 ? 0.9f : distance == 2 ? 0.65f : 0.45f);
        int gravity = style.align == 0 ? Gravity.START
                : style.align == 2 ? Gravity.END : Gravity.CENTER;
        holder.binding.text.setGravity(gravity);
        if (holder.itemView instanceof LinearLayout) ((LinearLayout) holder.itemView).setGravity(gravity);
        float density = holder.itemView.getResources().getDisplayMetrics().density;
        int densityPad = (int) (style.lineSpacing * density);
        holder.itemView.setPadding(holder.itemView.getPaddingLeft(), densityPad,
                holder.itemView.getPaddingRight(), densityPad);
        // 蓝色下划线只在当前行，宽度按文字实测（不超过行宽）。
        View underline = holder.binding.underline;
        if (active && !text.isEmpty()) {
            int textWidth = (int) holder.binding.text.getPaint().measureText(text);
            int maxWidth = holder.itemView.getWidth() > 0
                    ? holder.itemView.getWidth() - holder.itemView.getPaddingLeft() - holder.itemView.getPaddingRight()
                    : textWidth;
            // B3：扫光重绑每秒数次，宽度没变就不 setLayoutParams，避免反复 requestLayout 抖动。
            ViewGroup.LayoutParams params = underline.getLayoutParams();
            int width = Math.max(1, Math.min(textWidth, maxWidth));
            if (params.width != width) {
                params.width = width;
                underline.setLayoutParams(params);
            }
            underline.setVisibility(View.VISIBLE);
        } else {
            underline.setVisibility(View.GONE);
        }
    }

    /**
     * 白色/近白（各通道都亮且接近无彩，如存量的纯白、浅灰 #B8BCC9）在粉桃浅底上
     * 不可读，映射为 fallback；粉色等有彩可读色（通道差大）原样保留。
     */
    private static int readableOnLight(int color, int fallback) {
        int red = Color.red(color);
        int green = Color.green(color);
        int blue = Color.blue(color);
        int max = Math.max(red, Math.max(green, blue));
        int min = Math.min(red, Math.min(green, blue));
        return min >= 0xB0 && max - min <= 0x30 ? fallback : color;
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final AdapterMusicLyricBinding binding;

        Holder(AdapterMusicLyricBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
