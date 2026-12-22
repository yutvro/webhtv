package com.fongmi.android.tv.setting;

import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Filter;
import com.fongmi.android.tv.bean.Group;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Keep;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Value;
import com.fongmi.android.tv.bean.Vod;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 屏蔽成人内容：设置开关开启后，按关键词隐藏成人源/分类/线路/影片/直播频道。
 * 最严模式（电视有未成年观看）：单字与泛词一律屏蔽，宁可误杀。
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
            // 成人站名/域名与常见成人词（截图 spankbang.py、8X8X.py 等）
            "草榴", "色花堂", "麻豆", "探花", "情趣", "黑丝", "绿帽", "大洋马", "闺蜜玩",
            "spankbang", "8x8x", "brazzers", "hustler", "penthouse", "dorcel",
            "pornhub", "xvideos", "xnxx", "onlyfans", "chaturbate", "youporn", "redtube", "91porn",
            // 扩充：常见成人站/品牌/域名
            "xhamster", "spankwire", "tube8", "youjizz", "beeg", "motherless", "eporner",
            "hqporner", "txxx", "porntrex", "pornone", "porn300", "porndoe", "pornktube",
            "faphouse", "fapvid", "fapnado", "javhd", "javbus", "javdb", "javlibrary",
            "missav", "jable", "netflav", "supjav", "fc2", "caribbeancom", "1pondo",
            "heyzo", "tokyohot", "sod", "moodyz", "ideapocket", "attackers", "dasdas",
            "brazzers", "bangbros", "realitykings", "naughtyamerica", "digitalplayground",
            "evilangel", "kink", "twistys", "playboy", "penthouse", "hustler", "dorcel",
            "marc dorcel", "privatetv", "faptv", "frenchlover", "o-la-la",
            "vivid", "wicked", "new sensations", "adulttime", "bellesa", "eroticax",
            "mofos", "teamskeet", "nubilefilms", "vixen", "blacked", "tushy", "deeper",
            "slayed", "milfy", "letsdoeit", "dorcelvision", "anal", "fap", "spank",
            "cam4", "myfreecams", "stripchat", "livejasmin", "bongacams", "camsoda",
            "fansly", "manyvids", "clips4sale", "iwantclips", "loyalfans",
            // 中文成人站名/黑话
            "草榴", "色花堂", "麻豆", "探花", "情趣", "黑丝", "绿帽", "大洋马", "闺蜜玩",
            "91视频", "91porn", "91大神", "国产91", "香蕉视频", "榴莲视频", "蜜桃视频",
            "茄子视频", "丝瓜视频", "南瓜视频", "红杏", "杏吧", "性吧", "色吧", "av天堂",
            "天堂网", "色猫", "猫色", "夜色", "午夜", "深夜", "福利姬", "福利社", "福利堂",
            "狼友", "老司机", "车牌", "bt天堂", "电影天堂成人",
            "亚洲色", "欧美色", "日韩色", "国产色", "自拍偷拍", "偷拍", "厕拍", "更衣室偷拍",
            "酒店偷拍", "针孔", "迷奸", "强奸", "轮奸", "乱伦", "母子", "父女", "兄妹",
            "姐弟", "师生", "女教师", "女学生", "校花", "空姐", "护士", "女仆", "兔女郎",
            "cosplay成人", "角色扮演成人", "制服", "丝袜", "高跟", "内衣", "比基尼美女",
            "美女直播", "秀场直播", "裸播", "脱衣", "脱光", "一丝不挂", "春光", "走光",
            // 成人分类/标题词
            "动漫成人", "卡通成人", "里番", "里番剧", "h漫", "h动画",
            "成人分类", "成人频道", "成人专区", "成人区", "色区", "黄区", "18区", "禁区视频",
            "无码区", "有码区", "国产区", "自拍区", "偷拍区", "直播区成人", "主播区",
            "颜值美女", "美女视频", "性感", "诱惑", "挑逗", "撩人", "酥胸", "翘臀", "美臀",
            "大胸", "丰胸", "胸部", "乳房", "乳头", "阴部", "下体", "私处", "私密", "床上",
            "床戏", "激情戏", "亲热", "缠绵", "云雨", "翻云覆雨", "鱼水之欢", "巫山",
            "情欲", "欲望", "欲火", "发情", "春情", "春色", "春宫", "房事", "同房",
            "开房", "约会开房", "一夜情", "婚外情", "出轨", "偷情", "小三", "情妇",
            "包养", "援交", "卖淫", "嫖娼", "鸡店", "夜总会", "ktv公主", "陪酒", "陪睡",
            "按摩店", "足浴", "洗浴中心", "桑拿", "大保健", "保健按摩", "精油按摩",
            "电动马达", "按摩棒", "跳蛋", "飞机杯", "充气娃娃", "情趣用品", "情趣内衣",
            "调教", "捆绑", "鞭打", "滴蜡", "奴隶", "女王", "女奴",
            "露出", "野外露出", "公共露出", "人前", "羞耻", "凌辱", "羞辱", "侵犯",
            "猥亵", "非礼", "骚扰", "性骚扰", "性侵", "强迫", "胁迫",
            // 英文明确词（子串匹配，av/jav/r18 等短词走下面的整词正则）

            // 最严模式：单字/泛词一律屏蔽，宁可误杀
            "性", "裸", "欲", "美女", "福利", "丝袜", "内衣", "泳装", "比基尼",
            "直播秀", "秀场", "夜店", "酒吧", "按摩", "足疗", "会所", "主播", "网红",
            "私房", "写真", "模特", "诱惑", "撩", "骚", "浪", "床", "睡", "抱", "吻",
            "爱爱", "啪", "撸", "射", "潮", "湿", "硬", "挺", "翘", "臀", "胸", "乳", "奶",
            "腿玩", "玉足", "高跟", "制服", "护士", "空姐", "学生妹", "少妇", "熟女",
            "人妻", "御姐", "萝莉", "少女", "妹子", "小姐姐", "情色", "色", "黄",
            "hot", "babe", "girl", "live show", "liveshow", "sexy", "nude", "naked",
            "boobs", "tits", "ass", "pussy", "dick", "cock", "cum", "fuck", "bitch",
            "milf", "teen", "young girl", "asian girl", "camgirl", "webcam",
            "porn", "hentai", "uncensored", "erotic", "xxx", "sexvideo", "adultvideo", "adultzone"
    };

    // 英文短词整词匹配，避免 av 误杀 avatar、sex 误杀 Middlesex 等
    private static final Pattern WORD = Pattern.compile(
            "(?i)(?<![a-z0-9])(av|jav|r18|r-18|18\\+|nsfw|adult|sex|hot|babe|girl|sexy|nude|teen|milf|ass|cum)(?![a-z0-9])");


    // 成人域名/拼音变体（域名、pic、播放地址、.py/.js 站名）
    // sex/jav 不做子串：java/essex 等正常主机名含该子串会误杀，改走 HOST_WORD 整词
    // 与 sexhub/javhd 等成人复合域名子串（见下）。
    private static final String[] DOMAIN_KEYWORDS = {
            "porn", "adult", "hentai", "avhub", "avgle", "sexhub", "sextube",
            "javhub", "javhd", "javmost", "javfree", "spankbang", "8x8x",
            "brazzers", "xvideos", "xnxx", "pornhub", "onlyfans", "chaturbate", "youporn",
            "redtube", "xhamster", "missav", "jable", "javbus", "javdb", "91porn", "91cg",
            "caoliu", "sehuatang", "madou", "tanhua", "fuli", "seqing", "chengren", "huangse",
            "sejie", "seyou", "semei", "senu", "sewang", "huangwang", "fulishe", "fuliji",
            "xiangjiao", "xingba", "hongxing", "mitao", "qiezi", "sigua", "nangua", "liulian"
    };
    private static final Pattern PINYIN = Pattern.compile(
            "(?i)(?<![a-z0-9])(se|seqing|sejie|semei|seyou|sewang|huang|huangse|huangwang|fuli|fulishe|chengren|luoluo|luoti|meinv|youhuo|qingse|qingqu|heisi|lvmao|tanhua|madou|caoliu|av|jav|porn|sex|adult|hentai|xxx|r18)(?![a-z0-9])");
    private static final Pattern SCRIPT_API = Pattern.compile("(?i)\\.(py|js)([?#;]|$)");

    // 主机名专用整词：pic/集地址/播放地址的主机是基础设施，不是内容描述，
    // 不能套视频最严规则的子串匹配——photo 含 hot、assets/class/pass 含 ass、
    // analysis 含 anal、java 含 jav 都会误杀正常剧（如三大队封面/线路集地址）。
    // 改为整词（以 . - 数字等非字母为界）匹配：hot/sexy123/nude/girl/ass 等主机段仍拦，
    // teenager/hotlink 等正常复合词不拦，
    // 成人品牌/域名子串仍由 DOMAIN_KEYWORDS 与明确词拦截，不放松真成人域名。
    private static final Pattern HOST_WORD = Pattern.compile(
            "(?i)(?<![a-z])(av|jav|r18|r-18|18\\+|nsfw|adult|sex|hot|babe|girl|sexy|nude|naked|teen|milf|ass|cum|xxx|erotic|uncensored|fuck|bitch|pussy|dick|cock|boobs|tits|spank|fap|anal|kink|sod|playboy|penthouse|hustler|dorcel|vivid|wicked|vixen|tushy|blacked|slayed|milfy|deeper|beeg|camgirl|webcam)(?![a-z])");

    // 音乐站专用明确成人词：只拦无歧义的成人词，不用视频最严规则的单字/泛词。
    // 泛词会误杀正常音乐：「欧美女」含子串「美女」，歌名含吻/睡/浪/潮/性感等也常见。
    // 真成人站仍由站名/key/api 明确词 + 成人域名 + 脚本站拼音整站拦截（见 isAdultSite）。
    private static final String[] MUSIC_EXPLICIT_KEYWORDS = {
            "成人", "色情", "情色", "伦理片", "伦理剧", "番号", "无码", "有码", "无修正",
            "裸体", "裸聊", "裸露", "全裸", "半裸", "性爱", "做爱", "自慰", "手淫",
            "口交", "肛交", "性交", "性奴", "18禁", "十八禁", "三级片", "艳情", "淫", "嫖",
            "援交", "约炮", "黄片", "黄站", "黄色视频", "激情视频", "激情电影", "激情直播",
            "女优", "男优", "里番", "h漫", "h动画", "草榴", "色花堂", "麻豆", "探花",
            "情趣", "黑丝", "绿帽", "大洋马", "偷拍", "迷奸", "强奸", "轮奸", "乱伦",
            "卖淫", "脱衣", "裸播", "福利姬", "福利社", "福利堂", "深夜福利", "福利专区",
            "porn", "hentai", "xxx", "sexvideo", "adultvideo", "adultzone", "onlyfans",
            "spankbang", "brazzers", "xvideos", "xnxx", "pornhub", "chaturbate"
    };

    // 正常音乐歌手分类（整名匹配）：欧美女/华语女/华语男/日韩女歌手等必须放行，
    // 不能因「欧美女」含「美女」子串被杀。整名锚定，成人分类名拼凑（如欧美女优）不命中。
    private static final Pattern MUSIC_CATEGORY = Pattern.compile(
            "^(华语|欧美|日韩|港台|内地|大陆|韩国|日本|台湾|香港)?(男|女)(歌手|歌星|艺人)?$");

    // 演员/导演字段专用描述词（整名 token 匹配）：人名不是内容描述，单字/泛词
    // 子串会误杀正常剧——黄飞/黄璐/黄婷（三大队）、黄觉（繁花）、黄志忠/黄力加
    // （大队长）都因单字「黄」被杀，黄姓演员/导演极常见。故人名只查明确成人词
    // （女优/成人/无码/番号/porn 等，见 matchesExplicit）加下表整名描述词：
    // 成人站把「美女/少女/护士」等当演员名填时仍拦，正常人名不命中。
    // 片名/类型/tag/remarks/线路名仍走最严子串规则，不放松。
    private static final String[] PERSON_DESCRIPTORS = {
            "美女", "少女", "萝莉", "熟女", "人妻", "御姐", "妹子", "小姐姐", "少妇", "学生妹",
            "护士", "空姐", "制服", "丝袜", "内衣", "泳装", "比基尼", "模特", "主播", "网红",
            "写真", "私房", "福利", "性感", "诱惑", "校花", "女仆", "兔女郎", "女教师", "女学生",
            "高跟", "美乳", "巨乳", "爆乳", "翘臀", "酥胸",
            "美女直播", "性感美女", "制服诱惑", "丝袜美女", "美女写真", "少女写真",
            "sexy", "nude", "naked", "girl", "babe", "teen", "milf", "hot", "ass", "cum", "camgirl", "webcam"
    };

    // 筛选选项专用补充词：筛选值是类型/地区/年份/排序等短标签，只删明确成人选项，
    // 不能套视频最严规则的单字/泛词（色/黄/睡/吻/hot 等会误杀正常筛选值，
    // 如排序值 v=hot、类型「爱情」）。在 MUSIC_EXPLICIT_KEYWORDS（情色/成人/色情/
    // 无码/番号/三级片等）之外补筛选里常见的裸标签「伦理」「限制级」与英文 erotic；
    // adult/sex/nsfw/r18 走整词匹配，避免误伤含子串的正常值。
    private static final String[] FILTER_EXPLICIT_KEYWORDS = {
            "伦理", "限制级", "erotic"
    };
    private static final Pattern FILTER_WORD = Pattern.compile(
            "(?i)(?<![a-z0-9])(adult|sex|nsfw|r18|r-18|18\\+)(?![a-z0-9])");

    /**
     * 音乐站判定：key 以 Music 开头（MusicAi* 等），或站名含音乐/电台/舞曲/音频；听书排除。
     * 比 MusicT4.isAudioSite 少裸「听」：视频站名带听（如好听影视）不能因此被放松过滤，
     * 易听/酷听等真音乐站靠 Music key 与站名「音乐」仍命中。
     */
    public static boolean isMusicSite(Site site) {
        if (site == null) return false;
        String name = site.getName();
        if (name != null && name.contains("听书")) return false;
        String key = site.getKey();
        if (key != null && key.regionMatches(true, 0, "Music", 0, 5)) return true;
        if (name == null || name.isEmpty()) return false;
        for (String keyword : new String[]{"音乐", "电台", "舞曲", "音频"}) if (name.contains(keyword)) return true;
        return false;
    }

    public static boolean isMusicCategoryName(String name) {
        return name != null && MUSIC_CATEGORY.matcher(name.trim()).matches();
    }

    /** 只匹配明确成人词，不匹配单字/泛词与英文泛词（hot/girl/teen 等）：音乐内容、演员/导演、主机名共用。 */
    public static boolean matchesExplicit(String... texts) {
        if (texts == null) return false;
        for (String text : texts) {
            if (text == null || text.isEmpty()) continue;
            String lower = text.toLowerCase(Locale.ROOT);
            for (String keyword : MUSIC_EXPLICIT_KEYWORDS) if (lower.contains(keyword)) return true;
        }
        return false;
    }

    /** 演员/导演人名匹配：明确成人词子串 + 描述词整名 token，不用单字/泛词子串（黄姓人名误杀）。 */
    public static boolean matchesPerson(String... texts) {
        if (matchesExplicit(texts)) return true;
        if (texts == null) return false;
        for (String text : texts) {
            if (text == null || text.isEmpty()) continue;
            for (String token : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
                for (String descriptor : PERSON_DESCRIPTORS) if (token.equals(descriptor)) return true;
            }
        }
        return false;
    }

    public static boolean isAdultUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        String host = lower;
        int scheme = host.indexOf("://");
        if (scheme >= 0) host = host.substring(scheme + 3);
        // 只查主机名：路径/查询含成人词不算（封面/集地址路径由源站命名），
        // 主机内也不做泛词子串（photo/assets 误杀，见 HOST_WORD）。
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                host = host.substring(0, i);
                break;
            }
        }
        for (String keyword : DOMAIN_KEYWORDS) if (host.contains(keyword)) return true;
        return matchesExplicit(host) || HOST_WORD.matcher(host).find()
                || PINYIN.matcher(host.replace('.', ' ').replace('-', ' ')).find();
    }

    private static boolean isScriptSite(Site site) {
        // 脚本源站点 key 带 __py_ 前缀（PY/JS/HTML 同源）；HTML 的 api 是 csp_Builtin、
        // 真实地址在 homePage，只靠 api/ext 判定会漏掉 HTML 脚本站。
        if (site.getKey() != null && site.getKey().startsWith("__py_")) return true;
        return SCRIPT_API.matcher(site.getApi() == null ? "" : site.getApi()).find()
                || SCRIPT_API.matcher(site.getExt() == null ? "" : site.getExt()).find()
                || SCRIPT_API.matcher(site.getHomePage() == null ? "" : site.getHomePage()).find();
    }

    private static boolean matchesPinyin(Site site) {
        // ext 不参与拼音匹配：ext 多为配置文件地址/内容，含 hot/se 等子串会误杀整站；
        // ext 只在 isAdultSite 里走 isAdultUrl 查域名，成人域名仍拦。
        String text = String.join(" ", String.valueOf(site.getName()), String.valueOf(site.getKey()),
                String.valueOf(site.getApi()), String.valueOf(site.getHomePage()))
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ");
        return PINYIN.matcher(text).find();
    }

    public static List<History> filterHistory(List<History> items) {
        if (!isEnabled() || items == null) return items;
        List<History> list = new ArrayList<>();
        for (History item : items) {
            // 音乐站历史（key 以站点 key 开头，MusicAi* 等）只查明确成人词，避免歌名泛词误杀。
            boolean music = item != null && item.getKey() != null && item.getKey().regionMatches(true, 0, "Music", 0, 5);
            if (item != null && !(music ? matchesExplicit(item.getVodName(), item.getVodFlag(), item.getVodRemarks())
                    : matches(item.getVodName(), item.getVodFlag(), item.getKey()) || matchesRemarks(item.getVodRemarks()))
                    && !isAdultUrl(item.getVodPic()) && !isAdultUrl(item.getEpisodeUrl())) list.add(item);
        }
        return list;
    }

    public static List<Keep> filterKeep(List<Keep> items) {
        if (!isEnabled() || items == null) return items;
        List<Keep> list = new ArrayList<>();
        for (Keep item : items) {
            boolean music = item != null && item.getKey() != null && item.getKey().regionMatches(true, 0, "Music", 0, 5);
            if (item != null && !(music ? matchesExplicit(item.getVodName(), item.getSiteName())
                    : matches(item.getVodName(), item.getSiteName(), item.getKey()))
                    && !isAdultUrl(item.getVodPic())) list.add(item);
        }
        return list;
    }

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

    /**
     * remarks 专用匹配：该字段多为集数状态/画质/评分，部分源填主演名，
     * 单字泛词（黄/色/浪/睡等）子串会因黄姓主演名误杀正常剧，故单字泛词豁免；
     * 多字成人词（美女直播/深夜福利/少女/护士/黄片/色情等）与明确单字淫/嫖仍全拦。
     * 片名/类型/tag 不适用此豁免，仍最严。
     */
    public static boolean matchesRemarks(String... texts) {
        if (texts == null) return false;
        for (String text : texts) {
            if (text == null || text.isEmpty()) continue;
            String lower = text.toLowerCase(Locale.ROOT);
            for (String keyword : KEYWORDS) {
                if (keyword.length() == 1 && !"淫嫖".contains(keyword)) continue;
                if (lower.contains(keyword)) return true;
            }
            if (WORD.matcher(lower).find()) return true;
        }
        return false;
    }

    public static boolean isAdultSite(Site site) {
        if (site == null) return false;
        // 音乐站整站只按明确成人词 + 成人域名 + 脚本站拼音拦：站名/api 含 hot/girl/美女等
        // 泛词不能整站误杀；真成人站（成人/色情/无码/porn 域名等）仍整站拦截。
        if (isMusicSite(site)) return matchesExplicit(site.getName(), site.getKey(), site.getApi(), site.getHomePage())
                || isAdultUrl(site.getApi()) || isAdultUrl(site.getExt()) || isAdultUrl(site.getHomePage())
                || (isScriptSite(site) && matchesPinyin(site));
        // ext 只查域名（isAdultUrl），不做关键词子串匹配：ext 地址/配置内容含 hot 等
        // 泛词子串会误杀整站；站名/key/api 关键词与 ext 成人域名仍照拦。
        // HTML 脚本站（+URL 任意起名、api=csp_Builtin）真实地址只在 homePage：
        // 脚本站按 PY/JS 同口径对 homePage 做最严关键词+成人域名+拼音拦截，
        // 任意显示名不能绕过；配置源 WebHome 只查成人域名，不套路径子串误杀正常页。
        boolean script = isScriptSite(site);
        return matches(site.getName(), site.getKey(), site.getApi())
                || (script && matches(site.getHomePage()))
                || isAdultUrl(site.getApi()) || isAdultUrl(site.getExt()) || isAdultUrl(site.getHomePage())
                || (script && matchesPinyin(site));
    }

    public static List<Site> filterSites(List<Site> sites) {
        if (!isEnabled() || sites == null) return sites;
        List<Site> items = new ArrayList<>();
        for (Site site : sites) if (!isAdultSite(site)) items.add(site);
        return items;
    }

    /** 无站点上下文时按视频最严规则过滤。 */
    public static Result filter(Result result) {
        return filter(result, null);
    }

    /**
     * 过滤一个 Result 的分类、影片列表和每部影片的播放线路（详情）。
     * 音乐站（MusicAi* 等音频站）分类/歌单/歌曲只查明确成人词：欧美女/华语女/华语男等
     * 正常音乐分类与含吻/睡/浪等泛词的歌名不得被视频规则误杀；视频站规则不变。
     */
    public static Result filter(Result result, Site site) {
        if (!isEnabled() || result == null) return result;
        boolean music = isMusicSite(site);
        List<Class> types = new ArrayList<>();
        for (Class type : result.getTypes()) {
            // 分类只匹配名称，不匹配 typeId：豆瓣等站 type_id 是 hot_gaia/tv_hot
            // 这类含 hot 子串的英文标识，匹配 id 会误删正常分类；名称含成人词仍拦。
            if (type == null) continue;
            boolean adult = music
                    ? !isMusicCategoryName(type.getTypeName()) && matchesExplicit(type.getTypeName())
                    : matches(type.getTypeName());
            if (!adult) {
                // 分类保留不等于筛选选项干净：豆瓣电影等分类的筛选里仍有「情色」
                // 等成人选项，必须一并移除（手机/TV 共用此入口，一处生效）。
                filterTypeFilters(type, music);
                types.add(type);
            }
        }
        result.setTypes(types);
        List<Vod> list = new ArrayList<>();
        for (Vod vod : result.getList()) {
            if (vod == null || isAdultVod(vod, music)) continue;
            filterFlags(vod, music);
            list.add(vod);
        }
        result.setList(list);
        return result;
    }

    /** 筛选选项是否明确成人：只查选项显示名 n 与值 v，不查筛选组 key（id 类标识，hot 误杀教训）。 */
    private static boolean isAdultFilterValue(Value value, boolean music) {
        if (value == null) return false;
        // 音乐正常歌手分类整名放行（欧美女/华语男等），与分类过滤同一规则。
        if (music && isMusicCategoryName(value.getN())) return false;
        if (matchesExplicit(value.getN(), value.getV())) return true;
        for (String text : new String[]{value.getN(), value.getV()}) {
            if (text == null || text.isEmpty()) continue;
            String lower = text.toLowerCase(Locale.ROOT);
            for (String keyword : FILTER_EXPLICIT_KEYWORDS) if (lower.contains(keyword)) return true;
            if (FILTER_WORD.matcher(lower).find()) return true;
        }
        return false;
    }

    /**
     * 移除一个分类筛选组里的成人选项：只删命中的选项，不因单个选项删整组；
     * 组内选项全被删时才整组隐藏。复制 Filter/Value 后再改，源列表与源对象
     * （含 Result.getFilters() 里共用的同一份列表）不被触碰，关屏蔽后重新
     * 拉取/派生即可恢复；无成人选项时不替换原列表。
     */
    private static void filterTypeFilters(Class type, boolean music) {
        List<Filter> filters = type.getFilters();
        if (filters.isEmpty()) return;
        List<Filter> kept = new ArrayList<>();
        boolean changed = false;
        for (Filter filter : filters) {
            if (filter == null) {
                changed = true;
                continue;
            }
            List<Value> values = new ArrayList<>();
            boolean removed = false;
            for (Value value : filter.getValue()) {
                if (value == null || isAdultFilterValue(value, music)) removed = true;
                else values.add(value.copy());
            }
            if (!removed) {
                kept.add(filter.copy());
            } else {
                changed = true;
                // 原组非空且选项全删才整组隐藏；还有正常选项时保留该组。
                if (!values.isEmpty()) {
                    Filter copy = filter.copy();
                    copy.setValue(values);
                    kept.add(copy);
                }
            }
        }
        if (changed) type.setFilters(kept);
    }

    public static boolean isAdultVod(Vod vod) {
        return isAdultVod(vod, false);
    }

    public static boolean isAdultVod(Vod vod, boolean music) {
        if (vod == null) return false;
        if (music) return matchesExplicit(vod.getName(), vod.getTypeName(), vod.getRemarks(), vod.getTag(), vod.getActor(), vod.getDirector())
                || isAdultUrl(vod.getPic());
        // 简介（vod_content）不参与判定：刑侦剧简介含强奸案/杀人等案情词不能误杀三大队。
        // 片名/类型/tag 仍最严子串；remarks 单字泛词豁免（常填主演名/集数状态）；
        // 演员/导演是人名，只查明确词+整名描述词（黄飞/黄璐等黄姓人名曾因单字
        // 「黄」误杀三大队）；pic 只查主机名整词/成人域名。
        return matches(vod.getName(), vod.getTypeName(), vod.getTag())
                || matchesRemarks(vod.getRemarks())
                || matchesPerson(vod.getActor(), vod.getDirector())
                || isAdultUrl(vod.getPic());
    }

    /** 隐藏成人线路名（如「成人专区」「AV线路」），其余线路保留。 */
    public static void filterFlags(Vod vod) {
        filterFlags(vod, false);
    }

    public static void filterFlags(Vod vod, boolean music) {
        if (!isEnabled() || vod == null) return;
        List<Flag> flags = new ArrayList<>();
        for (Flag flag : vod.getFlags()) {
            if (flag == null) continue;
            boolean adult = music ? matchesExplicit(flag.getShow(), flag.getFlag()) : matches(flag.getShow(), flag.getFlag());
            if (!adult && !flag.getEpisodes().stream().anyMatch(ep -> ep != null && isAdultUrl(ep.getUrl()))) flags.add(flag);
        }
        vod.setFlags(flags);
    }

    /** 最严过滤直播：成人分组整组隐藏，组内成人频道隐藏。 */
    public static void filterLive(Live live) {
        if (!isEnabled() || live == null) return;
        List<Group> groups = new ArrayList<>();
        for (Group group : live.getGroups()) {
            if (group == null || matches(group.getName())) continue;
            List<Channel> channels = new ArrayList<>();
            for (Channel channel : group.getChannel()) {
                if (channel != null && !matches(channel.getName(), channel.getShow(), channel.getTvgName())) channels.add(channel);
            }
            if (!channels.isEmpty()) {
                group.setChannel(channels);
                groups.add(group);
            }
        }
        live.getGroups().clear();
        live.getGroups().addAll(groups);
    }
}
