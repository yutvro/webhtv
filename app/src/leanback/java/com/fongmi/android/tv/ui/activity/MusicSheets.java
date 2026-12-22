package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.music.MusicPlayer;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.ui.custom.CustomNestedScrollView;
import com.fongmi.android.tv.utils.Notify;
import com.github.catvod.utils.Prefers;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * TV 版羊壳式音乐底部面板集合（leanback 独立副本）：播放列表 / 定时关闭 / 跳过片头片尾 / 歌词样式。
 * 全部列表项/按钮可聚焦（foreground 焦点框），上下移动、OK 选择、返回关闭面板；
 * 打开时焦点落到当前项（歌单当前歌 / 定时已选项 / 首个可聚焦项），焦点移动时面板自动滚动跟随。
 * 定时与各项设置存 Prefers；定时器为进程级静态 Handler，退出播放页不取消。
 */
public final class MusicSheets {

    // 面板/卡片/文字全部随主程序主题取色（Material 主题属性），不写死浅色。
    static int bg(android.content.Context context) {
        return themeColor(context, com.google.android.material.R.attr.colorSurfaceContainerHigh);
    }

    static int card(android.content.Context context) {
        return themeColor(context, com.google.android.material.R.attr.colorSurfaceContainer);
    }

    static int text(android.content.Context context) {
        return themeColor(context, com.google.android.material.R.attr.colorOnSurface);
    }

