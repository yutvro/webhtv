package com.fongmi.android.tv.ui.custom;

import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 歌手名可点击（手机）：多歌手按 / 、 , ， & ; ； | + feat/ft/featuring 等分隔，
 * 逐个名字单独成可点 span（下划线 + 加粗，按下有高亮），点哪个进哪个歌手的
 * 全部歌曲页；分隔符与专辑后缀不可点。空/未知/佚名/群星等占位名与来源名
 * （T4 歌手为空时拿来源名兜底）不可点、不带下划线，不误导。
 * 播放页（黑胶/封面两种歌手行）、聚合搜索与歌手页卡片副标题共用。
 */
public final class MusicSingerNames {

    public interface Listener {
        void onSingerClick(String singer);
    }

    // featuring 必须排在 feat 前且三者都要词尾边界：否则「featuring」被 feat
    // 先切出假歌手「uring」，「Feather」也被切成「her」。边界后允许一个句点
    // （feat. / ft.），句点须在边界外吃掉，否则下一段歌手名会带上「. 」。
    // 全角分隔符（／＆｜＋）与半角同口径：国内源歌手串常用全角，
    // 只认半角时整串成一个假歌手名、点开搜不到。乐队名本身含 &// 的
    // （如 Simon & Garfunkel）与多歌手串无从区分，仍按分隔切，歌手页
    // 过滤按任一位命中、组名歌曲仍能列出，只是标题是其中一位。
    private static final Pattern SEPARATOR = Pattern.compile(
            "(?i)\\s*(?:[/／、,，&＆;；|｜+＋]|\\b(?:featuring|feat|ft)\\b\\.?|\\s[xX×]\\s)\\s*");
    private static final Set<String> UNKNOWN = new HashSet<>();
    /** 按下高亮：半透明紫，浅色播放页与壁纸玻璃卡上都看得见。 */
    private static final int HIGHLIGHT = 0x337C5CFF;

    static {
        for (String name : new String[]{"", "未知", "未知歌手", "佚名", "群星", "其他", "其它",
                "无", "暂无", "null", "unknown", "unknownartist", "variousartists", "various"}) {
            UNKNOWN.add(name);
        }
    }

    private MusicSingerNames() {
    }

    /** 一段歌手名在原文中的位置与查询名（去括号别名尾巴，如「周杰伦 (Jay Chou)」查「周杰伦」）。 */
    private static final class Segment {
        final int start;
        final int end;
        final String name;

        Segment(int start, int end, String name) {
            this.start = start;
            this.end = end;
            this.name = name;
        }
    }

    /** 可点歌手名列表（去重、保序）；全是占位名时为空。 */
    public static List<String> names(String singer) {
        List<String> names = new ArrayList<>();
        for (Segment segment : segments(singer, null)) {
            if (!names.contains(segment.name)) names.add(segment.name);
        }
        return names;
    }

    public static boolean isClickable(String name, Collection<String> excluded) {
        String key = key(name);
        if (UNKNOWN.contains(key)) return false;
        if (excluded != null) {
            for (String item : excluded) {
                if (!TextUtils.isEmpty(item) && key.equals(key(item))) return false;
            }
        }
        return true;
    }

    /**
     * 把歌手名（+不可点的后缀，如「 · 专辑名」）写进 TextView 并给每个歌手名
     * 挂可点 span；listener 为空或没有可点名字时退化为纯文本（清掉旧 span 与
     * movement method，列表复用/切歌不残留上一个歌手的点击）。
     */
    public static void apply(TextView view, String singer, String suffix,
                             Collection<String> excluded, Listener listener) {
        String singerText = singer == null ? "" : singer;
        String text = singerText + (suffix == null ? "" : suffix);
        List<Segment> segments = listener == null
                ? new ArrayList<>() : segments(singerText, excluded);
        if (segments.isEmpty()) {
            view.setText(text);
            view.setMovementMethod(null);
            // 纯文本不吃触摸：卡片副标题点按冒泡到整卡点播（复用 holder 亦清旧状态）。
            view.setClickable(false);
            view.setLongClickable(false);
            return;
        }
        SpannableString spannable = new SpannableString(text);
        for (Segment segment : segments) {
            final String name = segment.name;
            spannable.setSpan(new ClickableSpan() {
                @Override
                public void onClick(@NonNull View widget) {
                    listener.onSingerClick(name);
                }

                @Override
                public void updateDrawState(@NonNull TextPaint paint) {
                    // 只加下划线+加粗示意可点，不改颜色：播放页随样式、卡片随主题的原色保留。
                    paint.setUnderlineText(true);
                    paint.setFakeBoldText(true);
                }
            }, segment.start, segment.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        view.setText(spannable);
        view.setMovementMethod(LinkMovementMethod.getInstance());
        view.setHighlightColor(HIGHLIGHT);
        // LinkMovementMethod 会把 TextView 设为 clickable 并吞掉整行触摸；
        // 关掉后 span 点击仍由 movement method 处理（与 clickable 无关），
        // 非歌手区域（分隔符/专辑后缀/空白）点按则冒泡到整卡点播。
        view.setClickable(false);
        view.setLongClickable(false);
    }

    private static List<Segment> segments(String singer, Collection<String> excluded) {
        List<Segment> segments = new ArrayList<>();
        if (TextUtils.isEmpty(singer)) return segments;
        Matcher matcher = SEPARATOR.matcher(singer);
        int start = 0;
        while (true) {
            boolean found = matcher.find();
            int end = found ? matcher.start() : singer.length();
            addSegment(segments, singer, start, end, excluded);
            if (!found) break;
            start = matcher.end();
        }
        return segments;
    }

    private static void addSegment(List<Segment> segments, String singer,
                                   int from, int to, Collection<String> excluded) {
        int start = from;
        int end = to;
        while (start < end && Character.isWhitespace(singer.charAt(start))) start++;
        while (end > start && Character.isWhitespace(singer.charAt(end - 1))) end--;
        if (start >= end) return;
        String name = queryName(singer.substring(start, end));
        if (isClickable(name, excluded)) segments.add(new Segment(start, end, name));
    }

    /** 查询名：剥括号别名/注释尾巴与引号；剥完为空则用原名。 */
    private static String queryName(String raw) {
        String name = raw.trim();
        String stripped = name.replaceAll("[(（\\[【].*$", "").trim();
        if (!stripped.isEmpty()) name = stripped;
        return name.replaceAll("^[\"'“”‘’]+|[\"'“”‘’]+$", "").trim();
    }

    /** 占位/来源名比对键：小写、去空格标点。 */
    private static String key(String name) {
        if (name == null) return "";
        String lower = name.toLowerCase(Locale.ROOT);
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) builder.append(c);
        }
        return builder.toString();
    }
}
