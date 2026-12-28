package com.fongmi.android.tv.ui.custom;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.music.MusicUnified;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.utils.Notify;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

/**
 * 仅试听/未匹配卡的「外部播放·需VPN」（手机，聚合搜索与歌手页共用）：
 * 国内源匹配不上全曲时，只打开官方入口去播整首——点按出选择，YouTube 与
 * Spotify 免费版优先（Lin 无 Spotify Premium，不按 Premium 设计；有 Apple
 * 商店页地址时走 song.link 精确歌曲页再选 Spotify 打开查看/播放，
 * 无地址回退 Spotify 搜索），
 * Apple Music 官方页保留为第三项；长按直达 YouTube 搜索。
 * 限制如实标注：YouTube/Spotify 需 VPN，YouTube 结果可能是 MV/现场版需
 * 用户自己确认，Spotify 免费版可能有广告/随机播放；Apple 需对应 app/网络。
 * 不在 app 内抽取流媒体/下载链。成人屏蔽开启时明确成人词条目不打开
 * （与搜索过滤同口径，防屏蔽后切回时旧卡残留入口）。
 */
public final class MusicExternalPlay {

    private static final int TARGET_YOUTUBE = 0;
    private static final int TARGET_SPOTIFY = 1;
    private static final int TARGET_APPLE = 2;

    private MusicExternalPlay() {
    }

    /** 点按「外部播放·需VPN」：出选择框，YouTube/Spotify 免费版在前，Apple 在后。 */
    public static void showChooser(Activity activity, MusicUnified.UnifiedTrack track) {
        if (activity == null || track == null || blocked(track)) return;
        List<String> labels = new ArrayList<>();
        List<Integer> targets = new ArrayList<>();
        labels.add("YouTube 搜索（需VPN，可能是 MV/现场版）");
        targets.add(TARGET_YOUTUBE);
        labels.add(hasAppleUrl(track)
                ? "Spotify（精确歌曲页，需VPN，可能有广告/随机播放）"
                : "Spotify 免费版搜索（需VPN，可能有广告/随机播放）");
        targets.add(TARGET_SPOTIFY);
        if (hasAppleUrl(track)) {
            labels.add("Apple Music 官方页（需对应 app/网络）");
            targets.add(TARGET_APPLE);
        }
        new MaterialAlertDialogBuilder(activity)
                .setTitle("外部播放·需VPN")
                .setItems(labels.toArray(new String[0]),
                        (dialog, which) -> open(activity, track, targets.get(which)))
                .show();
    }

    /** 长按「外部播放·需VPN」：直达 YouTube 搜索（优先 YouTube app，无则浏览器）。 */
    public static void openYouTube(Activity activity, MusicUnified.UnifiedTrack track) {
        if (activity == null || track == null || blocked(track)) return;
        open(activity, track, TARGET_YOUTUBE);
    }

    private static boolean blocked(MusicUnified.UnifiedTrack track) {
        if (AdultFilter.isEnabled()
                && AdultFilter.matchesExplicit(track.name, track.singer, track.album)) {
            Notify.show("该歌曲已被成人内容屏蔽");
            return true;
        }
        return false;
    }

    private static boolean hasAppleUrl(MusicUnified.UnifiedTrack track) {
        if (TextUtils.isEmpty(track.appleTrackUrl)) return false;
        Uri uri = Uri.parse(track.appleTrackUrl);
        String host = uri.getHost();
        return "https".equals(uri.getScheme())
                && ("music.apple.com".equals(host) || "itunes.apple.com".equals(host));
    }

    private static void open(Activity activity, MusicUnified.UnifiedTrack track, int target) {
        String keyword = ((TextUtils.isEmpty(track.name) ? "" : track.name)
                + (TextUtils.isEmpty(track.singer) ? "" : " " + track.singer)).trim();
        if (target == TARGET_APPLE) {
            if (hasAppleUrl(track)) openUrl(activity, track.appleTrackUrl, false);
            return;
        }
        if (target == TARGET_SPOTIFY && hasAppleUrl(track)) {
            // song.link 精确歌曲页：整条 Apple 商店页地址拼在 song.link 后
            // （不做 Uri.encode，song.link 按完整 URL 解析；地址已校验为
            // Apple 官方域名）。打开后在页面选 Spotify 即同一首歌查看/播放，
            // 只做打开入口，不做任何下载。打开失败由 openUrl 兜底提示。
            openUrl(activity, "https://song.link/" + track.appleTrackUrl, false);
            return;
        }
        if (keyword.isEmpty()) return;
        if (target == TARGET_YOUTUBE) {
            openUrl(activity, "https://www.youtube.com/results?search_query="
                    + Uri.encode(keyword), true);
        } else {
            openUrl(activity, "https://open.spotify.com/search/" + Uri.encode(keyword), false);
        }
    }

    /** YouTube 优先 app 打开（指定包名），装不了/没装回退浏览器；其余直接系统 VIEW。 */
    private static void openUrl(Activity activity, String url, boolean youtubeAppFirst) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        if (youtubeAppFirst) {
            try {
                activity.startActivity(new Intent(intent)
                        .setPackage("com.google.android.youtube"));
                return;
            } catch (ActivityNotFoundException ignored) {
                // 没装 YouTube app：回退浏览器打开同一搜索页。
            }
        }
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Notify.show("未找到可打开的应用");
        }
    }
}