    static int sub(android.content.Context context) {
        return themeColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant);
    }

    static int accent(android.content.Context context) {
        return themeColor(context, com.google.android.material.R.attr.colorPrimary);
    }

    static int accentBg(android.content.Context context) {
        return themeColor(context, com.google.android.material.R.attr.colorPrimaryContainer);
    }

    static int onAccent(android.content.Context context) {
        return themeColor(context, com.google.android.material.R.attr.colorOnPrimary);
    }

    static int outline(android.content.Context context) {
        return themeColor(context, com.google.android.material.R.attr.colorOutlineVariant);
    }

    static int themeColor(android.content.Context context, int attr) {
        return com.google.android.material.color.MaterialColors.getColor(context, attr, 0xFF888888);
    }

    private MusicSheets() {
    }

    // ---------- 跳过片头片尾设置 ----------

    public static int skipIntroSec() {
        return Prefers.getInt("music_skip_intro", 0);
    }

    public static int skipOutroSec() {
        return Prefers.getInt("music_skip_outro", 0);
    }

    // ---------- 歌词样式设置 ----------

    public static final class LyricStyle {
        public int highlightColor;
        public int normalColor;
        public int highlightSize;
        public int normalSize;
        public int lineSpacing;
        public boolean highlightBold;
        public boolean normalBold;
        public boolean wordByWord;
        public int align; // 0 左 1 中 2 右
    }

    public static LyricStyle lyricStyle() {
        LyricStyle style = new LyricStyle();
        style.highlightColor = Prefers.getInt("music_lyric_hl_color", 0xFF0A84FF);
        style.normalColor = Prefers.getInt("music_lyric_color", 0xFF8A8F9E);
        style.highlightSize = Prefers.getInt("music_lyric_hl_size", 24);
        style.normalSize = Prefers.getInt("music_lyric_size", 19);
        style.lineSpacing = Prefers.getInt("music_lyric_spacing", 10);
        style.highlightBold = Prefers.getBoolean("music_lyric_hl_bold", true);
        style.normalBold = Prefers.getBoolean("music_lyric_bold", false);
        style.wordByWord = Prefers.getBoolean("music_lyric_word", false);
        style.align = Prefers.getInt("music_lyric_align", 1);
        return style;
    }

    private static void saveLyricStyle(LyricStyle style) {
        Prefers.put("music_lyric_hl_color", style.highlightColor);
        Prefers.put("music_lyric_color", style.normalColor);
        Prefers.put("music_lyric_hl_size", style.highlightSize);
        Prefers.put("music_lyric_size", style.normalSize);
        Prefers.put("music_lyric_spacing", style.lineSpacing);
        Prefers.put("music_lyric_hl_bold", style.highlightBold);
        Prefers.put("music_lyric_bold", style.normalBold);
        Prefers.put("music_lyric_word", style.wordByWord);
        Prefers.put("music_lyric_align", style.align);
    }

    // ---------- 定时关闭（进程级，退出播放页不取消） ----------

    private static final Handler TIMER_HANDLER = new Handler(Looper.getMainLooper());
    private static long timerEndAt;
    private static long timerTotalMs;
    private static boolean timerAfterCurrent;
    private static String timerTrackId = "";

    private static final Runnable TIMER_FIRE = () -> {
        timerEndAt = 0;
        timerAfterCurrent = false;
        if (MusicPlayer.isPlaying()) MusicPlayer.toggle();
        Notify.show("定时关闭：已暂停播放");
    };

    private static final Runnable TIMER_WATCH = new Runnable() {
        @Override
        public void run() {
            if (!timerAfterCurrent) return;
            MusicTrack current = MusicPlayer.current();
            if (current == null || !current.id.equals(timerTrackId)) {
                TIMER_FIRE.run();
                return;
            }
            TIMER_HANDLER.postDelayed(this, 2000);
        }
    };

    public static boolean timerActive() {
        return timerAfterCurrent || timerEndAt > System.currentTimeMillis();
    }

    public static long timerRemainMs() {
        return Math.max(0, timerEndAt - System.currentTimeMillis());
    }

    public static String timerLabel() {
        if (timerAfterCurrent) return "播完当前";
        if (!timerActive()) return "";
        long remain = timerRemainMs();
        long minutes = remain / 60000;
        long seconds = (remain % 60000) / 1000;
        return String.format(Locale.US, "%d:%02d", minutes, seconds);
    }

    public static void setTimerMinutes(int minutes) {
        cancelTimer();
        timerTotalMs = minutes * 60000L;
        timerEndAt = System.currentTimeMillis() + timerTotalMs;
        TIMER_HANDLER.postDelayed(TIMER_FIRE, timerTotalMs);
        Notify.show(minutes + " 分钟后暂停播放");
    }

    public static void setTimerAfterCurrent() {
        cancelTimer();
        MusicTrack current = MusicPlayer.current();
        timerTrackId = current == null ? "" : current.id;
        timerAfterCurrent = true;
        TIMER_HANDLER.postDelayed(TIMER_WATCH, 2000);
        Notify.show("播完当前曲目后暂停");
    }

    public static void cancelTimer() {
        TIMER_HANDLER.removeCallbacks(TIMER_FIRE);
        TIMER_HANDLER.removeCallbacks(TIMER_WATCH);
        timerEndAt = 0;
        timerAfterCurrent = false;
    }

    // ---------- 专业音效（均衡器/响度增强） ----------

    private static Equalizer equalizer;
    private static LoudnessEnhancer loudness;
    private static boolean effectsTried;

    public static final String[] EFFECT_PRESETS = {"原声", "流行", "摇滚", "古典", "低音增强", "人声", "爵士"};
    // 5 段均衡器预设（-1..1 比例，低频到高频）
    private static final float[][] PRESET_BANDS = {
            {0f, 0f, 0f, 0f, 0f},
            {0.4f, 0.2f, 0.1f, 0.3f, 0.5f},
            {0.6f, 0.1f, -0.2f, 0.3f, 0.6f},
            {0.3f, 0.2f, 0.1f, 0.2f, 0.4f},
            {0.9f, 0.5f, 0f, 0f, 0.1f},
            {-0.2f, 0.2f, 0.6f, 0.5f, 0.2f},
            {0.4f, 0.3f, 0.1f, 0.2f, 0.5f},
    };

    public static boolean effectsEnabled() {
        return Prefers.getBoolean("music_fx_enabled", false);
    }

    public static int effectPreset() {
        return Prefers.getInt("music_fx_preset", 0);
    }

    public static int loudnessDb() {
        return Prefers.getInt("music_fx_loudness", 0);
    }

    /** 尝试把均衡器/响度增强挂到全局音频会话；设备不支持时静默，设置仍保存。返回是否可用。 */
    public static synchronized boolean applyEffects() {
        if (!effectsTried) {
            effectsTried = true;
            try {
                equalizer = new Equalizer(0, 0);
            } catch (Exception ignored) {
                equalizer = null;
            }
            try {
                loudness = new LoudnessEnhancer(0);
            } catch (Exception ignored) {
                loudness = null;
            }
        }
        boolean enabled = effectsEnabled();
        try {
            if (equalizer != null) {
                equalizer.setEnabled(enabled);
                if (enabled) applyBands();
            }
        } catch (Exception ignored) {
        }
        try {
            if (loudness != null) {
                loudness.setTargetGain(enabled ? loudnessDb() * 100 : 0);
                loudness.setEnabled(enabled && loudnessDb() != 0);
            }
        } catch (Exception ignored) {
        }
        return equalizer != null || loudness != null;
    }

    private static void applyBands() {
        short bands = equalizer.getNumberOfBands();
        short[] range = equalizer.getBandLevelRange();
        float[] preset = PRESET_BANDS[Math.max(0, Math.min(effectPreset(), PRESET_BANDS.length - 1))];
        for (short i = 0; i < bands; i++) {
            float ratio = Prefers.getFloat("music_fx_band_" + i, preset[Math.min(i, preset.length - 1)]);
            short level = (short) Math.round(ratio * (ratio >= 0 ? range[1] : -range[0]));
            equalizer.setBandLevel(i, level);
        }
    }

    // ---------- 通用 UI 小件 ----------

    static int dp(Context context, float value) {
        return (int) (value * context.getResources().getDisplayMetrics().density + 0.5f);
    }

    static TextView text(Context context, String value, int color, float size, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(size);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static LinearLayout row(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    static GradientDrawable rounded(int color, float radiusDp, Context context) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radiusDp));
        return drawable;
    }

    /** TV：让程序化创建的项/按钮可聚焦，焦点框作 foreground 叠加，不改原背景。 */
    /** 面板滑杆随主题：primary 进度/滑块，surfaceVariant 轨道。 */
    static void tintSeekBar(SeekBar bar) {
        bar.setProgressTintList(ColorStateList.valueOf(accent(bar.getContext())));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(
                themeColor(bar.getContext(), com.google.android.material.R.attr.colorSurfaceVariant)));
        bar.setThumbTintList(ColorStateList.valueOf(accent(bar.getContext())));
    }

    static void makeFocusable(View view) {
        view.setFocusable(true);
        view.setForeground(view.getContext().getDrawable(R.drawable.selector_music_player_focus));
    }

    /** 深度优先找第一个可聚焦子项（面板打开时的默认焦点）。 */
    private static View firstFocusable(View view) {
        if (view.isFocusable() && view.getVisibility() == View.VISIBLE) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = firstFocusable(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    /** 面板打开前的活动焦点（打开它的按钮），关闭时回焦到它。 */
    private static View captureOpener(Activity activity) {
        View focus = activity.getCurrentFocus();
        return focus != null && focus.isShown() && focus.isFocusable() ? focus : null;
    }

    private static void restoreFocus(Activity activity, View opener) {
        if (opener == null || activity.isFinishing() || activity.isDestroyed()) return;
        opener.post(() -> {
            if (opener.isShown() && opener.isFocusable()) opener.requestFocus();
        });
    }

    private static int ensureId(View view) {
        if (view.getId() == View.NO_ID) view.setId(View.generateViewId());
        return view.getId();
    }

    /** 显式四向焦点（传自身即该方向自锁，不靠几何猜测）。 */
    private static void wire(View view, View left, View right, View up, View down) {
        view.setNextFocusLeftId(ensureId(left));
        view.setNextFocusRightId(ensureId(right));
        view.setNextFocusUpId(ensureId(up));
        view.setNextFocusDownId(ensureId(down));
    }

    /** 单列面板显式上下链：首项上自锁、末项下自锁、左右自锁。 */
    private static void wireVertical(List<View> views) {
        for (int i = 0; i < views.size(); i++) {
            View view = views.get(i);
            wire(view, view, view,
                    i == 0 ? view : views.get(i - 1),
                    i == views.size() - 1 ? view : views.get(i + 1));
        }
    }

    static BottomSheetDialog sheet(Activity activity, View content) {
        return sheet(activity, content, null);
    }

    static BottomSheetDialog sheet(Activity activity, View content, View initialFocus) {
        View opener = captureOpener(activity);
        BottomSheetDialog dialog = new BottomSheetDialog(activity);
        dialog.setOnDismissListener(d -> restoreFocus(activity, opener));
        // TV 面板限高 88% 屏高，内容超高时靠焦点移动滚动（双向），面板本身不拖拽。
        CustomNestedScrollView scroll = new CustomNestedScrollView(activity);
        scroll.setBackgroundResource(R.drawable.shape_music_sheet_bg);
        scroll.setFillViewport(true);
        scroll.setFocusable(false);
        scroll.setMaxHeight(activity.getResources().getDisplayMetrics().heightPixels * 88 / 100);
        scroll.addView(content);
        dialog.setContentView(scroll);
        dialog.setOnShowListener(d -> {
            FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet != null) {
                sheet.setBackgroundColor(Color.TRANSPARENT);
                BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
                behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
                behavior.setSkipCollapsed(true);
                behavior.setDraggable(false);
            }
            View target = initialFocus != null ? initialFocus : firstFocusable(content);
            if (target != null) target.post(() -> target.requestFocus());
        });
        dialog.show();
        return dialog;
    }

    static LinearLayout sheetRoot(Activity activity) {
        LinearLayout root = column(activity);
        root.setPadding(dp(activity, 36), dp(activity, 22), dp(activity, 36), dp(activity, 28));
        return root;
    }

    static TextView chip(Activity activity, String label, boolean selected, View.OnClickListener click) {
        TextView chip = text(activity, label, selected ? onAccent(activity) : text(activity), 14, selected);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8));
        chip.setBackground(rounded(selected ? accent(activity) : card(activity), 18, activity));
        makeFocusable(chip);
        chip.setOnClickListener(click);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMarginEnd(dp(activity, 10));
        chip.setLayoutParams(params);
        return chip;
    }

    static View divider(Activity activity) {
        View view = new View(activity);
        view.setBackgroundColor(outline(activity));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        params.topMargin = dp(activity, 10);
        params.bottomMargin = dp(activity, 10);
        view.setLayoutParams(params);
        return view;
    }

    // ---------- 播放列表 sheet ----------

    public static void showQueue(Activity activity) {
        View opener = captureOpener(activity);
        List<MusicTrack> queue = MusicPlayer.queue();
        int current = MusicPlayer.index();
        final boolean[] reversed = {Prefers.getBoolean("music_queue_reversed", false)};

        LinearLayout root = sheetRoot(activity);
        LinearLayout header = row(activity);
        TextView title = text(activity, "播放列表 (" + queue.size() + ")", text(activity), 20, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView sort = text(activity, "", accent(activity), 15, false);
        makeFocusable(sort);
        ensureId(sort);
        sort.setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6));
        header.addView(title);
        header.addView(sort);
        root.addView(header);

        LinearLayout list = column(activity);
        root.addView(list);

        // 歌单面板不用通用 sheet()：普通 ScrollView + 可拖拽 BottomSheet 时，下滑手势被
        // BottomSheetBehavior 的拖拽拦截（收起/关闭面板），列表只能上滑看后面、滑不回前面；
        // 且通用 sheet 不限高，内容比屏幕高时滚动范围也不确定。这里改用有界高度的
        // NestedScrollView 承载全量列表，并锁定面板拖拽，让上下手势都只滚动列表本身，
        // 关闭走点面板外 / 返回键。全量渲染（不再 30 首分页）才能连续双向滚动到任意一首。
        CustomNestedScrollView scroll = new CustomNestedScrollView(activity);
        scroll.setBackgroundResource(R.drawable.shape_music_sheet_bg);
        scroll.setFillViewport(true);
        scroll.setFocusable(false);
        scroll.setMaxHeight(activity.getResources().getDisplayMetrics().heightPixels * 88 / 100);
        scroll.addView(root);

        final BottomSheetDialog[] holder = new BottomSheetDialog[1];
        final View[] activeItem = new View[1];
        final View[] firstItem = new View[1];
        Runnable render = new Runnable() {
            @Override
            public void run() {
                sort.setText(reversed[0] ? "↓ 倒序" : "↑ 正序");
                list.removeAllViews();
                activeItem[0] = null;
                firstItem[0] = null;
                if (queue.isEmpty()) {
                    list.addView(text(activity, "播放列表为空", sub(activity), 15, false));
                    wire(sort, sort, sort, sort, sort);
                    return;
                }
                List<View> items = new ArrayList<>();
                for (int i = 0; i < queue.size(); i++) {
                    int index = reversed[0] ? queue.size() - 1 - i : i;
                    MusicTrack track = queue.get(index);
                    boolean active = index == current;
                    LinearLayout item = row(activity);
                    item.setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12));
                    if (active) {
                        item.setBackground(rounded(accentBg(activity), 12, activity));
                        activeItem[0] = item;
                    }
                    TextView number = text(activity, String.valueOf(index + 1), active ? accent(activity) : sub(activity), 15, active);
                    number.setGravity(Gravity.CENTER);
                    number.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 36), ViewGroup.LayoutParams.WRAP_CONTENT));
                    item.addView(number);
                    LinearLayout texts = column(activity);
                    texts.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                    TextView name = text(activity, track.name, active ? accent(activity) : text(activity), 16, active);
                    name.setMaxLines(1);
                    name.setEllipsize(TextUtils.TruncateAt.END);
                    texts.addView(name);
                    if (!TextUtils.isEmpty(track.singer)) {
                        TextView singer = text(activity, track.singer, sub(activity), 13, false);
                        singer.setMaxLines(1);
                        singer.setEllipsize(TextUtils.TruncateAt.END);
                        texts.addView(singer);
                    }
                    item.addView(texts);
                    if (active) {
                        ImageView eq = new ImageView(activity);
                        eq.setImageResource(R.drawable.ic_music_eq);
                        eq.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)));
                        item.addView(eq);
                    }
                    makeFocusable(item);
                    ensureId(item);
                    items.add(item);
                    item.setOnClickListener(view -> {
                        MusicPlayer.playAt(index);
                        if (holder[0] != null) holder[0].dismiss();
                    });
                    list.addView(item);
                }
                firstItem[0] = items.get(0);
                // 显式链：正/倒序 <-> 首项 <-> ... <-> 末项，左右自锁、两端自锁；
                // 焦点移动时 NestedScrollView 自动滚动跟随，上下都能滚到头。
                wire(sort, sort, sort, sort, items.get(0));
                for (int i = 0; i < items.size(); i++) {
                    View item = items.get(i);
                    wire(item, item, item,
                            i == 0 ? sort : items.get(i - 1),
                            i == items.size() - 1 ? item : items.get(i + 1));
                }
            }
        };
        sort.setOnClickListener(view -> {
            reversed[0] = !reversed[0];
            Prefers.put("music_queue_reversed", reversed[0]);
            render.run();
            focusAfterQueueSort(scroll, list, activeItem, firstItem, sort);
        });
        render.run();

        BottomSheetDialog dialog = new BottomSheetDialog(activity);
        dialog.setOnDismissListener(d -> restoreFocus(activity, opener));
        dialog.setContentView(scroll);
        dialog.setOnShowListener(d -> {
            FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet == null) return;
            BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
            behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
            behavior.setSkipCollapsed(true);
            behavior.setDraggable(false);
        });
        holder[0] = dialog;
        dialog.show();
        scrollQueueToCurrent(scroll, list, activeItem);
        // TV 打开歌单焦点直接落到当前歌（无当前歌落正/倒序），上下滚动、OK 播放、返回关闭。
        View target = activeItem[0] != null ? activeItem[0] : sort;
        target.post(() -> target.requestFocus());
    }

    /** 打开歌单（或切换正/倒序）后定位到当前播放行：等首帧布局完成再滚，避免 getTop() 还是 0。 */
    private static void scrollQueueToCurrent(CustomNestedScrollView scroll, LinearLayout list, View[] activeItem) {
        if (activeItem[0] == null) return;
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                scroll.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                View item = activeItem[0];
                if (item == null) return;
                int target = list.getTop() + item.getTop() - scroll.getHeight() / 3;
                scroll.scrollTo(0, Math.max(0, target));
            }
        });
    }

    /**
     * 切正/倒序后把焦点从排序按钮移到当前歌行：长歌单滚动定位到当前行时，
     * header 里的排序按钮已被滚出屏幕，焦点留在它上面就看不见蓝圈、上下键也像没反应。
     * 无当前歌落首项并滚回顶部（首项可见），空单才回排序按钮。等重排后首帧布局再滚+落焦，
     * 否则 getTop() 还是旧值；落焦后上下链由 render 里重接的显式链走，两端自锁不丢焦。
     */
    private static void focusAfterQueueSort(CustomNestedScrollView scroll, LinearLayout list,
                                            View[] activeItem, View[] firstItem, View sort) {
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                scroll.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                View target = activeItem[0] != null ? activeItem[0]
                        : firstItem[0] != null ? firstItem[0] : sort;
                if (activeItem[0] != null) {
                    int top = list.getTop() + activeItem[0].getTop() - scroll.getHeight() / 3;
                    scroll.scrollTo(0, Math.max(0, top));
                } else {
                    scroll.scrollTo(0, 0);
                }
                target.requestFocus();
            }
        });
    }

    // ---------- 定时关闭 sheet ----------

    public static void showTimer(Activity activity, Runnable onChange) {
        LinearLayout root = sheetRoot(activity);
        LinearLayout header = row(activity);
        ImageView moon = new ImageView(activity);
        moon.setImageResource(R.drawable.ic_music_moon);
        moon.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 26), dp(activity, 26)));
        header.addView(moon);
        TextView title = text(activity, "定时关闭", text(activity), 20, true);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        titleParams.setMarginStart(dp(activity, 10));
        title.setLayoutParams(titleParams);
        header.addView(title);
        root.addView(header);

        if (timerActive()) {
            LinearLayout remain = column(activity);
            remain.setBackground(rounded(card(activity), 14, activity));
            remain.setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 14));
            LinearLayout.LayoutParams remainParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            remainParams.topMargin = dp(activity, 16);
            remain.setLayoutParams(remainParams);
            remain.addView(text(activity, timerAfterCurrent ? "将在播完当前曲目后暂停" : "剩余 " + timerLabel(), accent(activity), 16, true));
            if (!timerAfterCurrent && timerTotalMs > 0) {
                ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(1000);
                bar.setProgressTintList(ColorStateList.valueOf(accent(activity)));
                bar.setProgressBackgroundTintList(ColorStateList.valueOf(
                        themeColor(activity, com.google.android.material.R.attr.colorSurfaceVariant)));
                bar.setProgress((int) Math.min(1000, timerRemainMs() * 1000 / timerTotalMs));
                LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 6));
                barParams.topMargin = dp(activity, 10);
                bar.setLayoutParams(barParams);
                remain.addView(bar);
            }
            root.addView(remain);
        }

        final BottomSheetDialog[] holder = new BottomSheetDialog[1];
        final View[] initialFocus = new View[1];
        List<View> chain = new ArrayList<>();
        String[] labels = {"播完当前曲目", "10 分钟", "15 分钟", "20 分钟", "30 分钟", "45 分钟", "60 分钟", "90 分钟", "自定义时间"};
        int[] minutes = {0, 10, 15, 20, 30, 45, 60, 90, -1};
        for (int i = 0; i < labels.length; i++) {
            final int value = minutes[i];
            LinearLayout item = row(activity);
            item.setPadding(dp(activity, 12), dp(activity, 15), dp(activity, 12), dp(activity, 15));
            TextView label = text(activity, labels[i], text(activity), 16, false);
            label.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            item.addView(label);
            boolean selected = value == 0 ? timerAfterCurrent
                    : value > 0 && timerActive() && !timerAfterCurrent
                    && Math.abs(timerTotalMs - value * 60000L) < 1000;
            if (selected) {
                item.setBackground(rounded(accentBg(activity), 12, activity));
                label.setTextColor(accent(activity));
                label.setTypeface(Typeface.DEFAULT_BOLD);
                ImageView check = new ImageView(activity);
                check.setImageResource(R.drawable.ic_music_check);
                check.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)));
                item.addView(check);
                initialFocus[0] = item;
            }
            if (initialFocus[0] == null) initialFocus[0] = item;
            makeFocusable(item);
            item.setOnClickListener(view -> {
                if (holder[0] != null) holder[0].dismiss();
                if (value == 0) {
                    setTimerAfterCurrent();
                    if (onChange != null) onChange.run();
                } else if (value > 0) {
                    setTimerMinutes(value);
                    if (onChange != null) onChange.run();
                } else {
                    showCustomTimer(activity, onChange);
                }
            });
            chain.add(item);
            root.addView(item);
            if (i < labels.length - 1) root.addView(divider(activity));
        }

        TextView cancel = text(activity, "× 取消定时", themeColor(activity, com.google.android.material.R.attr.colorError), 16, true);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(0, dp(activity, 18), 0, dp(activity, 6));
        makeFocusable(cancel);
        cancel.setOnClickListener(view -> {
            cancelTimer();
            Notify.show("定时关闭已取消");
            if (holder[0] != null) holder[0].dismiss();
            if (onChange != null) onChange.run();
        });
        root.addView(cancel);
        chain.add(cancel);
        wireVertical(chain);
        holder[0] = sheet(activity, root, initialFocus[0]);
    }

    private static void showCustomTimer(Activity activity, Runnable onChange) {
        View opener = captureOpener(activity);
        EditText input = new EditText(activity);
        input.setHint("输入分钟数");
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setTextColor(text(activity));
        input.setHintTextColor(sub(activity));
        input.setBackground(rounded(card(activity), 14, activity));
        int padding = dp(activity, 16);
        input.setPadding(padding, padding, padding, padding);
        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle("自定义定时")
                .setView(input)
                .setPositiveButton("确定", (d, which) -> {
                    try {
                        int minutes = Integer.parseInt(input.getText().toString().trim());
                        if (minutes <= 0) throw new NumberFormatException();
                        setTimerMinutes(minutes);
                        if (onChange != null) onChange.run();
                    } catch (Exception e) {
                        Notify.show("请输入有效的分钟数");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
        dialog.setOnDismissListener(d -> restoreFocus(activity, opener));
    }

    // ---------- 跳过片头片尾 sheet ----------

    public static void showSkip(Activity activity) {
        final int[] intro = {skipIntroSec()};
        final int[] outro = {skipOutroSec()};
        LinearLayout root = sheetRoot(activity);
        LinearLayout header = row(activity);
        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_music_scissors);
        icon.setColorFilter(text(activity));
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 26), dp(activity, 26)));
        header.addView(icon);
        TextView title = text(activity, "跳过片头片尾", text(activity), 20, true);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        titleParams.setMarginStart(dp(activity, 10));
        title.setLayoutParams(titleParams);
        header.addView(title);
        root.addView(header);
        TextView desc = text(activity, "新歌自动跳过片头，进入片尾区间自动切下一首", sub(activity), 14, false);
        desc.setPadding(0, dp(activity, 8), 0, dp(activity, 16));
        root.addView(desc);

        TextView[] valueLabels = new TextView[2];
        SeekBar[] bars = new SeekBar[2];
        String[] names = {"片头", "片尾"};
        int[][] values = {intro, outro};
        for (int i = 0; i < 2; i++) {
            final int index = i;
            LinearLayout labelRow = row(activity);
            TextView name = text(activity, names[i], text(activity), 16, false);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            valueLabels[i] = text(activity, skipText(values[i][0]), accent(activity), 15, true);
            labelRow.addView(name);
            labelRow.addView(valueLabels[i]);
            root.addView(labelRow);
            bars[i] = new SeekBar(activity);
            tintSeekBar(bars[i]);
            // 必须走 makeFocusable 拿蓝圈 foreground，只 setFocusable 焦点落在滑杆上也看不见。
            makeFocusable(bars[i]);
            bars[i].setMax(60);
            bars[i].setProgress(values[i][0]);
            bars[i].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    values[index][0] = progress;
                    valueLabels[index].setText(skipText(progress));
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                }
            });
            root.addView(bars[i]);
        }

        LinearLayout chips = row(activity);
        chips.setPadding(0, dp(activity, 14), 0, dp(activity, 6));
        TextView[] chipViews = {
                chip(activity, "片头15s", false, view -> setSkip(bars, valueLabels, values, 0, 15)),
                chip(activity, "片头30s", false, view -> setSkip(bars, valueLabels, values, 0, 30)),
                chip(activity, "片尾10s", false, view -> setSkip(bars, valueLabels, values, 1, 10)),
                chip(activity, "片尾20s", false, view -> setSkip(bars, valueLabels, values, 1, 20))};
        for (TextView chipView : chipViews) chips.addView(chipView);
        root.addView(chips);

        final BottomSheetDialog[] holder = new BottomSheetDialog[1];
        LinearLayout actions = row(activity);
        actions.setPadding(0, dp(activity, 16), 0, 0);
        TextView clear = text(activity, "清除", sub(activity), 16, false);
        clear.setGravity(Gravity.CENTER);
        clear.setBackground(rounded(card(activity), 14, activity));
        clear.setPadding(0, dp(activity, 14), 0, dp(activity, 14));
        clear.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        makeFocusable(clear);
        clear.setOnClickListener(view -> {
            setSkip(bars, valueLabels, values, 0, 0);
            setSkip(bars, valueLabels, values, 1, 0);
        });
        TextView save = text(activity, "保存", onAccent(activity), 16, true);
        save.setGravity(Gravity.CENTER);
        save.setBackground(rounded(accent(activity), 14, activity));
        save.setPadding(0, dp(activity, 14), 0, dp(activity, 14));
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        saveParams.setMarginStart(dp(activity, 12));
        save.setLayoutParams(saveParams);
        makeFocusable(save);
        save.setOnClickListener(view -> {
            Prefers.put("music_skip_intro", intro[0]);
            Prefers.put("music_skip_outro", outro[0]);
            Notify.show(intro[0] == 0 && outro[0] == 0 ? "已关闭跳过片头片尾"
                    : "已保存：片头 " + intro[0] + "s，片尾 " + outro[0] + "s");
            if (holder[0] != null) holder[0].dismiss();
        });
        actions.addView(clear);
        actions.addView(save);
        root.addView(actions);
        // 显式链：片头滑杆 <-> 片尾滑杆 <-> 快捷胶囊行 <-> 清除/保存；
        // 滑杆左右调秒数（SeekBar 自带），上下离开不被吞。
        wire(bars[0], bars[0], bars[0], bars[0], bars[1]);
        wire(bars[1], bars[1], bars[1], bars[0], chipViews[0]);
        for (int i = 0; i < chipViews.length; i++) {
            wire(chipViews[i],
                    i == 0 ? chipViews[i] : chipViews[i - 1],
                    i == chipViews.length - 1 ? chipViews[i] : chipViews[i + 1],
                    bars[1], i < 2 ? clear : save);
        }
        wire(clear, clear, save, chipViews[0], clear);
        wire(save, clear, save, chipViews[chipViews.length - 1], save);
        holder[0] = sheet(activity, root, bars[0]);
    }

    private static String skipText(int seconds) {
        return seconds <= 0 ? "关闭" : seconds + " 秒";
    }

    private static void setSkip(SeekBar[] bars, TextView[] labels, int[][] values, int index, int seconds) {
        values[index][0] = seconds;
        bars[index].setProgress(seconds);
        labels[index].setText(skipText(seconds));
    }

    // ---------- 歌词样式 sheet ----------

    private static final int[] LYRIC_COLORS = {
            0xFF0A84FF, 0xFF4DA3FF, 0xFF2ECC71, 0xFFFFB84D, 0xFFFF5A7A,
            0xFFFFFFFF, 0xFFB8BCC9, 0xFF55565E, 0xFF22242A, 0xFF00C2C7};

    public static void showLyricStyle(Activity activity, Runnable onApply) {
        final LyricStyle style = lyricStyle();
        LinearLayout root = sheetRoot(activity);
        root.addView(text(activity, "歌词样式", text(activity), 20, true));

        root.addView(sectionLabel(activity, "高亮颜色"));
        LinearLayout highlightRow = colorRow(activity, style.highlightColor, color -> {
            style.highlightColor = color;
            saveLyricStyle(style);
            if (onApply != null) onApply.run();
        });
        root.addView(highlightRow);
        root.addView(sectionLabel(activity, "非高亮颜色"));
        LinearLayout normalRow = colorRow(activity, style.normalColor, color -> {
            style.normalColor = color;
            saveLyricStyle(style);
            if (onApply != null) onApply.run();
        });
        root.addView(normalRow);

        LinearLayout highlightSizeRow = sliderRow(activity, "高亮字号", style.highlightSize, 14, 28, value -> {
            style.highlightSize = value;
            saveLyricStyle(style);
            if (onApply != null) onApply.run();
        });
        root.addView(highlightSizeRow);
        LinearLayout normalSizeRow = sliderRow(activity, "非高亮字号", style.normalSize, 12, 24, value -> {
            style.normalSize = value;
            saveLyricStyle(style);
            if (onApply != null) onApply.run();
        });
        root.addView(normalSizeRow);
        LinearLayout spacingRow = sliderRow(activity, "行间距", style.lineSpacing, 0, 24, value -> {
            style.lineSpacing = value;
            saveLyricStyle(style);
            if (onApply != null) onApply.run();
        });
        root.addView(spacingRow);

        LinearLayout highlightBoldRow = switchRow(activity, "高亮加粗", style.highlightBold, checked -> {
            style.highlightBold = checked;
            saveLyricStyle(style);
            if (onApply != null) onApply.run();
        });
        root.addView(highlightBoldRow);
        LinearLayout normalBoldRow = switchRow(activity, "非高亮加粗", style.normalBold, checked -> {
            style.normalBold = checked;
            saveLyricStyle(style);
            if (onApply != null) onApply.run();
        });
        root.addView(normalBoldRow);
        LinearLayout wordRow = switchRow(activity, "逐字渲染", style.wordByWord, checked -> {
            style.wordByWord = checked;
            saveLyricStyle(style);
            if (onApply != null) onApply.run();
        });
        root.addView(wordRow);

        root.addView(sectionLabel(activity, "对齐方式"));
        LinearLayout aligns = row(activity);
        String[] alignLabels = {"左对齐", "居中", "右对齐"};
        for (int i = 0; i < alignLabels.length; i++) {
            final int align = i;
            aligns.addView(chip(activity, alignLabels[i], style.align == i, view -> {
                style.align = align;
                saveLyricStyle(style);
                if (onApply != null) onApply.run();
                // 刷新选中态：重开 sheet 太闪，手动改 chip 背景。
                for (int j = 0; j < aligns.getChildCount(); j++) {
                    TextView chipView = (TextView) aligns.getChildAt(j);
                    boolean selected = j == align;
                    chipView.setBackground(rounded(selected ? accent(activity) : card(activity), 18, activity));
                    chipView.setTextColor(selected ? onAccent(activity) : text(activity));
                }
            }));
        }
        root.addView(aligns);

        final BottomSheetDialog[] holder = new BottomSheetDialog[1];
        TextView reset = text(activity, "恢复默认", accent(activity), 16, true);
        reset.setGravity(Gravity.CENTER);
        reset.setPadding(0, dp(activity, 22), 0, dp(activity, 4));
        makeFocusable(reset);
        reset.setOnClickListener(view -> {
            String[] keys = {"music_lyric_hl_color", "music_lyric_color", "music_lyric_hl_size", "music_lyric_size",
                    "music_lyric_spacing", "music_lyric_hl_bold", "music_lyric_bold", "music_lyric_word", "music_lyric_align"};
            for (String key : keys) Prefers.remove(key);
            if (onApply != null) onApply.run();
            Notify.show("歌词样式已恢复默认");
            if (holder[0] != null) holder[0].dismiss();
        });
        root.addView(reset);
        // 显式链：高亮色点行 <-> 非高亮色点行（同列对位）<-> 三滑杆 <-> 三开关
        // <-> 对齐胶囊 <-> 恢复默认；滑杆左右调值、开关 OK 切换，上下离开不被吞。
        View[] sliders = {highlightSizeRow.getChildAt(1), normalSizeRow.getChildAt(1), spacingRow.getChildAt(1)};
        View[] switches = {highlightBoldRow.getChildAt(1), normalBoldRow.getChildAt(1), wordRow.getChildAt(1)};
        for (int i = 0; i < highlightRow.getChildCount(); i++) {
            View dot = highlightRow.getChildAt(i);
            View below = normalRow.getChildAt(Math.min(i, normalRow.getChildCount() - 1));
            wire(dot,
                    i == 0 ? dot : highlightRow.getChildAt(i - 1),
                    i == highlightRow.getChildCount() - 1 ? dot : highlightRow.getChildAt(i + 1),
                    dot, below);
        }
        for (int i = 0; i < normalRow.getChildCount(); i++) {
            View dot = normalRow.getChildAt(i);
            View above = highlightRow.getChildAt(Math.min(i, highlightRow.getChildCount() - 1));
            wire(dot,
                    i == 0 ? dot : normalRow.getChildAt(i - 1),
                    i == normalRow.getChildCount() - 1 ? dot : normalRow.getChildAt(i + 1),
                    above, sliders[0]);
        }
        for (int i = 0; i < sliders.length; i++) {
            wire(sliders[i], sliders[i], sliders[i],
                    i == 0 ? normalRow.getChildAt(0) : sliders[i - 1],
                    i == sliders.length - 1 ? switches[0] : sliders[i + 1]);
        }
        for (int i = 0; i < switches.length; i++) {
            wire(switches[i], switches[i], switches[i],
                    i == 0 ? sliders[sliders.length - 1] : switches[i - 1],
                    i == switches.length - 1 ? aligns.getChildAt(0) : switches[i + 1]);
        }
        for (int i = 0; i < aligns.getChildCount(); i++) {
            View chipView = aligns.getChildAt(i);
            wire(chipView,
                    i == 0 ? chipView : aligns.getChildAt(i - 1),
                    i == aligns.getChildCount() - 1 ? chipView : aligns.getChildAt(i + 1),
                    switches[switches.length - 1], reset);
        }
        wire(reset, reset, reset, aligns.getChildAt(0), reset);
        holder[0] = sheet(activity, root, highlightRow.getChildAt(0));
    }

    private interface IntCallback {
        void run(int value);
    }

    private interface BoolCallback {
        void run(boolean value);
    }

    private static TextView sectionLabel(Activity activity, String label) {
        TextView view = text(activity, label, sub(activity), 14, false);
        view.setPadding(0, dp(activity, 18), 0, dp(activity, 10));
        return view;
    }

    private static LinearLayout colorRow(Activity activity, int selected, IntCallback callback) {
        LinearLayout row = row(activity);
        for (int color : LYRIC_COLORS) {
            View dot = new View(activity);
            GradientDrawable drawable = new GradientDrawable();
            drawable.setShape(GradientDrawable.OVAL);
            drawable.setColor(color);
            if (color == selected) drawable.setStroke(dp(activity, 3), accent(activity));
            else drawable.setStroke(1, outline(activity));
            dot.setBackground(drawable);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(activity, 30), dp(activity, 30));
            params.setMarginEnd(dp(activity, 10));
            dot.setLayoutParams(params);
            makeFocusable(dot);
            dot.setOnClickListener(view -> {
                callback.run(color);
                for (int i = 0; i < row.getChildCount(); i++) {
                    GradientDrawable item = (GradientDrawable) row.getChildAt(i).getBackground();
                    if (LYRIC_COLORS[i] == color) item.setStroke(dp(activity, 3), accent(activity));
                    else item.setStroke(1, outline(activity));
                }
            });
            row.addView(dot);
        }
        return row;
    }

    private static LinearLayout sliderRow(Activity activity, String label, int value, int min, int max, IntCallback callback) {
        LinearLayout container = column(activity);
        LinearLayout labelRow = row(activity);
        labelRow.setPadding(0, dp(activity, 14), 0, 0);
        TextView name = text(activity, label, text(activity), 15, false);
        name.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView valueView = text(activity, String.valueOf(value), accent(activity), 15, true);
        labelRow.addView(name);
        labelRow.addView(valueView);
        container.addView(labelRow);
        SeekBar bar = new SeekBar(activity);
        tintSeekBar(bar);
        makeFocusable(bar);
        bar.setMax(max - min);
        bar.setProgress(value - min);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int current = min + progress;
                valueView.setText(String.valueOf(current));
                if (fromUser) callback.run(current);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        container.addView(bar);
        return container;
    }

    private static LinearLayout switchRow(Activity activity, String label, boolean checked, BoolCallback callback) {
        LinearLayout row = row(activity);
        row.setPadding(0, dp(activity, 12), 0, dp(activity, 4));
        TextView name = text(activity, label, text(activity), 15, false);
        name.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(name);
        Switch toggle = new Switch(activity);
        makeFocusable(toggle);
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener((button, isChecked) -> callback.run(isChecked));
        row.addView(toggle);
        return row;
    }

    // ---------- 专业音效 sheet ----------

    public static void showEffects(Activity activity) {
        boolean available = applyEffects();
        LinearLayout root = sheetRoot(activity);
        LinearLayout header = row(activity);
        TextView title = text(activity, "专业音效", text(activity), 20, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        header.addView(title);
        final BottomSheetDialog[] holder = new BottomSheetDialog[1];
        TextView close = text(activity, "✕", sub(activity), 18, false);
        close.setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 4), dp(activity, 4));
        makeFocusable(close);
        close.setOnClickListener(view -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        header.addView(close);
        root.addView(header);

        LinearLayout tabs = row(activity);
        tabs.setPadding(0, dp(activity, 16), 0, dp(activity, 6));
        root.addView(tabs);
        LinearLayout content = column(activity);
        root.addView(content);

        String[] tabLabels = {"总览", "预设", "均衡器"};
        final int[] currentTab = {0};
        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            tabs.removeAllViews();
            for (int i = 0; i < tabLabels.length; i++) {
                final int tab = i;
                tabs.addView(chip(activity, tabLabels[i], tab == currentTab[0], view -> {
                    currentTab[0] = tab;
                    render[0].run();
                }));
            }
            content.removeAllViews();
            if (currentTab[0] == 0) renderEffectOverview(activity, content, available, render[0]);
            else if (currentTab[0] == 1) renderEffectPresets(activity, content, render[0]);
            else renderEqualizer(activity, content, available);
            // 重渲染会销毁原聚焦项（切 tab/选预设/拨开关）：焦点丢了就救回当前 tab，
            // 不让面板里出现方向键无反应。
            if (holder[0] != null && holder[0].isShowing() && root.findFocus() == null
                    && tabs.getChildCount() > currentTab[0]) {
                View tab = tabs.getChildAt(currentTab[0]);
                tab.post(() -> tab.requestFocus());
            }
        };
        render[0].run();
        holder[0] = sheet(activity, root, tabs.getChildCount() > 0 ? tabs.getChildAt(0) : null);
    }

    private static LinearLayout effectCard(Activity activity, String title, String body) {
        LinearLayout card = column(activity);
        card.setBackground(rounded(card(activity), 16, activity));
        card.setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 16));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(activity, 12);
        card.setLayoutParams(params);
        card.addView(text(activity, title, text(activity), 17, true));
        TextView bodyView = text(activity, body, sub(activity), 14, false);
        bodyView.setPadding(0, dp(activity, 6), 0, 0);
        card.addView(bodyView);
        return card;
    }

    private static void renderEffectOverview(Activity activity, LinearLayout content, boolean available, Runnable rerender) {
        boolean enabled = effectsEnabled();
        String preset = EFFECT_PRESETS[Math.max(0, Math.min(effectPreset(), EFFECT_PRESETS.length - 1))];
        content.addView(effectCard(activity,
                enabled ? preset + "  ON" : "原声  OFF",
                (enabled ? loudnessDb() : 0) + ".0dB · " + (available ? "音效引擎已就绪" : "当前设备不支持全局音效，设置已保存")));
        content.addView(effectCard(activity, "处理链", "均衡器 → 响度增强 → 输出"));
        content.addView(effectCard(activity, "算法层级", "系统音频特效（Equalizer / LoudnessEnhancer）"));
        content.addView(switchRow(activity, "当前状态", enabled, checked -> {
            Prefers.put("music_fx_enabled", checked);
            applyEffects();
            rerender.run();
        }));
        content.addView(sliderRow(activity, "响度增强 (dB)", loudnessDb(), 0, 15, value -> {
            Prefers.put("music_fx_loudness", value);
            if (value > 0 && !effectsEnabled()) Prefers.put("music_fx_enabled", true);
            applyEffects();
        }));
    }

    private static void renderEffectPresets(Activity activity, LinearLayout content, Runnable rerender) {
        for (int i = 0; i < EFFECT_PRESETS.length; i++) {
            final int preset = i;
            boolean selected = effectPreset() == i;
            LinearLayout item = row(activity);
            item.setPadding(dp(activity, 14), dp(activity, 15), dp(activity, 14), dp(activity, 15));
            if (selected) item.setBackground(rounded(accentBg(activity), 12, activity));
            TextView name = text(activity, EFFECT_PRESETS[i], selected ? accent(activity) : text(activity), 16, selected);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            item.addView(name);
            if (selected) {
                ImageView check = new ImageView(activity);
                check.setImageResource(R.drawable.ic_music_check);
                check.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)));
                item.addView(check);
            }
            makeFocusable(item);
            item.setOnClickListener(view -> {
                Prefers.put("music_fx_preset", preset);
                for (int band = 0; band < 8; band++) Prefers.remove("music_fx_band_" + band);
                if (preset != 0) Prefers.put("music_fx_enabled", true);
                applyEffects();
                rerender.run();
            });
            content.addView(item);
        }
    }

    private static void renderEqualizer(Activity activity, LinearLayout content, boolean available) {
        if (!available || equalizer == null) {
            TextView note = text(activity, "均衡器不可用：当前设备不支持全局音效，预设与设置已保存，换设备后自动生效。", sub(activity), 15, false);
            note.setPadding(0, dp(activity, 16), 0, 0);
            content.addView(note);
            // 仍提供 5 段滑杆存设置。
            String[] freqs = {"60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz"};
            float[] preset = PRESET_BANDS[Math.max(0, Math.min(effectPreset(), PRESET_BANDS.length - 1))];
            for (int i = 0; i < freqs.length; i++) {
                final int band = i;
                int value = Math.round(Prefers.getFloat("music_fx_band_" + band, preset[band]) * 100);
                content.addView(sliderRow(activity, freqs[i], value, -100, 100, current -> {
                    Prefers.put("music_fx_band_" + band, current / 100f);
                    Prefers.put("music_fx_enabled", true);
                    applyEffects();
                }));
            }
            return;
        }
        short bands = equalizer.getNumberOfBands();
        float[] preset = PRESET_BANDS[Math.max(0, Math.min(effectPreset(), PRESET_BANDS.length - 1))];
        for (short i = 0; i < bands; i++) {
            final int band = i;
            int freq = equalizer.getCenterFreq(i) / 1000;
            String label = freq >= 1000 ? (freq / 1000) + "kHz" : freq + "Hz";
            int value = Math.round(Prefers.getFloat("music_fx_band_" + band, preset[Math.min(band, preset.length - 1)]) * 100);
            content.addView(sliderRow(activity, label, value, -100, 100, current -> {
                Prefers.put("music_fx_band_" + band, current / 100f);
                Prefers.put("music_fx_enabled", true);
                applyEffects();
            }));
        }
    }
}
