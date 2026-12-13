package com.fongmi.android.tv.setting;

import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 屏蔽成人内容：设置开关开启后，按关键词隐藏成人源/分类/线路/影片。
 * 关键词只用明确词组，不用「性」「裸」等单字，避免误杀正常影视。
 */
public class AdultFilter {

    // 中文明确词组（子串匹配）
    private static final String[] KEYWORDS = {
            "成人专区", "成人视频", "成人电影", "成人动漫", "成人直播", "成人",
            "色情", "情色", "伦理片", "伦理剧", "福利视频", "福利片", "福利专区", "深夜福利",
            "番号", "无码", "有码", "无修正", "骑兵", "步兵",
            "裸体", "裸聊", "裸露", "全裸", "半裸",
            "性爱", "做爱", "自慰", "手淫", "口交", "肛交", "性交", "性奴", "性感美女",
            "18禁", "十八禁", "限制级", "三级片", "艳情", "淫", "嫖", "援交", "约炮",
            "偷拍自拍", "国产自拍", "主播秀", "秀场", "夜色", "午夜场", "深夜档",
            "黄片", "黄站", "黄色视频", "激情视频", "激情电影", "激情直播",
            "制服诱惑", "人妻", "熟女", "萝莉", "巨乳", "爆乳", "美乳",
            "av女优", "女优", "男优", "av专区", "av视频", "av电影",
            // 英文明确词（子串匹配，av/jav/r18 等短词走下面的整词正则）
            "porn", "hentai", "uncensored", "erotic", "xxx", "sexvideo", "adultvideo", "adultzone"
    };

    // 英文短词整词匹配，避免 av 误杀 avatar、sex 误杀 Middlesex 等
    private static final Pattern WORD = Pattern.compile(
            "(?i)(?<![a-z0-9])(av|jav|r18|r-18|18\\+|nsfw|adult|sex)(?![a-z0-9])");

    public static boolean isEnabled() {
        return Setting.isBlockAdult();
    }

    public static boolean matches(String... texts) {
        if (texts == null) return false;
        for (String text : texts) {
            if (text == null || text.isEmpty()) continue;
            String lower = text.toLowerCase(Locale.ROOT);
            for (String keyword : KEYWORDS) if (lower.contains(keyword)) return true;
            if (WORD.matcher(lower).find()) return true;
        }
        return false;
    }

    public static boolean isAdultSite(Site site) {
        return site != null && matches(site.getName(), site.getKey());
    }

    public static List<Site> filterSites(List<Site> sites) {
        if (!isEnabled() || sites == null) return sites;
        List<Site> items = new ArrayList<>();
        for (Site site : sites) if (!isAdultSite(site)) items.add(site);
        return items;
    }

    /** 过滤一个 Result 的分类、影片列表和每部影片的播放线路（详情）。 */
    public static Result filter(Result result) {
        if (!isEnabled() || result == null) return result;
        List<Class> types = new ArrayList<>();
        for (Class type : result.getTypes()) {
            if (type != null && !matches(type.getTypeName(), type.getTypeId())) types.add(type);
        }
        result.setTypes(types);
        List<Vod> list = new ArrayList<>();
        for (Vod vod : result.getList()) {
            if (vod == null || isAdultVod(vod)) continue;
            filterFlags(vod);
            list.add(vod);
        }
        result.setList(list);
        return result;
    }

    public static boolean isAdultVod(Vod vod) {
        return vod != null && matches(vod.getName(), vod.getTypeName(), vod.getRemarks(), vod.getTag());
    }

    /** 隐藏成人线路名（如「成人专区」「AV线路」），其余线路保留。 */
    public static void filterFlags(Vod vod) {
        if (!isEnabled() || vod == null) return;
        List<Flag> flags = new ArrayList<>();
        for (Flag flag : vod.getFlags()) {
            if (flag != null && !matches(flag.getShow(), flag.getFlag())) flags.add(flag);
        }
        vod.setFlags(flags);
    }
}
