package com.fongmi.android.tv.music;

import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Class;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.music.api.AppleMusicApi;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicAlbum;
import com.fongmi.android.tv.music.bean.MusicArtist;
import com.fongmi.android.tv.music.bean.MusicChart;
import com.fongmi.android.tv.music.bean.MusicPlaylist;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.fongmi.android.tv.setting.AdultFilter;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 音乐统一逻辑层（手机 + TV 共用，UI 只负责展示与颜色）：
 * 首页不用切换数据源——全部已启用音乐站（配置源+脚本源汇入后多选启用，
 * 见 {@link MusicT4#audioSites()}，含手动启用的 KTV/电台/舞曲/戏曲等）
 * 与洛雪五平台（仅有已启用洛雪源时）的分类、歌单/榜单并行拉取、混排展示，
 * 每项带来源徽标（sourceLabel），并汇总热歌榜歌曲（{@link Home#hotTracks}）；
 * 只有洛雪、没有 T4 站时首页/分类/热歌榜照常工作，不报无源。
 * 统一搜索只搜已启用 T4 站 + 洛雪五平台元数据，同名同歌手合并去重、
 * 保留多源候选与音质信息；点歌播放解析按音质排序逐个候选容灾
 * （T4 站内先试高音质线路，失败换源；洛雪候选内部再走 {@link LxHost} 多音源容灾）。
 *
 * <p>线程约定：所有异步方法的回调都在主线程（App.post 投递），callback 不可为 null；
 * *Sync 方法必须在后台线程调用。
 * 每个异步方法返回 {@link Token}，页面切换/新请求时调用 token.cancel()，
 * 迟到结果不会再回调（网络请求本身不中断，只是结果被丢弃，防串页）。
 * 单源失败不拖垮整体：失败源记入快照的 failedSources，其余源照常陆续回调 onUpdate，
 * 全部源结束时再回调一次 complete=true 的 onUpdate。
 *
 * <p>成人过滤不绕过：T4 数据全部经 SiteApi（内部 AdultFilter + 黑名单，音乐口径不变），
 * 洛雪平台歌单/榜单/歌手与歌曲、T4 歌曲名再按 AdultFilter 明确成人词口径复查一遍，
 * 热歌榜同样过滤。歌名/专辑带 explicit 整词标记的国内源版本屏蔽开启时在
 * 合并前整条过滤，explicit 版不得借干净版卡名/徽标混入候选播放（见
 * isAdultBlockedTrack/pruneAdultTrack）。国内源 explicit 音频常歌名干净
 * 无标记，故 Apple explicit 条目屏蔽开启时不直接丢弃、只作抑制标记参与
 * 聚合搜索匹配：同歌名+歌手只有 explicit 版、无干净版 Apple 条目时，
 * 匹配的国内卡整卡不上屏（不可播/不可下）；有干净版时干净卡保留。
 * 抑制标记本身不上屏、不挂徽标、不作补搜目标；关屏蔽后恢复正常条目。
 */
public final class MusicUnified {

    private static final int MAX_SEARCH_VODS_PER_SITE = 8;
    private static final int MAX_SEARCH_TRACKS_PER_SITE = 60;
    /** 单个 T4 容器（歌单/专辑）最多入池首数：防第一个大容器填满 60 首、
     *  后面的确切单曲容器永远拉不到（Lin 反馈前排无关歌的机制之一）。 */
    private static final int MAX_SEARCH_TRACKS_PER_VOD = 20;
    private static final int MAX_SEARCH_TRACKS_PER_PLATFORM = 30;
    private static final int MAX_CANDIDATES_PER_TRACK = 12;
    /**
     * 聚合搜索补搜上限（Apple 未匹配 → 可播）：首批结果先上屏，全部主源结束后
     * 才补搜，只补相关性序前 {@link #MAX_BACKFILL_TRACKS} 首未匹配条目；
     * 一阶段「歌名+歌手」
     * 搜全部已启用 T4 站 + 洛雪五平台，二阶段（仍未匹配才跑）「歌名」/
     * 「歌名+原歌手」只搜五平台。专用 4 线程池限并发，软截止
     * {@link #BACKFILL_DEADLINE_MS} 从首个单元实际启动起算（不在提交时定死，
     * 否则连搜两次时第二次的单元在池队列里排队即过期、整轮补搜被跳过）：
     * 截止后未启动的单元直接跳过、迟到结果丢弃，看门狗到点推 complete 快照
     * （歌手页空结果/重试靠它解锁，不等在途单元全部回来），
     * 在途 HTTP 不强中断（平台接口自带 20 秒超时），失败静默不记 failedSources。
     */
    private static final int MAX_BACKFILL_TRACKS = 6;
    private static final long BACKFILL_DEADLINE_MS = 25_000;
    /** 首页每平台带入混排的歌单/榜单上限（分类页再拉全量），防五平台整段霸屏。 */
    private static final int MAX_HOME_PLAYLISTS_PER_PLATFORM = 15;
    private static final int MAX_HOME_CHARTS_PER_PLATFORM = 5;
    /** 热歌榜：单源最多取的歌曲数与合并后总上限。 */
    private static final int MAX_HOT_TRACKS_PER_SOURCE = 20;
    private static final int MAX_HOT_TRACKS = 50;
    /** 洛雪伪站点 key 前缀：lx:wy / lx:tx / lx:kw / lx:kg / lx:mg。 */
    private static final String LX_SITE_PREFIX = "lx:";
    /** Item.kind 取值：T4 歌单与洛雪四类。 */
    public static final String KIND_T4 = "t4";
    public static final String KIND_PLAYLIST = "playlist";
    public static final String KIND_CHART = "chart";
    public static final String KIND_ARTIST = "artist";
    public static final String KIND_ALBUM = "album";

    /**
     * explicit 版本标记（整词）：(Explicit)/[Explicit]/- Explicit/Explicit Version
     * 等都算，Explicitly 这类正常英文词不算（词尾须非字母数字）。
     * 国内源没有 Apple 的 trackExplicitness 字段，歌名/专辑里的这个标记就是
     * 唯一信号；AdultFilter 明确成人词表不含 explicit，故音乐层单独判定，
     * 不改全局成人词表（视频标题含 explicit 的口径不在本批范围）。
     */
    private static final Pattern EXPLICIT_VERSION_PATTERN =
            Pattern.compile("(?i)(?<![a-z0-9])explicit(?![a-z0-9])");

    /** 任一文本带 explicit 整词标记。 */
    static boolean hasExplicitMarker(String... texts) {
        if (texts == null) return false;
        for (String text : texts) {
            if (text != null && EXPLICIT_VERSION_PATTERN.matcher(text).find()) return true;
        }
        return false;
    }

    /**
     * 是否 explicit 版条目（Apple explicit 字段，或歌名/专辑带 explicit
     * 整词标记），不看屏蔽开关：屏蔽开启时 Apple 此类条目保留为抑制标记
     * （见 attachApple），国内源此类条目仍整条过滤；仅命中成人词、非
     * explicit 版的 Apple 条目不作标记（国内同名卡自会被成人词过滤）。
     */
    private static boolean isExplicitVersionTrack(MusicTrack track) {
        return track != null && (track.explicit
                || hasExplicitMarker(track.name, track.album));
    }

    /** 括号内只有 explicit/clean 版本词的整段，如 (Explicit)/[Clean Version]。 */
    private static final Pattern EXPLICIT_CLEAN_BRACKET_PATTERN = Pattern.compile(
            "(?i)[(（\\[【]\\s*(explicit|clean|cleaned)(\\s+version)?\\s*[)）\\]】]");
    /** 横线/空格后缀的 explicit/clean 版本词，如「- Explicit」「 Clean Version」。 */
    private static final Pattern EXPLICIT_CLEAN_SUFFIX_PATTERN = Pattern.compile(
            "(?i)[\\s\\-–—]+(explicit|clean|cleaned)(\\s+version)?\\s*$");

    /**
     * explicit 抑制匹配用歌名形：剥掉 explicit/clean 版本词段后与干净名
     * 对齐——Apple 干净版常标 (Clean)、explicit 版常标 (Explicit)，国内卡
     * 多为无标记干净名，三边须先归到同一歌名再比歌手/时长，否则干净版
     * 救不回、explicit 标记也压不住带标记的国内卡。Live/伴奏等其它版本
     * 括号保留（variantKey 口径不变），不把不同版本混成一首。
     */
    private static String explicitAgnosticName(String name) {
        if (TextUtils.isEmpty(name)) return "";
        String text = EXPLICIT_CLEAN_BRACKET_PATTERN.matcher(name).replaceAll(" ");
        text = EXPLICIT_CLEAN_SUFFIX_PATTERN.matcher(text).replaceAll(" ");
        return text.trim();
    }

    /**
     * 歌曲是否被成人屏蔽（屏蔽关闭恒 false）：Apple explicit 字段、歌名/专辑
     * explicit 整词标记、或 AdultFilter 明确成人词（歌名/歌手/专辑）任一命中。
     * 歌手名本身叫 Explicit 不单独触发（只查歌名/专辑标记），防艺名误杀；
     * 专辑带标记时整张专辑的歌都算 explicit 版（国内源常只在专辑名标版本）。
     * 所有入池/合并/补搜/解析路径共用这一口径，合并前过滤、解析前复查。
     */
    public static boolean isAdultBlockedTrack(MusicTrack track) {
        if (track == null || !AdultFilter.isEnabled()) return false;
        return track.explicit
                || hasExplicitMarker(track.name, track.album)
                || AdultFilter.matchesExplicit(track.name, track.singer, track.album);
    }

    /**
     * 合并卡是否被成人屏蔽：卡名/歌手/专辑命中，或任一候选命中。
     * 展示/补搜目标的整卡判定用它；要保留卡内干净候选时走
     * pruneAdultTrack 先剔除 explicit 候选，不要整卡丢弃干净版。
     */
    public static boolean isAdultBlockedTrack(UnifiedTrack track) {
        if (track == null || !AdultFilter.isEnabled()) return false;
        if (hasExplicitMarker(track.name, track.album)
                || AdultFilter.matchesExplicit(track.name, track.singer, track.album)) {
            return true;
        }
        for (Candidate candidate : track.candidates) {
            if (candidate != null && isAdultBlockedTrack(candidate.track)) return true;
        }
        return false;
    }

    /**
     * 已存条目（已下载/收藏/最近/旧队列）是否被成人屏蔽：代表名/歌手/专辑
     * 或 explicit 标记命中即算；代表名干净但候选全是 explicit 版也算
     * （标题虽干净，点开无干净音频可播/可下，列表层整条不展示）。
     * 代表名干净且混有干净候选时不算：干净版独立保留可播，explicit
     * 候选由解析层（resolveSync）与下载选源（downloadableTrack）剔除。
     * 只做展示/播放/下载判定，不删文件与存储，关屏蔽后原样恢复。
     */
    public static boolean isAdultBlockedStoredTrack(MusicTrack track) {
        if (track == null || !AdultFilter.isEnabled()) return false;
        if (isAdultBlockedTrack(track)) return true;
        List<MusicTrack> candidates = track.candidates();
        if (candidates.isEmpty()) return false;
        for (MusicTrack candidate : candidates) {
            if (candidate != null && !isAdultBlockedTrack(candidate)) return false;
        }
        return true;
    }

    /**
     * 下载选源：被屏蔽条目返回 null（不下载）；无候选或候选无 explicit
     * 时原样返回（音质偏好/线路选择不变）；候选混有 explicit 版时改下
     * 第一个干净候选——代表曲可能正是 explicit 候选的拷贝（卡名被干净
     * 名覆盖、标记丢失），直解代表曲会把 explicit 全曲下下来。
     * 干净候选沿用代表曲的干净歌名/歌手/封面作文件名与下载记录。
     */
    public static MusicTrack downloadableTrack(MusicTrack track) {
        if (track == null || isAdultBlockedStoredTrack(track)) return null;
        List<MusicTrack> candidates = track.candidates();
        boolean hasBlocked = false;
        MusicTrack clean = null;
        for (MusicTrack candidate : candidates) {
            if (candidate == null) continue;
            if (isAdultBlockedTrack(candidate)) hasBlocked = true;
            else if (clean == null) clean = candidate;
        }
        if (!hasBlocked || clean == null) return track;
        MusicTrack target = clean.copy();
        target.unifiedCandidates = new ArrayList<>();
        target.localPath = "";
        if (!TextUtils.isEmpty(track.name)) target.name = track.name;
        if (!TextUtils.isEmpty(track.singer)) target.singer = track.singer;
        if (TextUtils.isEmpty(target.album) && !TextUtils.isEmpty(track.album)) {
            target.album = track.album;
        }
        if (TextUtils.isEmpty(target.cover) && !TextUtils.isEmpty(track.cover)) {
            target.cover = track.cover;
        }
        if (target.durationMs <= 0) target.durationMs = track.durationMs;
        return target;
    }

    /**
     * 旧快照/缓存卡的成人修剪：卡名/专辑本身是 explicit 版整卡丢弃；
     * 卡名干净但混有 explicit 候选时只剔除那些候选，干净候选独立保留可播。
     * 剔除过候选时连带丢弃 Apple 徽标（Apple 条目版本无从核对）；
     * 无干净候选返回 null，整卡不上屏。
     * 屏蔽关闭原样返回，关屏蔽后重新搜索 explicit 版照常出现。
     */
    private static UnifiedTrack pruneAdultTrack(UnifiedTrack track) {
        if (track == null || !AdultFilter.isEnabled()) return track;
        if (hasExplicitMarker(track.name, track.album)
                || AdultFilter.matchesExplicit(track.name, track.singer, track.album)) {
            return null;
        }
        List<Candidate> kept = new ArrayList<>();
        for (Candidate candidate : track.candidates) {
            if (candidate != null && !isAdultBlockedTrack(candidate.track)) kept.add(candidate);
        }
        if (kept.size() == track.candidates.size()) return track;
        if (kept.isEmpty()) return null;
        return new UnifiedTrack(track.key, track.name, track.singer, track.album,
                track.cover, track.durationMs, kept, new ArrayList<>(),
                track.sourceOrder);
    }

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(8, runnable -> {
        Thread thread = new Thread(runnable, "music-unified");
        thread.setDaemon(true);
        return thread;
    });
    /** 同一站点的 SiteApi 调用串行化（脚本站 spider 非线程安全），不同站点并行。 */
    private static final Map<String, Object> SITE_LOCKS = new ConcurrentHashMap<>();
    /** 补搜专用池：并发封顶 4，不挤占主池的搜索/解析；队列里的过期单元靠截止检查跳过。 */
    private static final ExecutorService BACKFILL_EXECUTOR = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "music-backfill");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 繁→简常用字（歌手名/歌名高频字，港区 Apple 与国内源对齐用；只在聚合搜索的
     * 相关性/匹配规范化里用，不动全局 {@link #normalize}，TV/热歌合并口径不变）。
     * 形如「繁简」成对，新增直接往串里加一对即可。
     */
    private static final Map<Character, Character> TRAD_TO_SIMP = new HashMap<>();
    /** 歌手别名：规范化别名 → 规范化主名（跨语言/繁简/艺名，见 registerAliases）。 */
    private static final Map<String, String> SINGER_ALIAS_TO_CANONICAL = new HashMap<>();
    /** 规范化主名 → 全部别名展示名（中文名在前，补搜查询优先用中文名）。 */
    private static final Map<String, List<String>> SINGER_CANONICAL_TO_ALIASES = new HashMap<>();

    static {
        String pairs = "倫伦傑杰鄧邓陳陈張张學学劉刘華华國国榮荣艷艳譚谭詠咏歡欢樂乐愛爱夢梦雲云飛飞"
                + "鳥鸟魚鱼馬马龍龙鳳凤麗丽靜静寧宁遠远邊边還还這这個个們们為为與与於于麼么嗎吗來来"
                + "時时會会說说對对開开關关門门間间聽听見见觀观覺觉讓让過过進进達达運运選选鄉乡裡里後后"
                + "從从當当將将應应該该實实現现發发點点頭头臉脸淚泪傷伤憶忆懷怀戀恋憂忧聲声詞词調调韻韵"
                + "節节臺台湾湾廣广東东語语粵粤閩闽戲戏劇剧場场視视頻频錄录製制專专輯辑單单純纯電电題题"
                + "孫孙蕭萧蘇苏楊杨羅罗謝谢鄭郑馮冯韓韩呂吕蔣蒋龔龚範范葉叶餘余盧卢賈贾韋韦鄒邹湯汤"
                + "畢毕鄔邬齊齐顧顾黃黄鍾钟駱骆藍蓝閔闵顏颜萬万繆缪幹干應应賁贲郁郁諸诸龐庞紀纪項项"
                + "阮阮婁娄喬乔陰阴鬱郁蒼苍雙双聞闻黨党貢贡勞劳酈郦璩璩濮濮壽寿農农溫温莊庄閻阎連连"
                + "習习魚鱼廖廖終终滿满廣广祿禄闕阙東东歐欧師师鞏巩聶聂闞阚簡简饒饶養养須须豐丰關关"
                + "紅红遊游權权蓋盖帥帅緱缑況况歸归晉晋閆闫鄢鄢塗涂欽钦謙谦瀧泷瑋玮鋒锋兒儿綺绮貞贞"
                + "嶽岳賢贤費费麗丽瑩莹穎颖詩诗穎颖";
        for (int i = 0; i + 1 < pairs.length(); i += 2) {
            TRAD_TO_SIMP.put(pairs.charAt(i), pairs.charAt(i + 1));
        }
        // 歌手别名表（可扩展：每行一位歌手，中文名在前、英文/艺名在后）：
        // Apple 美区多为英文名、港区多为繁体名，国内源多为简体名，三边靠此表对齐。
        registerAliases("周杰伦", "周杰倫", "Jay Chou");
        registerAliases("林俊杰", "林俊傑", "JJ Lin");
        registerAliases("邓紫棋", "鄧紫棋", "G.E.M.", "Gem Tang", "邓诗颖");
        registerAliases("陈奕迅", "陳奕迅", "Eason Chan");
        registerAliases("五月天", "Mayday");
        registerAliases("蔡依林", "Jolin Tsai");
        registerAliases("王力宏", "Leehom Wang", "Wang Leehom");
        registerAliases("张学友", "張學友", "Jacky Cheung");
        registerAliases("刘德华", "劉德華", "Andy Lau");
        // Beyond 是乐队名，不与成员黄家驹等同：成员个人作品不并入乐队、反之亦然。
        registerAliases("Beyond");
        registerAliases("孙燕姿", "孫燕姿", "Stefanie Sun");
        registerAliases("张惠妹", "張惠妹", "A-Mei", "阿妹");
        registerAliases("陶喆", "陶喆", "David Tao");
        registerAliases("王菲", "Faye Wong");
        registerAliases("李荣浩", "李榮浩", "Ronghao Li");
        registerAliases("薛之谦", "薛之謙", "Joker Xue");
        registerAliases("汪苏泷", "汪蘇瀧", "Silence Wang");
        registerAliases("许嵩", "許嵩", "Vae Xu");
        registerAliases("华晨宇", "華晨宇", "Hua Chenyu");
        registerAliases("毛不易", "Mao Buyi");
        registerAliases("周深", "Zhou Shen", "Charlie Zhou");
        registerAliases("林宥嘉", "Yoga Lin");
        registerAliases("杨丞琳", "楊丞琳", "Rainie Yang");
        registerAliases("萧敬腾", "蕭敬騰", "Jam Hsiao");
        registerAliases("田馥甄", "Hebe Tien");
        registerAliases("梁静茹", "梁靜茹", "Fish Leong");
        registerAliases("潘玮柏", "潘瑋柏", "Wilber Pan");
        registerAliases("罗志祥", "羅志祥", "Show Lo");
        registerAliases("郭富城", "Aaron Kwok");
        registerAliases("黎明", "Leon Lai");
        registerAliases("张国荣", "張國榮", "Leslie Cheung");
        registerAliases("梅艳芳", "梅艷芳", "Anita Mui");
        registerAliases("谭咏麟", "譚詠麟", "Alan Tam");
        registerAliases("李克勤", "Hacken Lee");
        registerAliases("谢霆锋", "謝霆鋒", "Nicholas Tse");
        registerAliases("容祖儿", "容祖兒", "Joey Yung");
        registerAliases("杨千嬅", "楊千嬅", "Miriam Yeung");
        registerAliases("郑秀文", "鄭秀文", "Sammi Cheng");
        registerAliases("苏打绿", "蘇打綠", "Sodagreen");
        registerAliases("告五人", "Accusefive");
        registerAliases("茄子蛋", "EggPlantEgg");
        registerAliases("蔡健雅", "Tanya Chua");
        registerAliases("黄丽玲", "黃麗玲", "A-Lin");
        registerAliases("徐佳莹", "徐佳瑩", "LaLa Hsu");
        registerAliases("魏如萱", "Waa Wei");
        registerAliases("陈绮贞", "陳綺貞", "Cheer Chen");
        registerAliases("张震岳", "張震嶽", "A-Yue");
        registerAliases("周华健", "周華健", "Wakin Chau");
        registerAliases("任贤齐", "任賢齊", "Richie Jen");
        registerAliases("刘若英", "劉若英", "Rene Liu");
        registerAliases("莫文蔚", "Karen Mok");
        registerAliases("李宗盛", "Jonathan Lee");
        registerAliases("罗大佑", "羅大佑", "Lo Ta-yu");
        registerAliases("伍佰", "Wu Bai");
        registerAliases("谢安琪", "謝安琪", "Kay Tse");
        registerAliases("方大同", "Khalil Fong");
        registerAliases("邓丽君", "鄧麗君", "Teresa Teng");
        registerAliases("蔡琴", "Tsai Chin");
        registerAliases("费玉清", "費玉清", "Fei Yu-ching");
        registerAliases("张宇", "張宇", "Phil Chang");
        registerAliases("动力火车", "動力火車", "Power Station");
        registerAliases("飞儿乐团", "飛兒樂團", "F.I.R.");
        registerAliases("信乐团", "信樂團", "Shin");
    }

    /** 登记一位歌手的全部别名：首个为中文主名，其余为繁体/英文/艺名。 */
    private static void registerAliases(String... names) {
        if (names == null || names.length == 0) return;
        String canonical = relevanceNormalize(names[0]);
        if (canonical.isEmpty()) return;
        List<String> aliases = SINGER_CANONICAL_TO_ALIASES
                .computeIfAbsent(canonical, key -> new ArrayList<>());
        for (String name : names) {
            String norm = relevanceNormalize(name);
            if (norm.isEmpty()) continue;
            SINGER_ALIAS_TO_CANONICAL.put(norm, canonical);
            if (!aliases.contains(name)) aliases.add(name);
        }
    }

    private MusicUnified() {
    }

    // ---------- 令牌与回调 ----------

    /** 请求令牌：cancel 后该请求的全部回调被抑制。UI 在切页/发起新请求时取消旧令牌。 */
    public static final class Token {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        public void cancel() {
            cancelled.set(true);
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    public interface HomeCallback {
        /** 主线程回调；陆续到达多次，最后一次 snapshot.complete=true。 */
        void onUpdate(Home snapshot);

        /** 主线程回调；仅致命错误（如无可用音乐源），此时不再有 onUpdate。 */
        void onError(String message);
    }

    public interface CategoryCallback {
        void onUpdate(CategoryPage snapshot);

        void onError(String message);
    }

    public interface SearchCallback {
        void onUpdate(SearchResult snapshot);

        void onError(String message);
    }

    public interface TracksCallback {
        void onSuccess(List<MusicTrack> tracks);

        void onError(String message);
    }

    public interface ResolveCallback {
        void onSuccess(ResolvedTrack resolved);

        void onError(String message);
    }

    // ---------- 数据模型 ----------

    /** 统一分类（歌单/榜单/歌手/新碟/其它原名）：内部保留每个站对应的 typeId。 */
    public static final class Category {
        public final String id;
        public final String name;
        public final List<SiteCategory> sites;

        Category(String id, String name, List<SiteCategory> sites) {
            this.id = id;
            this.name = name;
            this.sites = sites;
        }
    }

    /**
     * 统一分类在单个来源上的映射：T4 站为真实 siteKey+typeId；
     * 洛雪为伪站点（siteKey="lx:"+platformId，typeId=kind，
     * 如歌单=playlist、榜单=chart、歌手=artist、新碟=album）。
     */
    public static final class SiteCategory {
        public final String siteKey;
        public final String sourceLabel;
        public final String typeId;
        public final String typeName;
        /** 洛雪平台 id（wy/tx/kw/kg/mg）；T4 站为空。 */
        public final String platformId;
        /** {@link #KIND_T4} 或洛雪 kind（playlist/chart/artist/album）。 */
        public final String kind;

        SiteCategory(String siteKey, String sourceLabel, String typeId, String typeName) {
            this(siteKey, sourceLabel, typeId, typeName, "", KIND_T4);
        }

        SiteCategory(String siteKey, String sourceLabel, String typeId, String typeName,
                     String platformId, String kind) {
            this.siteKey = siteKey;
            this.sourceLabel = sourceLabel;
            this.typeId = typeId;
            this.typeName = typeName;
            this.platformId = platformId == null ? "" : platformId;
            this.kind = TextUtils.isEmpty(kind) ? KIND_T4 : kind;
        }

        public boolean isLx() {
            return !platformId.isEmpty();
        }
    }

    /**
     * 混排歌单/榜单/歌手/新碟项：带来源徽标，点开用 {@link #loadTracks(Item, TracksCallback)}。
     * T4 项 vod 为站点原始 Vod；洛雪项 vod 为合成 Vod（id=平台歌单/榜单/歌手/专辑 id，
     * name/pic 已填），platformId/kind 标明平台与类型，description 供 remarks() 展示。
     */
    public static final class Item {
        public final Vod vod;
        public final String siteKey;
        public final String sourceLabel;
        /** 洛雪平台 id（wy/tx/kw/kg/mg）；T4 项为空。 */
        public final String platformId;
        /** {@link #KIND_T4} 或洛雪 kind（playlist/chart/artist/album）。 */
        public final String kind;
        /** 洛雪项简介/曲数等展示文案；T4 项为空，remarks() 回退 vod remarks。 */
        public final String description;
        /** 歌手去重合并的其它来源同一歌手项（不含自身）；未合并为空表。点开时各源歌曲合并去重。 */
        public final List<Item> merged;

        Item(Vod vod, String siteKey, String sourceLabel) {
            this(vod, siteKey, sourceLabel, "", KIND_T4, "");
        }

        Item(Vod vod, String siteKey, String sourceLabel, String platformId, String kind, String description) {
            this(vod, siteKey, sourceLabel, platformId, kind, description, new ArrayList<>());
        }

        Item(Vod vod, String siteKey, String sourceLabel, String platformId, String kind,
             String description, List<Item> merged) {
            this.vod = vod;
            this.siteKey = siteKey;
            this.sourceLabel = sourceLabel;
            this.platformId = platformId == null ? "" : platformId;
            this.kind = TextUtils.isEmpty(kind) ? KIND_T4 : kind;
            this.description = description == null ? "" : description;
            this.merged = merged == null ? new ArrayList<>() : merged;
        }

        /** 合并来源总数（含自身）。 */
        public int mergedCount() {
            return merged.size() + 1;
        }

        public boolean isLx() {
            return !platformId.isEmpty();
        }

        public String id() {
            return vod == null ? "" : vod.getId();
        }

        public String name() {
            return vod == null ? "" : vod.getName();
        }

        public String cover() {
            return vod == null ? "" : vod.getPic();
        }

        public String remarks() {
            if (!description.isEmpty()) return description;
            return vod == null ? "" : vod.getRemarks();
        }

        /** 转现有歌单 UI 模型（徽标另取 sourceLabel）。 */
        public MusicPlaylist toPlaylist() {
            MusicPlaylist playlist = new MusicPlaylist();
            playlist.id = siteKey + "|" + id();
            playlist.name = name();
            playlist.cover = cover();
            playlist.description = remarks();
            return playlist;
        }
    }

    public static final class Home {
        public final List<Category> categories;
        /** 歌单广场混排项（已启用 T4 站首页歌单 + 洛雪歌单/榜单，带来源徽标）。 */
        public final List<Item> items;
        /**
         * 热歌榜歌曲：T4 从首页榜单/歌单详情取、洛雪从榜单取，
         * 同名同歌手合并去重（多源候选保留），带来源徽标与音质提示，
         * 已成人过滤；toPlayableTrack() 可直接进播放队列。无数据时为空表。
         */
        public final List<UnifiedTrack> hotTracks;
        public final List<String> failedSources;
        public final int doneSources;
        public final int totalSources;
        public final boolean complete;

        Home(List<Category> categories, List<Item> items, List<String> failedSources,
             int doneSources, int totalSources, boolean complete) {
            this(categories, items, new ArrayList<>(), failedSources, doneSources, totalSources, complete);
        }

        Home(List<Category> categories, List<Item> items, List<UnifiedTrack> hotTracks,
             List<String> failedSources, int doneSources, int totalSources, boolean complete) {
            this.categories = categories;
            this.items = items;
            this.hotTracks = hotTracks == null ? new ArrayList<>() : hotTracks;
            this.failedSources = failedSources;
            this.doneSources = doneSources;
            this.totalSources = totalSources;
            this.complete = complete;
        }
    }

    public static final class CategoryPage {
        public final Category category;
        public final int page;
        public final List<Item> items;
        public final boolean hasMore;
        public final List<String> failedSources;
        public final int doneSources;
        public final int totalSources;
        public final boolean complete;

        CategoryPage(Category category, int page, List<Item> items, boolean hasMore,
                     List<String> failedSources, int doneSources, int totalSources, boolean complete) {
            this.category = category;
            this.page = page;
            this.items = items;
            this.hasMore = hasMore;
            this.failedSources = failedSources;
            this.doneSources = doneSources;
            this.totalSources = totalSources;
            this.complete = complete;
        }
    }

    /** 一首歌在一个来源上的候选：track 可直接播放解析，qualityRank 越大音质越好。 */
    public static final class Candidate {
        public final MusicTrack track;
        /** "t4" 或 "lx"。 */
        public final String kind;
        public final String sourceLabel;
        public final String qualityLabel;
        public final int qualityRank;
        /**
         * 该候选在来源原始结果里的序号（越小越靠前，源自己的相关性序）；
         * 聚合搜索同档 tiebreak 用，不让歌名字典序覆盖源序。未知为 MAX_VALUE
         * （热歌榜等不走相关性排序的路径不填）。
         */
        public final int sourceOrder;

        Candidate(MusicTrack track, String kind, String sourceLabel, String qualityLabel, int qualityRank) {
            this(track, kind, sourceLabel, qualityLabel, qualityRank, Integer.MAX_VALUE);
        }

        Candidate(MusicTrack track, String kind, String sourceLabel, String qualityLabel,
                  int qualityRank, int sourceOrder) {
            this.track = track;
            this.kind = kind;
            this.sourceLabel = sourceLabel;
            this.qualityLabel = qualityLabel;
            this.qualityRank = qualityRank;
            this.sourceOrder = sourceOrder;
        }
    }

    /**
     * 统一搜索合并后的一首歌：多源候选按音质降序，toPlayableTrack() 给播放队列用。
     * 聚合搜索（手机 opt-in）另带 Apple 信息：匹配上国内源的只挂 appleLabels 徽标；
     * 未匹配的 candidates 为空（isAppleOnly），只作内部补搜目标、不进上屏结果，
     * 补搜到国内源转成可播卡才显示，转不了不显示。
     * TV/首页热歌不走 Apple，appleLabels 恒为空，行为不变。
     */
    public static final class UnifiedTrack {
        public final String key;
        public final String name;
        public final String singer;
        public final String album;
        public final String cover;
        public final long durationMs;
        public final List<Candidate> candidates;
        /** Apple 区徽标（Apple美区/Apple港区/Apple中国区，去重）；无 Apple 结果为空表。 */
        public final List<String> appleLabels;
        /**
         * 来源原始序（各候选/Apple 条目里最靠前的序号，越小越靠前）：
         * 聚合搜索相关性同档时作 tiebreak，保留源自己的相关性序
         * （如 Apple 把原唱排第一时不被歌名长度/字典序顶掉）。未知为 MAX_VALUE。
         */
        public final int sourceOrder;

        UnifiedTrack(String key, String name, String singer, String album, String cover,
                     long durationMs, List<Candidate> candidates) {
            this(key, name, singer, album, cover, durationMs, candidates,
                    new ArrayList<>());
        }

        UnifiedTrack(String key, String name, String singer, String album, String cover,
                     long durationMs, List<Candidate> candidates, List<String> appleLabels) {
            this(key, name, singer, album, cover, durationMs, candidates, appleLabels,
                    Integer.MAX_VALUE);
        }

        UnifiedTrack(String key, String name, String singer, String album, String cover,
                     long durationMs, List<Candidate> candidates, List<String> appleLabels,
                     int sourceOrder) {
            this.key = key;
            this.name = name;
            this.singer = singer;
            this.album = album;
            this.cover = cover;
            this.durationMs = durationMs;
            this.candidates = candidates == null ? new ArrayList<>() : candidates;
            this.appleLabels = appleLabels == null ? new ArrayList<>() : appleLabels;
            this.sourceOrder = sourceOrder;
        }

        /** 有国内源候选可直接全曲播放。 */
        public boolean isPlayable() {
            return !candidates.isEmpty();
        }

        /** 只有 Apple 元数据、无国内源候选：内部补搜目标，不上屏、不可播。 */
        public boolean isAppleOnly() {
            return candidates.isEmpty();
        }

        /** 可直接播放的来源数（徽标「可直接播放 · N源」的 N，按来源去重）。 */
        public int playableSourceCount() {
            return sourceLabels().size();
        }

        /** 来源徽标列表（去重、按候选音质序），如 [小酷, 网易云, 易听]。 */
        public List<String> sourceLabels() {
            List<String> labels = new ArrayList<>();
            for (Candidate candidate : candidates) {
                if (!labels.contains(candidate.sourceLabel)) labels.add(candidate.sourceLabel);
            }
            return labels;
        }

        public String bestQualityLabel() {
            return candidates.isEmpty() ? "" : candidates.get(0).qualityLabel;
        }

        /**
         * 转可播放 MusicTrack：以最高音质候选为代表，全部候选挂在 unifiedCandidates 上，
         * MusicService 解析时自动逐个容灾。放进 MusicPlayer 队列即可。
         */
        public MusicTrack toPlayableTrack() {
            if (candidates.isEmpty()) {
                // Apple 未匹配条目不上屏、不该被点播；仍返回元数据 track 兜底不崩，
                // 队列入口与解析层都会拦下（isAppleOnly），不会播出任何声音。
                MusicTrack appleOnly = new MusicTrack();
                appleOnly.name = name;
                appleOnly.singer = singer;
                appleOnly.album = album;
                appleOnly.cover = cover;
                appleOnly.durationMs = durationMs;
                appleOnly.source = "apple";
                appleOnly.sourceLabel = appleLabels.isEmpty() ? "Apple" : appleLabels.get(0);
                return appleOnly;
            }
            MusicTrack playable = candidates.get(0).track.copy();
            if (!TextUtils.isEmpty(name)) playable.name = name;
            if (!TextUtils.isEmpty(singer)) playable.singer = singer;
            if (TextUtils.isEmpty(playable.album) && !TextUtils.isEmpty(album)) playable.album = album;
            if (TextUtils.isEmpty(playable.cover) && !TextUtils.isEmpty(cover)) playable.cover = cover;
            if (playable.durationMs <= 0) playable.durationMs = durationMs;
            playable.sourceLabel = candidates.get(0).sourceLabel;
            playable.qualityLabel = candidates.get(0).qualityLabel;
            ArrayList<MusicTrack> attached = new ArrayList<>();
            for (Candidate candidate : candidates) {
                if (attached.size() >= MAX_CANDIDATES_PER_TRACK) break;
                MusicTrack copy = candidate.track.copy();
                copy.unifiedCandidates = new ArrayList<>();
                attached.add(copy);
            }
            playable.unifiedCandidates = attached;
            return playable;
        }
    }

    public static final class SearchResult {
        public final String keyword;
        public final List<UnifiedTrack> tracks;
        public final List<String> failedSources;
        public final int doneSources;
        public final int totalSources;
        public final boolean complete;
        /** 聚合搜索补搜进行中（主源已全到、未匹配条目正在补可播源）；complete 此时为 false。 */
        public final boolean backfilling;
        /**
         * Apple 未匹配条目（相关性序）：只供内部补搜选目标，不进 tracks 上屏；
         * 补搜转可播后以国内卡形态出现在后续快照 tracks 里。
         */
        final List<UnifiedTrack> appleOnlyTargets;
        /**
         * 当前无可用国内源（已启用音乐站为空且无已启用洛雪源）：聚合搜索
         * 只剩 Apple 元数据、转不了可播，0 首时 UI 据此说明原因，
         * 不只显示「这里什么都没有」。快照时现读启停状态。
         */
        public final boolean noPlayableSource;

        SearchResult(String keyword, List<UnifiedTrack> tracks, List<String> failedSources,
                     int doneSources, int totalSources, boolean complete) {
            this(keyword, tracks, failedSources, doneSources, totalSources, complete, false,
                    new ArrayList<>(), false);
        }

        SearchResult(String keyword, List<UnifiedTrack> tracks, List<String> failedSources,
                     int doneSources, int totalSources, boolean complete, boolean backfilling,
                     List<UnifiedTrack> appleOnlyTargets, boolean noPlayableSource) {
            this.keyword = keyword;
            this.tracks = tracks;
            this.appleOnlyTargets = appleOnlyTargets == null ? new ArrayList<>() : appleOnlyTargets;
            this.failedSources = failedSources;
            this.doneSources = doneSources;
            this.totalSources = totalSources;
            this.complete = complete;
            this.backfilling = backfilling;
            this.noPlayableSource = noPlayableSource;
        }
    }

    /** 容灾解析成功结果：直链 + 实际命中的候选/来源/音质（UI 可提示"已切换到易听·无损"）。 */
    public static final class ResolvedTrack {
        public final MusicT4.Resolved resolved;
        public final MusicTrack candidate;
        public final String sourceLabel;
        public final String qualityLabel;

        ResolvedTrack(MusicT4.Resolved resolved, MusicTrack candidate, String sourceLabel, String qualityLabel) {
            this.resolved = resolved;
            this.candidate = candidate;
            this.sourceLabel = sourceLabel;
            this.qualityLabel = qualityLabel;
        }
    }

    // ---------- 已启用源过滤（停用即不展示，含旧快照/在途请求） ----------

    /** 当前已启用点播音乐站 key 集合（每次现读启停状态，不吃旧快照）。 */
    private static Set<String> enabledSiteKeys() {
        Set<String> keys = new HashSet<>();
        for (Site site : MusicT4.audioSites()) keys.add(site.getKey());
        return keys;
    }

    /** 分类映射只保留当前已启用来源：T4 站须启用，洛雪伪站点须有启用洛雪源。 */
    private static Category enabledCategory(Category category) {
        if (category == null) return null;
        Set<String> keys = enabledSiteKeys();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        List<SiteCategory> kept = new ArrayList<>();
        for (SiteCategory siteCategory : category.sites) {
            if (siteCategory.isLx() ? lxEnabled : keys.contains(siteCategory.siteKey)) kept.add(siteCategory);
        }
        return kept.size() == category.sites.size() ? category
                : new Category(category.id, category.name, kept);
    }

    private static boolean isItemEnabled(Item item, Set<String> keys, boolean lxEnabled) {
        if (item == null) return false;
        if (item.isLx() ? lxEnabled : keys.contains(item.siteKey)) return true;
        // 合并歌手主项停用但其它来源启用时整卡仍可用（展示前用 pruneDisabledItem 重建徽标）。
        if (item.merged != null) {
            for (Item other : item.merged) {
                if (other != null && (other.isLx() ? lxEnabled : keys.contains(other.siteKey))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 该混排项的来源当前是否已启用（UI 过滤分页旧页/恢复缓存用，现读启停状态）。 */
    public static boolean isItemEnabled(Item item) {
        return isItemEnabled(item, enabledSiteKeys(), MusicSourceManager.hasEnabledSources());
    }

    private static boolean isCandidateEnabled(Candidate candidate, Set<String> keys, boolean lxEnabled) {
        if (candidate == null || candidate.track == null) return false;
        return "lx".equals(candidate.kind) ? lxEnabled : keys.contains(candidate.track.t4SiteKey);
    }

    /**
     * 修剪混排项到当前已启用来源：合并歌手（merged）里停用的来源从徽标/源数里剔除，
     * 主项停用但其它来源启用时提升第一个启用来源为主项（整卡不消失、也不挂停用徽标）；
     * 全部来源停用返回 null。UI 恢复分页旧页/首页缓存上屏前必须过一遍，
     * 只用 {@link #isItemEnabled(Item)} 过滤会留下停用源的合并徽标。
     */
    public static Item pruneDisabledItem(Item item) {
        return pruneDisabledItem(item, enabledSiteKeys(), MusicSourceManager.hasEnabledSources());
    }

    /** 批量修剪混排项（启停状态只读一次），返回新列表，停用项剔除、合并徽标重建。 */
    public static List<Item> pruneDisabledItems(List<Item> items) {
        List<Item> result = new ArrayList<>();
        if (items == null) return result;
        Set<String> keys = enabledSiteKeys();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        for (Item item : items) {
            Item pruned = pruneDisabledItem(item, keys, lxEnabled);
            if (pruned != null) result.add(pruned);
        }
        return result;
    }

    private static Item pruneDisabledItem(Item item, Set<String> keys, boolean lxEnabled) {
        if (item == null) return null;
        List<Item> sources = new ArrayList<>();
        sources.add(item);
        if (item.merged != null) sources.addAll(item.merged);
        List<Item> kept = new ArrayList<>();
        for (Item source : sources) {
            if (isItemEnabled(source, keys, lxEnabled)) kept.add(source);
        }
        if (kept.isEmpty()) return null;
        if (kept.size() == sources.size()) return item;
        Item primary = kept.get(0);
        List<Item> others = new ArrayList<>();
        for (int i = 1; i < kept.size(); i++) {
            Item other = kept.get(i);
            others.add(new Item(other.vod, other.siteKey, other.sourceLabel,
                    other.platformId, other.kind, other.description));
        }
        String label;
        if (primary == item) {
            // 主项保留：原徽标是各源短名拼串，摘掉停用来源的短名。
            List<String> labels = new ArrayList<>();
            for (String part : (item.sourceLabel == null ? "" : item.sourceLabel).split("·")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty() && !labels.contains(trimmed)) labels.add(trimmed);
            }
            for (Item source : sources) {
                if (kept.contains(source)) continue;
                boolean labelKept = false;
                for (Item keptSource : kept) {
                    if (source.sourceLabel != null && source.sourceLabel.equals(keptSource.sourceLabel)) labelKept = true;
                }
                if (!labelKept) labels.remove(source.sourceLabel);
            }
            if (labels.isEmpty() && !TextUtils.isEmpty(primary.sourceLabel)) {
                labels.add(primary.sourceLabel);
            }
            label = String.join("·", labels);
        } else {
            List<String> labels = new ArrayList<>();
            for (Item source : kept) {
                if (!TextUtils.isEmpty(source.sourceLabel) && !labels.contains(source.sourceLabel)) {
                    labels.add(source.sourceLabel);
                }
            }
            label = String.join("·", labels);
        }
        String description;
        if (kept.size() > 1) description = "歌手 · " + kept.size() + "个源";
        else if (primary != item) description = primary.description;
        else description = KIND_ARTIST.equals(item.kind) || item.isLx() ? "歌手" : "";
        String cover = "";
        for (Item source : kept) {
            if (!TextUtils.isEmpty(source.cover())) {
                cover = source.cover();
                break;
            }
        }
        Vod vod = new Vod();
        vod.setId(primary.id());
        vod.setName(primary.name());
        vod.setPic(cover);
        return new Item(vod, primary.siteKey, label, primary.platformId, primary.kind,
                description, others);
    }

    /** 修剪热歌/搜索合并歌曲：停用来源候选剔除（徽标随之消失），全停用返回 null。 */
    public static UnifiedTrack pruneDisabledTrack(UnifiedTrack track) {
        return pruneDisabledTrack(track, enabledSiteKeys(),
                MusicSourceManager.hasEnabledSources());
    }

    private static UnifiedTrack pruneDisabledTrack(UnifiedTrack track,
                                                   Set<String> keys, boolean lxEnabled) {
        if (track == null || track.candidates == null) return null;
        // 旧快照先过成人修剪：explicit 候选剔除、explicit 卡整卡丢弃，
        // 干净候选保留（屏蔽开启后切回旧列表也不残留 explicit 版）。
        track = pruneAdultTrack(track);
        if (track == null) return null;
        List<Candidate> kept = new ArrayList<>();
        for (Candidate candidate : track.candidates) {
            if (isCandidateEnabled(candidate, keys, lxEnabled)) kept.add(candidate);
        }
        // 国内候选全停用：整卡不上屏（Apple 元数据不能单独成卡播放）。
        if (kept.isEmpty()) return null;
        if (kept.size() == track.candidates.size()) return track;
        String cover = track.cover;
        for (Candidate candidate : kept) {
            if (!TextUtils.isEmpty(candidate.track.effectiveCover())) {
                cover = candidate.track.effectiveCover();
                break;
            }
        }
        return new UnifiedTrack(track.key, track.name, track.singer, track.album,
                cover, track.durationMs, kept, track.appleLabels, track.sourceOrder);
    }

    /** 批量修剪合并歌曲列表（首页热歌缓存恢复/上屏前用）。 */
    public static List<UnifiedTrack> pruneDisabledTracks(List<UnifiedTrack> tracks) {
        List<UnifiedTrack> result = new ArrayList<>();
        if (tracks == null) return result;
        Set<String> keys = enabledSiteKeys();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        for (UnifiedTrack track : tracks) {
            UnifiedTrack pruned = pruneDisabledTrack(track, keys, lxEnabled);
            if (pruned != null) result.add(pruned);
        }
        return result;
    }

    private static boolean isTrackSourceEnabled(MusicTrack track, Set<String> keys, boolean lxEnabled) {
        if (track == null) return false;
        if (track.isLocal()) return true;
        // 无可播源的 Apple 条目（旧队列/收藏/最近）修剪时直接剔除。
        if (track.isAppleOnly()) return false;
        return track.isT4() ? keys.contains(track.t4SiteKey) : lxEnabled;
    }

    /**
     * 修剪可播放歌曲（热歌队列/每日推荐缓存）：统一候选里停用来源剔除，
     * 代表候选停用时换第一个启用候选作代表（徽标/解析都不再指向停用源）；
     * 无候选的单源歌曲来源停用返回 null，本地下载歌曲恒保留。
     */
    public static MusicTrack prunePlayableTrack(MusicTrack track) {
        return prunePlayableTrack(track, enabledSiteKeys(),
                MusicSourceManager.hasEnabledSources());
    }

    private static MusicTrack prunePlayableTrack(MusicTrack track,
                                                 Set<String> keys, boolean lxEnabled) {
        if (track == null) return null;
        List<MusicTrack> candidates = track.candidates();
        if (candidates.isEmpty()) {
            // 单源旧队列/缓存：explicit 版屏蔽开启时不保留（本地下载同口径，
            // 只修剪队列展示、不删文件，关屏蔽后恢复）；干净版照旧按源启停。
            if (isAdultBlockedTrack(track)) return null;
            return track.isLocal() || isTrackSourceEnabled(track, keys, lxEnabled)
                    ? track : null;
        }
        List<MusicTrack> kept = new ArrayList<>();
        for (MusicTrack candidate : candidates) {
            if (isAdultBlockedTrack(candidate)) continue;
            if (candidate.isLocal() || isTrackSourceEnabled(candidate, keys, lxEnabled)) {
                kept.add(candidate);
            }
        }
        if (kept.isEmpty()) return null;
        boolean representativeBlocked = AdultFilter.isEnabled()
                && (hasExplicitMarker(track.name, track.album)
                || AdultFilter.matchesExplicit(track.name, track.singer, track.album));
        if (kept.size() == candidates.size() && !representativeBlocked) return track;
        MusicTrack playable = kept.get(0).copy();
        // 代表名是 explicit 版而候选干净时用候选自己的干净歌名/歌手，
        // 不拿 explicit 卡名包装干净音频，也不反过来。
        if (!representativeBlocked && !TextUtils.isEmpty(track.name)) {
            playable.name = track.name;
        }
        if (!representativeBlocked && !TextUtils.isEmpty(track.singer)) {
            playable.singer = track.singer;
        }
        if (!representativeBlocked && TextUtils.isEmpty(playable.album)
                && !TextUtils.isEmpty(track.album)) {
            playable.album = track.album;
        }
        if (TextUtils.isEmpty(playable.cover) && !TextUtils.isEmpty(track.cover)) {
            playable.cover = track.cover;
        }
        if (playable.durationMs <= 0) playable.durationMs = track.durationMs;
        playable.sourceLabel = kept.get(0).sourceLabel;
        playable.qualityLabel = kept.get(0).qualityLabel;
        ArrayList<MusicTrack> attached = new ArrayList<>();
        for (MusicTrack candidate : kept) {
            MusicTrack copy = candidate.copy();
            copy.unifiedCandidates = new ArrayList<>();
            attached.add(copy);
        }
        playable.unifiedCandidates = attached;
        return playable;
    }

    /** 批量修剪可播放队列（每日推荐/热歌榜缓存上屏与点播前用）。 */
    public static List<MusicTrack> prunePlayableTracks(List<MusicTrack> tracks) {
        List<MusicTrack> result = new ArrayList<>();
        if (tracks == null) return result;
        Set<String> keys = enabledSiteKeys();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        for (MusicTrack track : tracks) {
            MusicTrack pruned = prunePlayableTrack(track, keys, lxEnabled);
            if (pruned != null) result.add(pruned);
        }
        return result;
    }

    // ---------- 首页混排 ----------

    /**
     * 并行拉首页：全部已启用音乐站（配置源+脚本源汇入多选，含手动启用的非正规站）
     * 的分类与首页歌单，加上洛雪五平台歌单/榜单（仅有已启用洛雪源时）；
     * 分类按名合并（歌单/榜单/歌手/新碟优先序，洛雪以伪站点并入同一分类），
     * 歌单广场按源轮转混排，热歌榜歌曲汇总到 {@link Home#hotTracks}。
     * 只有洛雪、没有已启用 T4 站时照常返回歌单广场与热歌榜，不报无源；
     * 两边都没有才 onError。陆续 onUpdate，单源失败只记 failedSources。
     */
    public static Token loadHome(HomeCallback callback) {
        Token token = new Token();
        List<Site> sites = MusicT4.audioSites();
        boolean lxEnabled = MusicSourceManager.hasEnabledSources();
        List<MusicPlatforms.Platform> platforms = lxEnabled ? MusicPlatforms.all() : new ArrayList<>();
        if (sites.isEmpty() && platforms.isEmpty()) {
            postError(token, () -> callback.onError("暂无可用音乐源，请在设置中启用音乐站或导入洛雪音源"));
            return token;
        }
        HomeState state = new HomeState(sites, platforms);
        for (int i = 0; i < sites.size(); i++) {
            int index = i;
            Site site = sites.get(i);
            EXECUTOR.execute(() -> {
                List<Class> types = new ArrayList<>();
                List<Item> items = new ArrayList<>();
                List<Candidate> hot = new ArrayList<>();
                String failure = null;
                try {
                    // 发起后被停用的站不再拉取（快照层还会再过滤一遍）。
                    if (!MusicT4.isSiteEnabled(site)) throw new IOException("已停用");
                    Result result = siteCall(site.getKey(), () -> SiteApi.homeContent(site));
                    if (result != null) {
                        if (result.getTypes() != null) types.addAll(result.getTypes());
                        items.addAll(toItems(site, result.getList()));
                    }
                    hot.addAll(hotFromT4(site, items));
                } catch (Exception e) {
                    // 已停用不是失败，不进 failedSources 误报。
                    if (MusicT4.isSiteEnabled(site)) {
                        failure = MusicT4.shortName(site) + "：" + messageOf(e);
                    }
                }
                Home snapshot;
                synchronized (state) {
                    state.types.set(index, types);
                    state.items.set(index, items);
                    state.hot.set(index, hot);
                    if (failure != null) state.failures.put(site.getKey(), failure);
                    state.done++;
                    snapshot = state.snapshot();
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        for (int i = 0; i < platforms.size(); i++) {
            int index = sites.size() + i;
            MusicPlatforms.Platform platform = platforms.get(i);
            EXECUTOR.execute(() -> {
                List<Item> items = new ArrayList<>();
                List<Candidate> hot = new ArrayList<>();
                String failure = null;
                try {
                    // 发起后洛雪被全部停用则不再拉平台数据（快照层还会再过滤）。
                    if (MusicSourceManager.hasEnabledSources()) {
                        LxHome lx = loadLxHome(platform);
                        items.addAll(lx.items);
                        hot.addAll(lx.hot);
                        failure = lx.failure;
                    }
                } catch (Exception e) {
                    if (MusicSourceManager.hasEnabledSources()) {
                        failure = platform.name + "：" + messageOf(e);
                    }
                }
                Home snapshot;
                synchronized (state) {
                    state.items.set(index, items);
                    state.hot.set(index, hot);
                    if (failure != null) state.failures.put(LX_SITE_PREFIX + platform.id, failure);
                    state.done++;
                    snapshot = state.snapshot();
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        return token;
    }

    /** 单个洛雪平台的首页数据：歌单+榜单混排项与热歌榜候选。 */
    private static final class LxHome {
        final List<Item> items = new ArrayList<>();
        final List<Candidate> hot = new ArrayList<>();
        String failure;
    }

    /**
     * 拉一个洛雪平台的歌单/榜单与热歌榜歌曲（后台线程）。
     * 歌单、榜单各自容错：一边失败另一边照常；两边都失败才记 failure，
     * 平台明确不支持（咪咕歌单/榜单）不算失败、不进 failedSources。
     */
    private static LxHome loadLxHome(MusicPlatforms.Platform platform) {
        LxHome home = new LxHome();
        List<Item> playlists = new ArrayList<>();
        List<Item> charts = new ArrayList<>();
        List<MusicChart> chartBeans = new ArrayList<>();
        String playlistFailure = null;
        String chartFailure = null;
        try {
            List<MusicPlaylist> beans = MusicPlatforms.api(platform.id).playlists();
            if (beans != null) {
                for (MusicPlaylist bean : beans) {
                    if (bean == null) continue;
                    if (playlists.size() >= MAX_HOME_PLAYLISTS_PER_PLATFORM) break;
                    Item item = lxItem(platform, KIND_PLAYLIST, bean.id, bean.name, bean.cover,
                            describe(bean.description, bean.trackCount));
                    if (item != null) playlists.add(item);
                }
            }
        } catch (Exception e) {
            playlistFailure = messageOf(e);
        }
        try {
            List<MusicChart> beans = MusicPlatforms.api(platform.id).charts();
            if (beans != null) {
                chartBeans.addAll(beans);
                for (MusicChart bean : beans) {
                    if (bean == null) continue;
                    if (charts.size() >= MAX_HOME_CHARTS_PER_PLATFORM) break;
                    Item item = lxItem(platform, KIND_CHART, bean.id, bean.name, bean.cover,
                            describe(bean.description, bean.trackCount));
                    if (item != null) charts.add(item);
                }
            }
        } catch (Exception e) {
            chartFailure = messageOf(e);
        }
        List<List<Item>> perKind = new ArrayList<>();
        perKind.add(playlists);
        perKind.add(charts);
        home.items.addAll(interleave(perKind));
        home.hot.addAll(hotFromLx(platform, chartBeans));
        if (home.items.isEmpty() && playlistFailure != null && chartFailure != null
                && !isUnsupported(playlistFailure) && !isUnsupported(chartFailure)) {
            home.failure = platform.name + "：" + chartFailure;
        }
        return home;
    }

    /** T4 热歌榜：优先首页榜单/热歌类歌单详情，没有则取第一个首页歌单详情；失败返回空。 */
    private static List<Candidate> hotFromT4(Site site, List<Item> homeItems) {
        List<Candidate> hot = new ArrayList<>();
        Item target = null;
        for (Item item : homeItems) {
            if (isHotName(item.name())) {
                target = item;
                break;
            }
        }
        if (target == null && !homeItems.isEmpty()) target = homeItems.get(0);
        if (target == null) return hot;
        try {
            String label = MusicT4.shortName(site);
            for (MusicTrack track : tracksSync(target)) {
                if (hot.size() >= MAX_HOT_TRACKS_PER_SOURCE) break;
                String quality = TextUtils.isEmpty(track.qualityLabel) ? "自动音质" : track.qualityLabel;
                hot.add(new Candidate(track, "t4", label, quality, candidateRank(track)));
            }
        } catch (Exception ignored) {
            // 热歌榜取不到不拖垮首页，歌单广场照常展示。
        }
        return hot;
    }

    /** 洛雪热歌榜：优先热歌/热播/飙升类榜单，没有则取第一个榜单；失败返回空。 */
    private static List<Candidate> hotFromLx(MusicPlatforms.Platform platform, List<MusicChart> charts) {
        List<Candidate> hot = new ArrayList<>();
        MusicChart target = null;
        for (MusicChart chart : charts) {
            if (chart != null && !TextUtils.isEmpty(chart.id) && isHotName(chart.name)) {
                target = chart;
                break;
            }
        }
        if (target == null) {
            for (MusicChart chart : charts) {
                if (chart != null && !TextUtils.isEmpty(chart.id)) {
                    target = chart;
                    break;
                }
            }
        }
        if (target == null) return hot;
        try {
            List<MusicTrack> tracks = MusicPlatforms.api(platform.id).playlistTracks(target.id);
            hot.addAll(lxCandidates(platform, tracks, target.cover));
        } catch (Exception ignored) {
            // 同 T4：热歌榜失败不记源失败，歌单/榜单项照常展示。
        }
        return hot;
    }

    private static boolean isHotName(String name) {
        if (TextUtils.isEmpty(name)) return false;
        return name.contains("热歌") || name.contains("热播") || name.contains("热门")
                || name.contains("飙升") || name.contains("榜单") || name.contains("排行榜")
                || name.contains("排行") || name.contains("流行");
    }

    /** 平台明确不支持某类数据（咪咕歌单/榜单/歌手/新碟）：不算源失败。 */
    private static boolean isUnsupported(String message) {
        return message != null && message.contains("暂不支持");
    }

    private static String describe(String description, long trackCount) {
        String text = description == null ? "" : description.trim();
        if (trackCount > 0) text = text.isEmpty() ? trackCount + "首" : text + " · " + trackCount + "首";
        return text;
    }

    private static final class HomeState {
        final List<Site> sites;
        final List<MusicPlatforms.Platform> platforms;
        final List<List<Class>> types = new ArrayList<>();
        final List<List<Item>> items = new ArrayList<>();
        final List<List<Candidate>> hot = new ArrayList<>();
        /** 失败源按 siteKey（洛雪为 lx:平台）记，快照时停用的源不再报失败名。 */
        final Map<String, String> failures = new LinkedHashMap<>();
        int done;

        HomeState(List<Site> sites, List<MusicPlatforms.Platform> platforms) {
            this.sites = sites;
            this.platforms = platforms;
            for (int i = 0; i < sites.size(); i++) types.add(new ArrayList<>());
            for (int i = 0; i < sites.size() + platforms.size(); i++) {
                items.add(new ArrayList<>());
                hot.add(new ArrayList<>());
            }
        }

        int total() {
            return sites.size() + platforms.size();
        }

        /** 调用方须持有 this 锁。分类合并与混排每次按源固定序重建，顺序不随到达先后漂移。 */
        Home snapshot() {
            // 现读启停状态：请求发起后被停用的源，其分类/歌单/热歌都不进快照。
            Set<String> enabledKeys = enabledSiteKeys();
            boolean lxEnabled = MusicSourceManager.hasEnabledSources();
            Map<String, CategoryBuilder> builders = new LinkedHashMap<>();
            int seq = 0;
            for (int i = 0; i < sites.size(); i++) {
                Site site = sites.get(i);
                if (!enabledKeys.contains(site.getKey())) continue;
                boolean regular = MusicT4.isRegularSite(site);
                for (Class type : types.get(i)) {
                    if (type == null || TextUtils.isEmpty(type.getTypeId())) continue;
                    String typeName = type.getTypeName() == null ? "" : type.getTypeName().trim();
                    if (typeName.isEmpty()) continue;
                    // 正规站里的非正规分类（跳舞/戏曲等）仍隐藏；
                    // 已手动启用的非正规站，其分类照常展示。
                    if (regular && MusicT4.isExcludedName(typeName)) continue;
                    String unifiedName = unifiedCategoryName(typeName);
                    CategoryBuilder builder = builders.computeIfAbsent(unifiedName,
                            name -> new CategoryBuilder(name, categoryRank(name)));
                    builder.sites.putIfAbsent(site.getKey(),
                            new SiteCategory(site.getKey(), MusicT4.shortName(site), type.getTypeId(), typeName));
                }
            }
            // 洛雪伪站点并入歌单/榜单/歌手/新碟：没有 T4 时分类也齐全；
            // 洛雪已全部停用时伪站点分类一并消失。
            for (MusicPlatforms.Platform platform : platforms) {
                if (!lxEnabled) break;
                addLxCategory(builders, "歌单", KIND_PLAYLIST, platform);
                addLxCategory(builders, "榜单", KIND_CHART, platform);
                addLxCategory(builders, "歌手", KIND_ARTIST, platform);
                addLxCategory(builders, "新碟", KIND_ALBUM, platform);
            }
            List<CategoryBuilder> sorted = new ArrayList<>(builders.values());
            sorted.sort(Comparator.comparingInt((CategoryBuilder b) -> b.rank).thenComparingInt(b -> b.seq));
            List<Category> categories = new ArrayList<>();
            for (CategoryBuilder builder : sorted) {
                categories.add(new Category(builder.name, builder.name, new ArrayList<>(builder.sites.values())));
            }
            List<List<Item>> visibleItems = new ArrayList<>();
            List<List<Candidate>> visibleHot = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                boolean sourceEnabled = i < sites.size()
                        ? enabledKeys.contains(sites.get(i).getKey()) : lxEnabled;
                visibleItems.add(sourceEnabled ? items.get(i) : new ArrayList<>());
                visibleHot.add(sourceEnabled ? hot.get(i) : new ArrayList<>());
            }
            List<String> visibleFailures = new ArrayList<>();
            for (Map.Entry<String, String> entry : failures.entrySet()) {
                boolean sourceEnabled = entry.getKey().startsWith(LX_SITE_PREFIX)
                        ? lxEnabled : enabledKeys.contains(entry.getKey());
                if (sourceEnabled) visibleFailures.add(entry.getValue());
            }
            return new Home(categories, pruneDisabledItems(interleave(visibleItems)),
                    pruneDisabledTracks(mergeHot(visibleHot)),
                    visibleFailures, done, total(), done >= total());
        }

        private void addLxCategory(Map<String, CategoryBuilder> builders, String name, String kind,
                                   MusicPlatforms.Platform platform) {
            CategoryBuilder builder = builders.computeIfAbsent(name,
                    key -> new CategoryBuilder(key, categoryRank(key)));
            builder.sites.putIfAbsent(LX_SITE_PREFIX + platform.id,
                    new SiteCategory(LX_SITE_PREFIX + platform.id, platform.name, kind, name, platform.id, kind));
        }
    }

    private static final class CategoryBuilder {
        final String name;
        final int rank;
        final int seq;
        final Map<String, SiteCategory> sites = new LinkedHashMap<>();

        CategoryBuilder(String name, int rank) {
            this(name, rank, rank);
        }

        CategoryBuilder(String name, int rank, int seq) {
            this.name = name;
            this.rank = rank;
            this.seq = seq;
        }
    }

    private static String unifiedCategoryName(String typeName) {
        if (typeName.contains("歌单")) return "歌单";
        if (typeName.contains("榜") || typeName.contains("排行")) return "榜单";
        if (typeName.contains("歌手")) return "歌手";
        if (typeName.contains("新碟") || typeName.contains("专辑")) return "新碟";
        return typeName;
    }

    private static int categoryRank(String unifiedName) {
        switch (unifiedName) {
            case "歌单":
                return 0;
            case "榜单":
                return 1;
            case "歌手":
                return 2;
            case "新碟":
                return 3;
            default:
                return 4;
        }
    }

    /**
     * 热歌榜合并：按源轮转（各源榜首靠前）后同名同歌手去重合并多源候选，
     * 保留首次出现顺序（榜单名次序），上限 {@link #MAX_HOT_TRACKS}。
     */
    private static List<UnifiedTrack> mergeHot(List<List<Candidate>> perSource) {
        List<Candidate> ordered = new ArrayList<>();
        int max = 0;
        for (List<Candidate> candidates : perSource) max = Math.max(max, candidates.size());
        for (int i = 0; i < max; i++) {
            for (List<Candidate> candidates : perSource) {
                if (i < candidates.size()) ordered.add(candidates.get(i));
            }
        }
        Map<String, TrackBuilder> byExact = new LinkedHashMap<>();
        Map<String, TrackBuilder> byName = new LinkedHashMap<>();
        List<TrackBuilder> builders = new ArrayList<>();
        for (Candidate candidate : ordered) {
            MusicTrack track = candidate.track;
            if (isAdultBlockedTrack(track)) continue;
            String nameKey = normalize(track.name);
            if (nameKey.isEmpty()) continue;
            String singerKey = singerKey(track, candidate.sourceLabel);
            TrackBuilder builder = null;
            if (!singerKey.isEmpty()) builder = byExact.get(nameKey + "|" + singerKey);
            if (builder == null) {
                TrackBuilder sameName = byName.get(nameKey);
                if (sameName != null && (singerKey.isEmpty() || sameName.singerKey.isEmpty())) builder = sameName;
            }
            if (builder == null) {
                if (builders.size() >= MAX_HOT_TRACKS) continue;
                builder = new TrackBuilder(nameKey);
                builders.add(builder);
                byName.putIfAbsent(nameKey, builder);
            }
            builder.add(candidate, singerKey);
            if (!builder.singerKey.isEmpty()) byExact.put(nameKey + "|" + builder.singerKey, builder);
        }
        List<UnifiedTrack> result = new ArrayList<>();
        for (TrackBuilder builder : builders) result.add(builder.build());
        return result;
    }

    // ---------- 分类混排 ----------

    /**
     * 并行拉统一分类在各来源的同一页歌单/榜单/歌手/新碟，轮转混排、带徽标，陆续 onUpdate。
     * T4 站走 categoryContent 分页；洛雪伪站点走平台歌单/榜单/歌手/新碟接口
     * （无分页，第一页全量、后续页为空且不贡献 hasMore）。
     * category 应取自最新 Home 快照（首页未 complete 时站点映射可能不全）。
     */
    public static Token loadCategory(Category rawCategory, int page, CategoryCallback callback) {
        Token token = new Token();
        // 旧分类快照可能含已停用源：只拉当前已启用来源，全部停用直接报错不清旧网格靠 UI。
        Category category = enabledCategory(rawCategory);
        if (category == null || category.sites.isEmpty()) {
            postError(token, () -> callback.onError("该分类暂无已启用来源，请在全部源中启用"));
            return token;
        }
        int requestPage = Math.max(1, page);
        CategoryState state = new CategoryState(category.sites);
        for (int i = 0; i < category.sites.size(); i++) {
            int index = i;
            SiteCategory siteCategory = category.sites.get(i);
            EXECUTOR.execute(() -> {
                List<Item> items = new ArrayList<>();
                boolean hasMore = false;
                String failure = null;
                try {
                    if (siteCategory.isLx()) {
                        if (requestPage == 1 && MusicSourceManager.hasEnabledSources()) {
                            items.addAll(lxCategoryItems(siteCategory));
                        }
                    } else if (enabledSiteKeys().contains(siteCategory.siteKey)) {
                        Site site = findSite(siteCategory.siteKey);
                        Result result = siteCall(siteCategory.siteKey, () -> SiteApi.categoryContent(
                                siteCategory.siteKey, siteCategory.typeId, String.valueOf(requestPage), false, new HashMap<>()));
                        if (result != null) {
                            items.addAll(toItems(site, siteCategory, result.getList()));
                            hasMore = result.getPageCount() != null && result.getPageCount() > requestPage;
                        }
                    }
                } catch (Exception e) {
                    // 平台明确不支持（咪咕歌手/新碟等）不记失败，其余源照常。
                    if (!isUnsupported(messageOf(e))) {
                        failure = siteCategory.sourceLabel + "：" + messageOf(e);
                    }
                }
                CategoryPage snapshot;
                synchronized (state) {
                    state.items.set(index, items);
                    state.hasMore.set(index, hasMore);
                    if (failure != null) state.failures.put(siteCategory.siteKey, failure);
                    state.done++;
                    // 在途被停用的源不进快照：其项、失败名与 hasMore 都不算，
                    // 否则停用后还能靠它的 hasMore 翻页、或在提示里看到停用源名。
                    Set<String> enabledKeys = enabledSiteKeys();
                    boolean lxEnabled = MusicSourceManager.hasEnabledSources();
                    List<List<Item>> visible = new ArrayList<>();
                    for (List<Item> perSite : state.items) {
                        List<Item> kept = new ArrayList<>();
                        for (Item item : perSite) {
                            Item pruned = pruneDisabledItem(item, enabledKeys, lxEnabled);
                            if (pruned != null) kept.add(pruned);
                        }
                        visible.add(kept);
                    }
                    boolean visibleHasMore = false;
                    List<String> visibleFailures = new ArrayList<>();
                    for (int j = 0; j < state.siteCategories.size(); j++) {
                        SiteCategory source = state.siteCategories.get(j);
                        boolean sourceEnabled = source.isLx()
                                ? lxEnabled : enabledKeys.contains(source.siteKey);
                        if (!sourceEnabled) continue;
                        if (state.hasMore.get(j)) visibleHasMore = true;
                        String sourceFailure = state.failures.get(source.siteKey);
                        if (sourceFailure != null) visibleFailures.add(sourceFailure);
                    }
                    snapshot = new CategoryPage(enabledCategory(category), requestPage,
                            pruneDisabledItems(isArtistCategory(category)
                                    ? mergeArtists(interleave(visible)) : interleave(visible)),
                            visibleHasMore, visibleFailures, state.done, category.sites.size(),
                            state.done >= category.sites.size());
                }
                post(token, () -> callback.onUpdate(snapshot));
            });
        }
        return token;
    }

    private static final class CategoryState {
        final List<SiteCategory> siteCategories;
        final List<List<Item>> items = new ArrayList<>();
        final List<Boolean> hasMore = new ArrayList<>();
        /** 失败源按 siteKey 记，快照时停用的源不再报失败名。 */
        final Map<String, String> failures = new LinkedHashMap<>();
        int done;

        CategoryState(List<SiteCategory> siteCategories) {
            this.siteCategories = siteCategories;
            for (int i = 0; i < siteCategories.size(); i++) {
                items.add(new ArrayList<>());
                hasMore.add(false);
            }
        }
    }

    // ---------- 歌单歌曲 ----------

    /** 点混排歌单：拉该站详情转歌曲列表（带徽标/音质提示），主线程回调。 */
    public static Token loadTracks(Item item, TracksCallback callback) {
        Token token = new Token();
        if (item == null) {
            postError(token, () -> callback.onError("歌单无效"));
            return token;
        }
        EXECUTOR.execute(() -> {
            try {
                List<MusicTrack> tracks = tracksSync(item);
                post(token, () -> callback.onSuccess(tracks));
            } catch (Exception e) {
                String message = messageOf(e);
                post(token, () -> callback.onError(message));
            }
        });
        return token;
    }

    /**
     * 同步拉歌单/榜单/歌手/新碟歌曲（后台线程调用）：T4 项拉站点详情，
     * 洛雪项按 platformId/kind 拉平台接口；歌曲带 sourceLabel/qualityLabel 徽标。
     */
    public static List<MusicTrack> tracksSync(Item item) throws IOException {
        if (item == null || TextUtils.isEmpty(item.id())) throw new IOException("歌单无效");
        if (!item.merged.isEmpty()) return mergedTracksSync(item);
        return tracksSyncSingle(item);
    }

    /** 合并歌手点开：各来源歌曲轮转混排、同名同歌手去重；单源失败/停用跳过，全失败才报错。 */
    private static List<MusicTrack> mergedTracksSync(Item item) throws IOException {
        List<Item> sources = new ArrayList<>();
        sources.add(item);
        sources.addAll(item.merged);
        List<List<MusicTrack>> perSource = new ArrayList<>();
        String firstError = null;
        for (Item source : sources) {
            try {
                // merged 里的项自身 merged 为空表，走单源拉取不递归。
                perSource.add(tracksSyncSingle(source));
            } catch (Exception e) {
                if (firstError == null) firstError = messageOf(e);
                perSource.add(new ArrayList<>());
            }
        }
        List<MusicTrack> merged = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int max = 0;
        for (List<MusicTrack> tracks : perSource) max = Math.max(max, tracks.size());
        for (int i = 0; i < max; i++) {
            for (List<MusicTrack> tracks : perSource) {
                if (i >= tracks.size()) continue;
                MusicTrack track = tracks.get(i);
                String key = normalize(track.name) + "|" + singerKey(track, track.sourceLabel);
                if (seen.add(key)) merged.add(track);
            }
        }
        if (merged.isEmpty()) {
            throw new IOException(TextUtils.isEmpty(firstError) ? "该歌手暂无歌曲" : firstError);
        }
        return merged;
    }

    private static List<MusicTrack> tracksSyncSingle(Item item) throws IOException {
        // 旧列表里的歌单若来源已停用，不再拉详情（启用后刷新列表即可）。
        if (item.isLx()) {
            if (!MusicSourceManager.hasEnabledSources()) {
                throw new IOException("洛雪音源未启用，请在全部源中启用后重试");
            }
            return lxTracksSync(item);
        }
        if (!enabledSiteKeys().contains(item.siteKey)) {
            throw new IOException("该音乐源未启用，请在全部源中启用后重试");
        }
        Site site = findSite(item.siteKey);
        if (site != null && !site.isEmpty() && MusicT4.isAdultMusicSite(site)) {
            throw new IOException("该来源已被成人过滤屏蔽");
        }
        Result result;
        try {
            result = siteCall(item.siteKey, () -> SiteApi.detailContent(item.siteKey, item.id()));
        } catch (Exception e) {
            throw new IOException(item.sourceLabel + "加载失败：" + messageOf(e));
        }
        Vod detail = result == null ? null : result.getVod();
        if (detail == null || TextUtils.isEmpty(detail.getName())) detail = item.vod;
        String cover = detail != null && !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : item.cover();
        List<MusicTrack> tracks = buildTracks(site, item.sourceLabel, detail, cover);
        if (tracks.isEmpty()) throw new IOException("该歌单暂无歌曲");
        return tracks;
    }

    /** 洛雪项歌曲：歌单/榜单走 playlistTracks（榜单 id 前缀由各平台 api 分流），歌手/新碟走对应接口。 */
    private static List<MusicTrack> lxTracksSync(Item item) throws IOException {
        List<MusicTrack> raw;
        try {
            if (KIND_ARTIST.equals(item.kind)) raw = MusicPlatforms.api(item.platformId).artistTracks(item.id());
            else if (KIND_ALBUM.equals(item.kind)) raw = MusicPlatforms.api(item.platformId).albumTracks(item.id());
            else raw = MusicPlatforms.api(item.platformId).playlistTracks(item.id());
        } catch (Exception e) {
            throw new IOException(item.sourceLabel + "加载失败：" + messageOf(e));
        }
        List<MusicTrack> tracks = new ArrayList<>();
        String quality = MusicSourceManager.hasEnabledSources() ? "洛雪自动" : "洛雪未导入";
        if (raw != null) {
            for (MusicTrack track : raw) {
                if (track == null || TextUtils.isEmpty(track.id) || TextUtils.isEmpty(track.name)) continue;
                if (isAdultBlockedTrack(track)) continue;
                if (TextUtils.isEmpty(track.source)) track.source = item.platformId;
                track.sourceLabel = item.sourceLabel;
                track.qualityLabel = quality;
                if (TextUtils.isEmpty(track.playlistCover)) track.playlistCover = item.cover();
                tracks.add(track);
            }
        }
        if (tracks.isEmpty()) throw new IOException("该歌单暂无歌曲");
        return tracks;
    }

    /** 洛雪伪站点分类项：按 kind 拉平台歌单/榜单/歌手/新碟，成人过滤后转 Item。 */
    private static List<Item> lxCategoryItems(SiteCategory siteCategory) throws IOException {
        MusicPlatforms.Platform platform = new MusicPlatforms.Platform(
                siteCategory.platformId, siteCategory.sourceLabel);
        List<Item> items = new ArrayList<>();
        switch (siteCategory.kind) {
            case KIND_CHART: {
                List<MusicChart> beans = MusicPlatforms.api(platform.id).charts();
                if (beans != null) {
                    for (MusicChart bean : beans) {
                        if (bean == null) continue;
                        Item item = lxItem(platform, KIND_CHART, bean.id, bean.name, bean.cover,
                                describe(bean.description, bean.trackCount));
                        if (item != null) items.add(item);
                    }
                }
                break;
            }
            case KIND_ARTIST: {
                List<MusicArtist> beans = MusicPlatforms.api(platform.id).artists();
                if (beans != null) {
                    for (MusicArtist bean : beans) {
                        if (bean == null) continue;
                        Item item = lxItem(platform, KIND_ARTIST, bean.id, bean.name, bean.cover, "歌手");
                        if (item != null) items.add(item);
                    }
                }
                break;
            }
            case KIND_ALBUM: {
                List<MusicAlbum> beans = MusicPlatforms.api(platform.id).newAlbums();
                if (beans != null) {
                    for (MusicAlbum bean : beans) {
                        if (bean == null) continue;
                        String description = TextUtils.isEmpty(bean.artist)
                                ? describe("", bean.trackCount) : describe(bean.artist, bean.trackCount);
                        Item item = lxItem(platform, KIND_ALBUM, bean.id, bean.name, bean.cover, description);
                        if (item != null) items.add(item);
                    }
                }
                break;
            }
            case KIND_PLAYLIST:
            default: {
                List<MusicPlaylist> beans = MusicPlatforms.api(platform.id).playlists();
                if (beans != null) {
                    for (MusicPlaylist bean : beans) {
                        if (bean == null) continue;
                        Item item = lxItem(platform, KIND_PLAYLIST, bean.id, bean.name, bean.cover,
                                describe(bean.description, bean.trackCount));
                        if (item != null) items.add(item);
                    }
                }
                break;
            }
        }
        return items;
    }

    /**
     * 点分类直接播放：拉分类第一页混排歌单/榜单/歌手/新碟前 limitItems 个
     * （T4 与洛雪伪站点同口径），逐个拉歌曲汇总队列（单项失败跳过）。
     * 主线程回调，队列顺序为混排项序、项内原序。
     */
    public static Token loadCategoryTracks(Category rawCategory, int limitItems, TracksCallback callback) {
        Token token = new Token();
        Category category = enabledCategory(rawCategory);
        if (category == null || category.sites.isEmpty()) {
            postError(token, () -> callback.onError("该分类暂无已启用来源，请在全部源中启用"));
            return token;
        }
        EXECUTOR.execute(() -> {
            try {
                List<List<Item>> perSite = new ArrayList<>();
                for (SiteCategory siteCategory : category.sites) {
                    List<Item> items = new ArrayList<>();
                    try {
                        if (siteCategory.isLx()) {
                            if (MusicSourceManager.hasEnabledSources()) {
                                items.addAll(lxCategoryItems(siteCategory));
                            }
                        } else if (enabledSiteKeys().contains(siteCategory.siteKey)) {
                            Site site = findSite(siteCategory.siteKey);
                            Result result = siteCall(siteCategory.siteKey, () -> SiteApi.categoryContent(
                                    siteCategory.siteKey, siteCategory.typeId, "1", false, new HashMap<>()));
                            if (result != null) items.addAll(toItems(site, siteCategory, result.getList()));
                        }
                    } catch (Exception ignored) {
                        // 单源失败跳过，其余源歌单照常汇总。
                    }
                    perSite.add(items);
                }
                // 拉取期间被停用的源不占 limit 名额、合并歌手徽标也先修剪再拉歌曲。
                List<Item> mixed = pruneDisabledItems(isArtistCategory(category)
                        ? mergeArtists(interleave(perSite)) : interleave(perSite));
                int limit = Math.min(mixed.size(), Math.max(1, limitItems));
                List<MusicTrack> all = new ArrayList<>();
                for (int i = 0; i < limit; i++) {
                    try {
                        all.addAll(tracksSync(mixed.get(i)));
                    } catch (Exception ignored) {
                        // 单个歌单拉取失败跳过，不挡整个分类播放。
                    }
                }
                if (all.isEmpty()) throw new IOException("该分类暂无歌曲");
                post(token, () -> callback.onSuccess(all));
            } catch (Exception e) {
                String message = messageOf(e);
                post(token, () -> callback.onError(message));
            }
        });
        return token;
    }

    /** 详情第一条线路的集数转歌曲（与旧 UI buildTracks 同口径，另加徽标/音质提示/成人复查）。 */
    static List<MusicTrack> buildTracks(Site site, String sourceLabel, Vod detail, String coverUrl) {
        List<MusicTrack> list = new ArrayList<>();
        if (site == null || detail == null) return list;
        List<Flag> flags = detail.getFlags() == null ? new ArrayList<>() : detail.getFlags();
        if (flags.isEmpty()) return list;
        Flag flag = flags.get(0);
        List<Episode> episodes = flag.getEpisodes() == null ? new ArrayList<>() : flag.getEpisodes();
        String label = TextUtils.isEmpty(sourceLabel) ? MusicT4.shortName(site) : sourceLabel;
        for (int i = 0; i < episodes.size(); i++) {
            Episode episode = episodes.get(i);
            if (episode == null || TextUtils.isEmpty(episode.getUrl())) continue;
            String name = TextUtils.isEmpty(episode.getName()) ? detail.getName() : episode.getName();
            // 集名或专辑（详情名）带 explicit 标记都算 explicit 版，合并前过滤；
            // 同容器里的干净版集名不带标记，独立保留。
            if (AdultFilter.isEnabled() && (hasExplicitMarker(name, detail.getName())
                    || AdultFilter.matchesExplicit(name, detail.getActor(),
                    detail.getName()))) continue;
            MusicTrack track = new MusicTrack();
            track.source = "t4";
            track.t4SiteKey = site.getKey();
            track.t4Flag = flag.getFlag();
            track.t4EpisodeUrl = episode.getUrl();
            track.id = site.getKey() + "|" + flag.getFlag() + "|" + episode.getUrl();
            track.name = name;
            track.singer = !TextUtils.isEmpty(detail.getActor()) ? detail.getActor() : label;
            track.album = detail.getName();
            track.cover = !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : coverUrl;
            track.playlistCover = coverUrl;
            track.sourceLabel = label;
            fillFlagOptions(track, flags, i, episode.getName());
            track.qualityLabel = bestFlagName(track);
            list.add(track);
        }
        return list;
    }

    /** 全部线路（音质）挂到歌曲上：各线路按集名优先、序号兜底找同一首。 */
    private static void fillFlagOptions(MusicTrack track, List<Flag> allFlags, int index, String episodeName) {
        for (Flag flag : allFlags) {
            if (flag == null) continue;
            List<Episode> episodes = flag.getEpisodes() == null ? new ArrayList<>() : flag.getEpisodes();
            Episode match = null;
            if (!TextUtils.isEmpty(episodeName)) {
                for (Episode episode : episodes) {
                    if (episode != null && episodeName.equals(episode.getName())) {
                        match = episode;
                        break;
                    }
                }
            }
            if (match == null && index >= 0 && index < episodes.size()) match = episodes.get(index);
            if (match == null || TextUtils.isEmpty(match.getUrl())) continue;
            track.t4FlagNames.add(TextUtils.isEmpty(flag.getShow()) ? flag.getFlag() : flag.getShow());
            track.t4FlagKeys.add(flag.getFlag() == null ? "" : flag.getFlag());
            track.t4FlagUrls.add(match.getUrl());
        }
    }

    private static String bestFlagName(MusicTrack track) {
        String best = "";
        int bestRank = -1;
        if (track.t4FlagNames != null) {
            for (String name : track.t4FlagNames) {
                int rank = MusicT4.qualityRank(name);
                if (rank > bestRank) {
                    bestRank = rank;
                    best = name == null ? "" : name;
                }
            }
        }
        return best;
    }

    // ---------- 统一搜索 ----------

    /**
     * 统一搜索：只搜已启用音乐站（配置源+脚本源汇入多选，含手动启用的非正规站，
     * 搜索结果展开到歌曲级）+ 洛雪五平台（仅有已启用洛雪源时，未导入/全停用不搜），
     * 同名同歌手合并去重，候选保留来源/音质并按音质排序；陆续 onUpdate，
     * 单源失败只记 failedSources。两边都没有可用源时 onError。
     * TV 走此入口，行为与聚合搜索批次前完全一致。
     */
    public static Token search(String keyword, SearchCallback callback) {
        return search(keyword, callback, false);
    }

    /**
     * 聚合搜索（手机先行，includeApple=true 时调用）：在统一搜索基础上并发
     * Apple iTunes 三区（US/HK/CN）元数据，匹配上国内源的挂 Apple 徽标；
     * 未匹配的不上屏，只作补搜目标。排序以相关性为主（见 relevanceKey 字典序），
     * 可播只在同档内排前；首卡即上屏排序第一。
     * 主源全部到达后对前几首未匹配条目补搜国内源（见 MAX_BACKFILL_TRACKS），
     * 首批可播结果先上屏、补搜转可播再更新上屏，转不了的不显示，
     * 补搜期间 snapshot.backfilling=true。
     * Apple 单区超时/失败静默降级（不记 failedSources、不报错）；
     * 国内源全无时只剩补搜目标、无国内源可补，结果为空。
     * 迟到回调与国内源共用同一 Token，页面切走/新搜即丢弃，不自动打开播放。
     */
    public static Token search(String keyword, SearchCallback callback, boolean includeApple) {
        return search(keyword, callback, includeApple, null);
    }

    /**
     * 歌手页聚合搜索：artistFilter 非空时补搜名额只给该歌手的未匹配条目
     * （别名/繁简靠 singerMatches），不被同名歌/合作歌手的条目占掉
     * {@link #MAX_BACKFILL_TRACKS} 个名额导致该歌手歌很少；主搜与上屏
     * 过滤口径不变，仍由歌手页按歌手过滤展示。
     */
    public static Token search(String keyword, SearchCallback callback, boolean includeApple,
                               String artistFilter) {
        return searchInternal(keyword, callback, includeApple, artistFilter, false);
    }

    /**
     * TV 统一搜索 + Apple explicit 抑制：并发 Apple 三区只取 explicit 标记
     * 压住无标记 explicit 国内卡，不挂徽标、不补搜、不改 TV 排序口径，
     * 与手机屏蔽口径一致（未成年人看 TV，宁可过拦）。
     */
    public static Token searchWithAppleSuppression(String keyword, SearchCallback callback) {
        return searchInternal(keyword, callback, true, null, true);
    }

    private static Token searchInternal(String keyword, SearchCallback callback,
                                        boolean includeApple, String artistFilter,
                                        boolean appleSuppressionOnly) {
        Token token = new Token();
        String query = keyword == null ? "" : keyword.trim();
        if (query.isEmpty()) {
            postError(token, () -> callback.onError("请输入搜索关键词"));
            return token;
        }
        List<Site> sites = MusicT4.audioSites();
        List<MusicPlatforms.Platform> platforms = MusicSourceManager.hasEnabledSources()
                ? MusicPlatforms.all() : new ArrayList<>();
        if (sites.isEmpty() && platforms.isEmpty() && !includeApple) {
            postError(token, () -> callback.onError("暂无可用音乐源，请在设置中启用音乐站或导入洛雪音源"));
            return token;
        }
        int appleRegions = includeApple ? AppleMusicApi.COUNTRIES.length : 0;
        SearchState state = new SearchState(sites.size() + platforms.size() + appleRegions,
                includeApple && !appleSuppressionOnly, sites, platforms, artistFilter,
                appleSuppressionOnly);
        for (Site site : sites) {
            EXECUTOR.execute(() -> {
                List<Candidate> found = new ArrayList<>();
                String failure = null;
                try {
                    if (MusicT4.isSiteEnabled(site)) found.addAll(searchSite(site, query));
                } catch (Exception e) {
                    if (MusicT4.isSiteEnabled(site)) {
                        failure = MusicT4.shortName(site) + "：" + messageOf(e);
                    }
                }
                synchronized (state) {
                    state.candidates.addAll(found);
                    if (failure != null) state.failures.put(site.getKey(), failure);
                    state.done++;
                    SearchResult snapshot = afterPrimaryLocked(token, state, callback, query,
                            state.snapshot(query));
                    // 锁内投递：快照生成序即主线程队列序。锁外投递时两线程
                    // 可乱序入队，旧快照覆盖新快照（补搜期 doneSources 不变，
                    // UI 的已搜源数守卫挡不住）。post 只入队不执行回调，无死锁。
                    post(token, () -> callback.onUpdate(snapshot));
                }
            });
        }
        for (MusicPlatforms.Platform platform : platforms) {
            EXECUTOR.execute(() -> {
                List<Candidate> found = new ArrayList<>();
                String failure = null;
                try {
                    if (MusicSourceManager.hasEnabledSources()) {
                        found.addAll(searchPlatform(platform, query));
                    }
                } catch (Exception e) {
                    if (MusicSourceManager.hasEnabledSources()) {
                        failure = platform.name + "：" + messageOf(e);
                    }
                }
                synchronized (state) {
                    state.candidates.addAll(found);
                    if (failure != null) state.failures.put(LX_SITE_PREFIX + platform.id, failure);
                    state.done++;
                    SearchResult snapshot = afterPrimaryLocked(token, state, callback, query,
                            state.snapshot(query));
                    post(token, () -> callback.onUpdate(snapshot));
                }
            });
        }
        if (includeApple) {
            for (String country : AppleMusicApi.COUNTRIES) {
                EXECUTOR.execute(() -> {
                    List<MusicTrack> found = new ArrayList<>();
                    try {
                        found.addAll(searchApple(country, query));
                    } catch (Exception ignored) {
                        // Apple 是补充目录：单区超时/失败静默降级，不记失败源、不报错。
                    }
                    synchronized (state) {
                        state.appleTracks.addAll(found);
                        state.done++;
                        SearchResult snapshot = afterPrimaryLocked(token, state, callback,
                                query, state.snapshot(query));
                        post(token, () -> callback.onUpdate(snapshot));
                    }
                });
            }
        }
        return token;
    }

    /**
     * Apple 单区搜索：成人过滤口径与洛雪平台歌曲一致（明确成人词），不绕过屏蔽；
     * 另加 Apple 自带 explicit 标记（track/collectionExplicitness）。
     * 屏蔽开启时 explicit 条目保留入池、只作抑制标记（attachApple 里压住
     * 同歌名+歌手、无干净版 Apple 条目的国内干净名卡；标记本身不上屏、
     * 不挂徽标、不作补搜目标），仅命中成人词的条目整条丢弃；关闭时
     * explicit 条目恢复正常保留。收藏/最近的既有条目不走这里；explicit
     * 版在解析层另有守卫（见 resolveSync）。
     */
    private static List<MusicTrack> searchApple(String country, String query) throws IOException {
        List<MusicTrack> tracks = AppleMusicApi.search(query, country);
        List<MusicTrack> kept = new ArrayList<>();
        if (tracks == null) return kept;
        for (MusicTrack track : tracks) {
            if (track == null || TextUtils.isEmpty(track.name)) continue;
            if (isAdultBlockedTrack(track) && !isExplicitVersionTrack(track)) continue;
            kept.add(track);
        }
        return kept;
    }

    /** T4 站搜索展开到歌曲：搜索 Vod（歌单/歌手/专辑）逐个拉详情取集，按关键词相关性过滤。 */
    private static List<Candidate> searchSite(Site site, String query) throws Exception {
        Result result = siteCall(site.getKey(), () -> SiteApi.searchContent(site, query, false, "1"));
        List<Candidate> candidates = new ArrayList<>();
        if (result == null || result.getList() == null) return candidates;
        String label = MusicT4.shortName(site);
        String queryNorm = normalize(query);
        Set<String> seen = new HashSet<>();
        int vodCount = 0;
        for (Vod vod : result.getList()) {
            if (vod == null || TextUtils.isEmpty(vod.getId()) || vodCount >= MAX_SEARCH_VODS_PER_SITE) continue;
            if (candidates.size() >= MAX_SEARCH_TRACKS_PER_SITE) break;
            vodCount++;
            Vod detail;
            try {
                Result detailResult = siteCall(site.getKey(), () -> SiteApi.detailContent(site.getKey(), vod.getId()));
                detail = detailResult == null ? null : detailResult.getVod();
            } catch (Exception e) {
                continue;
            }
            if (detail == null || TextUtils.isEmpty(detail.getName())) detail = vod;
            String cover = !TextUtils.isEmpty(detail.getPic()) ? detail.getPic() : vod.getPic();
            boolean containerMatch = containsNormalized(detail.getName(), queryNorm)
                    || containsNormalized(detail.getActor(), queryNorm)
                    || containsNormalized(vod.getName(), queryNorm);
            int vodTracks = 0;
            for (MusicTrack track : buildTracks(site, label, detail, cover)) {
                if (candidates.size() >= MAX_SEARCH_TRACKS_PER_SITE
                        || vodTracks >= MAX_SEARCH_TRACKS_PER_VOD) break;
                parseSingerPrefix(track, detail);
                if (!containerMatch && !containsNormalized(track.name, queryNorm)
                        && !containsNormalized(track.singer, queryNorm)) continue;
                if (!seen.add(track.id)) continue;
                String quality = TextUtils.isEmpty(track.qualityLabel) ? "自动音质" : track.qualityLabel;
                // 原始序 = 本站已入池序号（容器展开序近似站内相关性序），同档 tiebreak 用。
                candidates.add(new Candidate(track, "t4", label, quality, candidateRank(track),
                        candidates.size()));
                vodTracks++;
            }
        }
        return candidates;
    }

    /** 集名形如「歌手 - 歌名」且歌手段与详情演员/歌单名吻合时拆分，助与洛雪结果合并。 */
    private static void parseSingerPrefix(MusicTrack track, Vod detail) {
        if (track == null || TextUtils.isEmpty(track.name) || !track.name.contains(" - ")) return;
        String[] parts = track.name.split(" - ", 2);
        if (parts.length != 2) return;
        String left = parts[0].trim();
        String right = parts[1].trim();
        if (left.isEmpty() || right.isEmpty()) return;
        String actor = detail == null ? "" : detail.getActor();
        String container = detail == null ? "" : detail.getName();
        if (left.equals(actor) || left.equals(container)) {
            track.singer = left;
            track.name = right;
        } else if (right.equals(actor) || right.equals(container)) {
            track.singer = right;
            track.name = left;
        }
    }

    private static List<Candidate> searchPlatform(MusicPlatforms.Platform platform, String query) throws IOException {
        List<MusicTrack> tracks = MusicPlatforms.api(platform.id).search(query);
        List<Candidate> candidates = new ArrayList<>();
        boolean lxUsable = MusicSourceManager.hasEnabledSources();
        String quality = lxUsable ? "洛雪自动" : "洛雪未导入";
        int rank = lxUsable ? 70 : 10;
        if (tracks == null) return candidates;
        for (int i = 0; i < tracks.size(); i++) {
            MusicTrack track = tracks.get(i);
            if (candidates.size() >= MAX_SEARCH_TRACKS_PER_PLATFORM) break;
            if (track == null || TextUtils.isEmpty(track.id) || TextUtils.isEmpty(track.name)) continue;
            if (isAdultBlockedTrack(track)) continue;
            track.sourceLabel = platform.name;
            track.qualityLabel = quality;
            // 原始序 = 平台返回序号（平台自己的相关性序），同档 tiebreak 用。
            candidates.add(new Candidate(track, "lx", platform.name, quality, rank, i));
        }
        return candidates;
    }

    private static final class SearchState {
        final List<Candidate> candidates = new ArrayList<>();
        /** Apple 三区原始条目（聚合搜索才有）；快照时与国内合并结果匹配挂徽标，未匹配作补搜目标。 */
        final List<MusicTrack> appleTracks = new ArrayList<>();
        /** 失败源按 siteKey（洛雪为 lx:平台）记，快照时停用的源不再报失败名。 */
        final Map<String, String> failures = new LinkedHashMap<>();
        final int total;
        /** 聚合搜索（手机）才走新相关性排序/别名合并/补搜；TV 统一搜索口径不变。 */
        final boolean aggregate;
        /** 补搜可用的国内源（与主搜同一批已启用站/平台，执行时再现读启停）。 */
        final List<Site> sites;
        final List<MusicPlatforms.Platform> platforms;
        /** 歌手页补搜过滤（歌手名）；空表示普通搜索，补搜不限歌手。 */
        final String artistFilter;
        /** TV 模式：Apple 条目只作 explicit 抑制标记，不挂徽标/不补搜。 */
        final boolean appleSuppressionOnly;
        int done;
        // ---- 补搜状态（全部在 this 锁内读写）----
        boolean backfillStarted;
        boolean backfilling;
        int backfillPending;
        int backfillPhase;
        /** 补搜软截止时刻；0=首个单元尚未实际启动（排队不计入 25 秒）。 */
        volatile long backfillDeadlineMs;
        /** 看门狗已推 complete：迟到单元收尾时不再重复推同一份快照。 */
        boolean backfillWatchdogFired;
        List<UnifiedTrack> backfillTargets = new ArrayList<>();
        /** 补搜已加入候选的身份集，防两阶段同源同歌重复加入撑大合并。 */
        final Set<String> backfillCandidateIds = new HashSet<>();

        SearchState(int total, boolean aggregate, List<Site> sites,
                    List<MusicPlatforms.Platform> platforms, String artistFilter,
                    boolean appleSuppressionOnly) {
            this.total = total;
            this.aggregate = aggregate;
            this.sites = sites == null ? new ArrayList<>() : sites;
            this.platforms = platforms == null ? new ArrayList<>() : platforms;
            this.artistFilter = artistFilter == null ? "" : artistFilter.trim();
            this.appleSuppressionOnly = appleSuppressionOnly;
        }

        /** 调用方须持有 this 锁。每次按已到达候选全量重合并，增量快照自洽。 */
        SearchResult snapshot(String query) {
            // 在途被停用的源候选不进合并结果（同歌其它已启用源候选保留）。
            Set<String> enabledKeys = enabledSiteKeys();
            boolean lxEnabled = MusicSourceManager.hasEnabledSources();
            List<Candidate> visible = new ArrayList<>();
            for (Candidate candidate : candidates) {
                if (isCandidateEnabled(candidate, enabledKeys, lxEnabled)) visible.add(candidate);
            }
            List<String> visibleFailures = new ArrayList<>();
            for (Map.Entry<String, String> entry : failures.entrySet()) {
                boolean sourceEnabled = entry.getKey().startsWith(LX_SITE_PREFIX)
                        ? lxEnabled : enabledKeys.contains(entry.getKey());
                if (sourceEnabled) visibleFailures.add(entry.getValue());
            }
            List<UnifiedTrack> merged = pruneDisabledTracks(merge(visible, query, aggregate));
            if (!appleTracks.isEmpty()) merged = attachApple(merged, appleTracks, query, appleSuppressionOnly);
            // 上屏只给可播卡；Apple 未匹配条目单独留作补搜目标（相关性序不变），
            // 补搜转可播后以国内卡形态进后续快照，转不了始终不显示、不留空卡。
            List<UnifiedTrack> playable = new ArrayList<>();
            List<UnifiedTrack> appleOnly = new ArrayList<>();
            for (UnifiedTrack track : merged) {
                if (track.isPlayable()) playable.add(track);
                else appleOnly.add(track);
            }
            return new SearchResult(query, playable,
                    visibleFailures, done, total, done >= total && !backfilling, backfilling,
                    appleOnly, enabledKeys.isEmpty() && !lxEnabled);
        }
    }

    // ---------- 聚合搜索补搜（Apple 未匹配 → 可播） ----------

    /** 一个补搜单元：某首未匹配条目 × 一个查询词 × 一个国内源（T4 站或洛雪平台二选一）。 */
    private static final class BackfillUnit {
        final UnifiedTrack target;
        final String query;
        final Site site;
        final MusicPlatforms.Platform platform;
        final int phase;
        /** 查询带歌手名（「歌名+歌手」）：搜索上下文本身带歌手，候选歌手未知时可回填目标歌手。 */
        final boolean strongContext;

        BackfillUnit(UnifiedTrack target, String query, Site site,
                     MusicPlatforms.Platform platform, int phase, boolean strongContext) {
            this.target = target;
            this.query = query;
            this.site = site;
            this.platform = platform;
            this.phase = phase;
            this.strongContext = strongContext;
        }
    }

    /**
     * 主源每到一份结果后调用（调用方持有 state 锁）：全部主源到达、且是聚合搜索时，
     * 取相关性序前 {@link #MAX_BACKFILL_TRACKS} 首未匹配条目启动补搜，返回带
     * backfilling=true 的快照（complete 暂缓，UI 显示补搜中）；无可补目标、
     * 无国内源、Token 已取消或已启动过则原样返回快照。首批结果已先上屏，
     * 补搜命中后由 runBackfillUnit 再推新快照更新，不拖慢首屏。
     */
    private static SearchResult afterPrimaryLocked(Token token, SearchState state,
                                                   SearchCallback callback, String query,
                                                   SearchResult snapshot) {
        if (!state.aggregate || state.backfillStarted || state.done < state.total
                || token.isCancelled()) return snapshot;
        if (state.sites.isEmpty() && state.platforms.isEmpty()) return snapshot;
        List<UnifiedTrack> targets = backfillTargets(snapshot.appleOnlyTargets,
                state.artistFilter);
        if (targets.isEmpty()) return snapshot;
        state.backfillTargets = targets;
        // 截止不在提交时定死：首个单元实际启动时才起算（见 claimBackfillDeadline），
        // 连搜两次时第二次的单元在补搜池队列里排队不会先过期。
        List<BackfillUnit> units = buildBackfillUnits(state, query, targets, 1);
        int phase = 1;
        if (units.isEmpty()) {
            // 一阶段查询与用户原词全同（主搜已搜过）：直接进二阶段换查询组合。
            units = buildBackfillUnits(state, query, targets, 2);
            phase = 2;
        }
        if (units.isEmpty()) return snapshot;
        state.backfillStarted = true;
        state.backfilling = true;
        state.backfillPhase = phase;
        state.backfillPending = units.size();
        submitBackfillUnits(token, state, callback, query, units);
        return state.snapshot(query);
    }

    /**
     * 补搜目标：相关性序前 N 首 Apple 未匹配条目；成人屏蔽开启时明确成人词
     * 条目不补搜。歌手页（artistFilter 非空）只取该歌手的条目，名额不被
     * 别的歌手占掉；普通搜索不限歌手，口径不变。
     */
    private static List<UnifiedTrack> backfillTargets(List<UnifiedTrack> tracks,
                                                      String artistFilter) {
        List<UnifiedTrack> targets = new ArrayList<>();
        for (UnifiedTrack track : tracks) {
            if (targets.size() >= MAX_BACKFILL_TRACKS) break;
            if (!track.isAppleOnly()) continue;
            if (isAdultBlockedTrack(track)) continue;
            if (!TextUtils.isEmpty(artistFilter)
                    && !singerMatches(track.singer, artistFilter)) continue;
            targets.add(track);
        }
        return targets;
    }

    /**
     * 组补搜单元：一阶段「变体歌名 + 歌手中文名」×（全部已启用 T4 站 + 五平台）；
     * 二阶段「变体歌名」「变体歌名 + 原歌手」只 × 五平台（T4 详情展开贵，不重复扫）。
     * 与用户原查询规范化相同的查询跳过（主搜已用它搜过全部源，不重复请求）。
     * 上限粗算（6 首、3 站为例）：一阶段 ≤6×8=48 单元，二阶段 ≤6×2×5=60 单元，
     * 实际被原词跳过/已匹配剔除/25 秒截止三重收窄，并发封顶 4。
     */
    private static List<BackfillUnit> buildBackfillUnits(SearchState state, String query,
                                                         List<UnifiedTrack> targets, int phase) {
        List<BackfillUnit> units = new ArrayList<>();
        String queryNorm = relevanceNormalize(query);
        for (UnifiedTrack target : targets) {
            String name = variantName(target.name);
            if (name.isEmpty()) name = target.name == null ? "" : target.name.trim();
            if (name.isEmpty()) continue;
            String preferred = preferredSingerName(target.singer);
            List<String> queries = new ArrayList<>();
            List<Boolean> withSinger = new ArrayList<>();
            if (phase == 1) {
                queries.add(preferred.isEmpty() ? name : name + " " + preferred);
                withSinger.add(!preferred.isEmpty());
            } else {
                queries.add(name);
                withSinger.add(false);
                String original = target.singer == null ? ""
                        : target.singer.split("[/／、&＆，,;；|｜+＋]")[0].trim();
                if (!original.isEmpty() && !original.equals(preferred)) {
                    queries.add(name + " " + original);
                    withSinger.add(true);
                }
            }
            for (int i = 0; i < queries.size(); i++) {
                String backfillQuery = queries.get(i);
                if (relevanceNormalize(backfillQuery).equals(queryNorm)) continue;
                if (phase == 1) {
                    for (Site site : state.sites) {
                        units.add(new BackfillUnit(target, backfillQuery, site, null, phase,
                                withSinger.get(i)));
                    }
                }
                for (MusicPlatforms.Platform platform : state.platforms) {
                    units.add(new BackfillUnit(target, backfillQuery, null, platform, phase,
                            withSinger.get(i)));
                }
            }
        }
        return units;
    }

    private static void submitBackfillUnits(Token token, SearchState state,
                                            SearchCallback callback, String query,
                                            List<BackfillUnit> units) {
        for (BackfillUnit unit : units) {
            BACKFILL_EXECUTOR.execute(() -> runBackfillUnit(token, state, callback, query, unit));
        }
    }

    /**
     * 补搜软截止起算：首个实际启动的单元在锁内定死截止时刻并挂看门狗，
     * 其余单元直接读已定截止。排队时间不计入 25 秒，连搜两次时第二次
     * 仍有完整补搜窗口。看门狗到点（主线程延时，不占补搜池）若补搜还没
     * 自然结束，就置 backfilling=false 推 complete 快照——歌手页空结果/
     * 重试只认 complete，不能等在途/排队单元全部回来才解锁；此后迟到
     * 单元的结果本就按过截止丢弃，收尾时也不再重复推 complete。
     */
    private static long claimBackfillDeadline(Token token, SearchState state,
                                              SearchCallback callback, String query) {
        synchronized (state) {
            if (state.backfillDeadlineMs == 0) {
                state.backfillDeadlineMs = System.currentTimeMillis() + BACKFILL_DEADLINE_MS;
                if (!token.isCancelled()) {
                    // 主线程只做延时触发，快照合并仍放主池算，不卡 UI、不占补搜池。
                    App.post(() -> EXECUTOR.execute(() -> {
                        synchronized (state) {
                            if (!state.backfilling || token.isCancelled()
                                    || System.currentTimeMillis() < state.backfillDeadlineMs) {
                                return;
                            }
                            state.backfilling = false;
                            state.backfillWatchdogFired = true;
                            SearchResult snapshot = state.snapshot(query);
                            // 锁内投递保序，理由同主源快照。
                            post(token, () -> callback.onUpdate(snapshot));
                        }
                    }), BACKFILL_DEADLINE_MS);
                }
            }
            return state.backfillDeadlineMs;
        }
    }

    /**
     * 执行一个补搜单元（补搜池线程）：Token 取消/过截止/目标命中成人屏蔽直接跳过；
     * 搜索失败静默（不记 failedSources、不重试，避免空失败反复打源）。
     * 候选只保留与目标同歌（sameSongMatch + 双未知守卫，带歌手查询的强上下文除外）
     * 且过成人复查的，不把补搜结果整表塞进列表扩容无关歌曲。
     * 结束时在 state 锁内入账：一阶段全部结束仍有未转可播目标则启动二阶段；
     * 有新候选或全部结束才推快照，迟到回调共用同一 Token 被 post 抑制。
     */
    private static void runBackfillUnit(Token token, SearchState state,
                                        SearchCallback callback, String query,
                                        BackfillUnit unit) {
        long deadlineMs = claimBackfillDeadline(token, state, callback, query);
        List<Candidate> matched = new ArrayList<>();
        boolean expired = token.isCancelled()
                || System.currentTimeMillis() > deadlineMs;
        if (!expired && !isAdultBlockedTrack(unit.target)) {
            try {
                List<Candidate> found = new ArrayList<>();
                if (unit.site != null) {
                    if (MusicT4.isSiteEnabled(unit.site)) {
                        found.addAll(searchSite(unit.site, unit.query));
                    }
                } else if (unit.platform != null && MusicSourceManager.hasEnabledSources()) {
                    found.addAll(searchPlatform(unit.platform, unit.query));
                }
                for (Candidate candidate : found) {
                    if (isBackfillMatch(candidate, unit)) matched.add(candidate);
                }
            } catch (Exception ignored) {
                // 补搜是增强：单源失败静默，不报错、不重试、不影响已有结果。
            }
        }
        SearchResult snapshot = null;
        synchronized (state) {
            state.backfillPending--;
            boolean late = token.isCancelled()
                    || System.currentTimeMillis() > state.backfillDeadlineMs;
            int added = 0;
            if (!late) {
                for (Candidate candidate : matched) {
                    String identity = candidate.kind + "|" + candidate.track.source + "|"
                            + candidate.track.t4SiteKey + "|" + candidate.track.id;
                    if (state.backfillCandidateIds.add(identity)) {
                        state.candidates.add(candidate);
                        added++;
                    }
                }
            }
            if (state.backfillPending <= 0) {
                boolean advanced = false;
                if (!late && state.backfillPhase == 1) {
                    // 一阶段结束：仍未匹配的目标才进二阶段换查询组合补搜
                    // （已转可播的以国内卡进 tracks、不再在未匹配名单里）。
                    SearchResult current = state.snapshot(query);
                    List<UnifiedTrack> remaining = new ArrayList<>();
                    for (UnifiedTrack target : state.backfillTargets) {
                        for (UnifiedTrack track : current.appleOnlyTargets) {
                            if (track.key.equals(target.key)) {
                                remaining.add(track);
                                break;
                            }
                        }
                    }
                    List<BackfillUnit> units = remaining.isEmpty()
                            ? new ArrayList<>()
                            : buildBackfillUnits(state, query, remaining, 2);
                    if (!units.isEmpty()) {
                        state.backfillPhase = 2;
                        state.backfillPending = units.size();
                        submitBackfillUnits(token, state, callback, query, units);
                        advanced = true;
                    }
                }
                if (!advanced) state.backfilling = false;
                // 看门狗已推过 complete 且迟到结果已丢弃，不再重复推同一份快照。
                if (!state.backfillWatchdogFired) snapshot = state.snapshot(query);
            } else if (added > 0) {
                snapshot = state.snapshot(query);
            }
            if (snapshot != null) {
                // 锁内投递保序：补搜快照 doneSources 恒为 total，锁外投递
                // 乱序时旧的 backfilling 快照可盖掉 complete 快照。
                SearchResult update = snapshot;
                post(token, () -> callback.onUpdate(update));
            }
        }
    }

    /**
     * 补搜候选与目标同歌判定：sameSongMatch + 成人复查 + 双未知守卫
     * （歌手/时长都无从核对时不收，防同名不同歌）；带歌手名的强上下文查询且歌名强匹配时，候选歌手未知可回填目标歌手再收——
     * 与 parseSingerPrefix 同理用搜索上下文归属歌手，否则 attachApple
     * 双未知守卫会让它与未匹配条目并存、匹配不上，转不成可播。
     */
    private static boolean isBackfillMatch(Candidate candidate, BackfillUnit unit) {
        MusicTrack track = candidate.track;
        if (track == null || TextUtils.isEmpty(track.name)) return false;
        if (isAdultBlockedTrack(track)) return false;
        UnifiedTrack target = unit.target;
        String candidateSingerKey = aggregateSingerKey(track, candidate.sourceLabel);
        String targetSingerKey = matchSingerKey(target.singer);
        boolean singerVerifiable = !candidateSingerKey.isEmpty() && !targetSingerKey.isEmpty();
        boolean durationVerifiable = track.durationMs > 0 && target.durationMs > 0;
        if (!singerVerifiable && !durationVerifiable) {
            if (!unit.strongContext || !matchKey(track.name).equals(matchKey(target.name))) {
                return false;
            }
            if (TextUtils.isEmpty(track.singer) || track.singer.equals(candidate.sourceLabel)) {
                track.singer = preferredSingerName(target.singer);
            }
            candidateSingerKey = matchSingerKey(track.singer);
        }
        return sameSongMatch(matchKey(track.name), variantKey(track.name), candidateSingerKey,
                track.durationMs, matchKey(target.name), variantKey(target.name),
                targetSingerKey, target.durationMs);
    }

    /** 同名同歌手合并（TV/旧口径）：歌手未知（T4 兜底为来源名）的候选按歌名并入已知歌手组。 */
    static List<UnifiedTrack> merge(List<Candidate> candidates, String query) {
        return merge(candidates, query, false);
    }

    /**
     * 同名同歌手合并。aggregate=true（手机聚合搜索）时分组键升级：
     * 歌名用 matchKey（去 feat 后缀、繁简/全半角对齐），歌手用别名主名
     * （Jay Chou 与周杰伦并成一组、源数合并）；版本括号（Live/伴奏等）保留在
     * 分组键里，不同版本仍分开成卡。排序走相关性主排序（sortByRelevance）；
     * aggregate=false 保持旧 relevance 口径，TV 行为不变。
     */
    static List<UnifiedTrack> merge(List<Candidate> candidates, String query, boolean aggregate) {
        Map<String, TrackBuilder> byExact = new LinkedHashMap<>();
        Map<String, TrackBuilder> byName = new LinkedHashMap<>();
        List<TrackBuilder> builders = new ArrayList<>();
        for (Candidate candidate : candidates) {
            MusicTrack track = candidate.track;
            // 合并前过滤 explicit 版：干净版独立成卡可播，explicit 候选
            // 不进任何卡的候选表，合并不能绕过屏蔽（入池层已过滤，这里兜底）。
            if (isAdultBlockedTrack(track)) continue;
            String nameKey = aggregate ? matchKey(track.name) : normalize(track.name);
            if (nameKey.isEmpty()) continue;
            String singerKey = aggregate
                    ? aggregateSingerKey(track, candidate.sourceLabel)
                    : singerKey(track, candidate.sourceLabel);
            TrackBuilder builder = null;
            if (!singerKey.isEmpty()) builder = byExact.get(nameKey + "|" + singerKey);
            if (builder == null) {
                TrackBuilder sameName = byName.get(nameKey);
                if (sameName != null && (singerKey.isEmpty() || sameName.singerKey.isEmpty())) builder = sameName;
            }
            if (builder == null) {
                builder = new TrackBuilder(nameKey);
                builders.add(builder);
                byName.putIfAbsent(nameKey, builder);
            }
            builder.add(candidate, singerKey);
            if (!builder.singerKey.isEmpty()) byExact.put(nameKey + "|" + builder.singerKey, builder);
        }
        List<UnifiedTrack> result = new ArrayList<>();
        for (TrackBuilder builder : builders) result.add(builder.build());
        if (aggregate) {
            sortByRelevance(result, query);
        } else {
            String queryNorm = normalize(query);
            result.sort(Comparator.comparingInt((UnifiedTrack t) -> relevance(t, queryNorm)).reversed()
                    .thenComparing(t -> t.name));
        }
        return result;
    }

    /** 聚合搜索歌手分组键：未知歌手（空/来源名兜底）为空，其余归到别名主名。 */
    private static String aggregateSingerKey(MusicTrack track, String sourceLabel) {
        String singer = track.singer == null ? "" : track.singer.trim();
        if (singer.isEmpty() || singer.equals(sourceLabel)) return "";
        return canonicalSingerKey(singer);
    }

    /**
     * Apple 条目并入国内合并结果：一首歌一张卡。
     * 先把三区同一首歌并成一条、徽标汇总（美区 Jay Chou 与港区周杰倫靠别名表对齐）；
     * 再与国内卡匹配（sameSongMatch）：歌名规范化相等、或去非版本括号后缀的
     * 变体名相等（如「晴天 (From "…")」↔「晴天」，Live/伴奏等版本括号保留不剥）；
     * 歌手按别名主名比对（国内歌手未知时放行，变体名匹配则必须歌手强一致）；
     * 时长差 ≤3 秒直接过，3–5 秒仅歌名+歌手强匹配才过，>5 秒视为不同版本。
     * 匹配上只挂 Apple 徽标，播放仍走国内候选；未匹配的成无候选条目，
     * 只作内部补搜目标、不上屏（见 SearchState.snapshot 分流）。
     * 歌手与时长双未知（两边都无从核对、只剩歌名相同）时不匹配，宁可留作
     * 补搜目标，也不误挂徽标/封面；单未知照旧放行。
     * <p>成人屏蔽开启时 Apple explicit 条目只作抑制标记：国内卡与标记
     * 同歌（explicit/clean 版本词剥离后歌名对齐、歌手别名主名、时长容差
     * 同 sameSongMatch；国内歌手未知时靠歌名+时长不矛盾判定，宁可过拦）
     * 且无同歌干净版 Apple 条目时整卡不上屏——国内 explicit 音频常歌名
     * 干净无标记，靠 Apple 标记才能压住；有干净版时干净卡保留。标记本身
     * 不成卡、不挂徽标、不进补搜目标；关屏蔽后 explicit 条目照常参与。
     * 排序：相关性主排序（sortByRelevance），可播只在同档内排前。
     * <p>本方法在 SearchState 锁内被调用：每条 Apple/国内卡的 matchKey/singerKey
     * 只预计算一次，比较全用缓存值，不在锁内反复跑正则或分配 sourceLabels；
     * 三区先按 US/HK/CN 定序（区内保持相关性序），徽标序与代表条目不随到达序漂移。
     */
    static List<UnifiedTrack> attachApple(List<UnifiedTrack> domestic,
                                          List<MusicTrack> appleTracks, String query) {
        return attachApple(domestic, appleTracks, query, false);
    }

    static List<UnifiedTrack> attachApple(List<UnifiedTrack> domestic,
                                          List<MusicTrack> appleTracks, String query,
                                          boolean suppressionOnly) {
        // 成人屏蔽在匹配前双边处理：explicit 的国内卡（或混有 explicit
        // 候选的卡先修剪）整条过滤/修剪，不与干净版 Apple 合并成可播卡；
        // explicit 的 Apple 条目不挂徽标/不成卡，只留作抑制标记（下）；
        // 仅命中成人词的 Apple 条目整条丢弃。干净版两边独立保留。
        // 入池层已处理，这里兜住屏蔽中途开启时已入池的旧条目。
        List<UnifiedTrack> domesticCards = new ArrayList<>();
        for (UnifiedTrack track : domestic) {
            UnifiedTrack pruned = pruneAdultTrack(track);
            if (pruned != null) domesticCards.add(pruned);
        }
        // 三区定序：US→HK→CN 稳定排序，代表条目/徽标序固定，不看哪区先返回。
        List<MusicTrack> ordered = new ArrayList<>();
        List<MusicTrack> explicitMarkers = new ArrayList<>();
        for (MusicTrack apple : appleTracks) {
            if (apple == null || TextUtils.isEmpty(apple.name)) continue;
            if (!isAdultBlockedTrack(apple)) ordered.add(apple);
            else if (isExplicitVersionTrack(apple)) explicitMarkers.add(apple);
        }
        ordered.sort(Comparator.comparingInt(MusicUnified::appleRegionRank));
        // 预计算国内卡匹配键（knownSinger 只算一次，且不分配 sourceLabels）。
        List<String> domesticNameKeys = new ArrayList<>(domesticCards.size());
        List<String> domesticVariantKeys = new ArrayList<>(domesticCards.size());
        List<String> domesticSingerKeys = new ArrayList<>(domesticCards.size());
        for (UnifiedTrack track : domesticCards) {
            domesticNameKeys.add(matchKey(track.name));
            domesticVariantKeys.add(variantKey(track.name));
            domesticSingerKeys.add(knownSingerKey(track));
        }
        // 三区去重：同歌保留首现条目（定序后即美区优先），徽标/封面补齐。
        // 原始序取定序后序号：区内即 Apple 相关性序，跨区美区优先（与代表条目口径一致），
        // 三区同歌合并时保留最靠前的一份，同档 tiebreak 不丢 Apple 原序。
        List<AppleEntry> deduped = new ArrayList<>();
        for (int order = 0; order < ordered.size(); order++) {
            MusicTrack apple = ordered.get(order);
            String nameKey = matchKey(apple.name);
            String variantKey = variantKey(apple.name);
            String singerKey = matchSingerKey(apple.singer);
            AppleEntry hit = null;
            for (AppleEntry entry : deduped) {
                if (sameSongMatch(entry.nameKey, entry.variantKey, entry.singerKey,
                        entry.track.durationMs, nameKey, variantKey, singerKey, apple.durationMs)) {
                    hit = entry;
                    break;
                }
            }
            if (hit == null) {
                AppleEntry entry = new AppleEntry(apple, nameKey, variantKey, singerKey, order);
                if (!TextUtils.isEmpty(apple.sourceLabel)) entry.labels.add(apple.sourceLabel);
                deduped.add(entry);
            } else {
                hit.sourceOrder = Math.min(hit.sourceOrder, order);
                if (!TextUtils.isEmpty(apple.sourceLabel) && !hit.labels.contains(apple.sourceLabel)) {
                    hit.labels.add(apple.sourceLabel);
                }
                if (TextUtils.isEmpty(hit.track.cover) && !TextUtils.isEmpty(apple.cover)) {
                    hit.track.cover = apple.cover;
                }
            }
        }
        if (!explicitMarkers.isEmpty()) {
            // explicit 抑制：命中的国内卡在挂徽标/补搜分流前整卡剔除，
            // 快照上屏、点播队列与下载入口都拿不到它；干净版救回的保留。
            boolean[] suppressed = explicitSuppressedCards(domesticCards,
                    domesticSingerKeys, deduped, explicitMarkers);
            List<UnifiedTrack> keptCards = new ArrayList<>();
            List<String> keptNameKeys = new ArrayList<>();
            List<String> keptVariantKeys = new ArrayList<>();
            List<String> keptSingerKeys = new ArrayList<>();
            for (int i = 0; i < domesticCards.size(); i++) {
                if (suppressed[i]) continue;
                keptCards.add(domesticCards.get(i));
                keptNameKeys.add(domesticNameKeys.get(i));
                keptVariantKeys.add(domesticVariantKeys.get(i));
                keptSingerKeys.add(domesticSingerKeys.get(i));
            }
            domesticCards = keptCards;
            domesticNameKeys = keptNameKeys;
            domesticVariantKeys = keptVariantKeys;
            domesticSingerKeys = keptSingerKeys;
        }
        // TV 抑制模式到此为止：不挂徽标、不产 appleOnly 补搜目标、不重排。
        if (suppressionOnly) return domesticCards;
        List<UnifiedTrack> result = new ArrayList<>(domesticCards);
        // 国内卡的 Apple 附加信息（下标对齐 result 前段），匹配后统一重建不可变卡。
        Map<Integer, List<String>> matchedLabels = new HashMap<>();
        Map<Integer, MusicTrack> matchedApple = new HashMap<>();
        Map<Integer, Integer> matchedOrder = new HashMap<>();
        for (AppleEntry entry : deduped) {
            MusicTrack apple = entry.track;
            int best = -1;
            long bestDiff = Long.MAX_VALUE;
            for (int i = 0; i < domesticCards.size(); i++) {
                UnifiedTrack track = domesticCards.get(i);
                // 歌手、时长双未知（任一边缺失即无从核对）只剩歌名相同：不匹配。
                boolean singerVerifiable = !domesticSingerKeys.get(i).isEmpty()
                        && !entry.singerKey.isEmpty();
                boolean durationVerifiable = track.durationMs > 0 && apple.durationMs > 0;
                if (!singerVerifiable && !durationVerifiable) continue;
                if (!sameSongMatch(domesticNameKeys.get(i), domesticVariantKeys.get(i),
                        domesticSingerKeys.get(i), track.durationMs,
                        entry.nameKey, entry.variantKey, entry.singerKey, apple.durationMs)) continue;
                long diff = durationVerifiable
                        ? Math.abs(track.durationMs - apple.durationMs) : 0;
                if (diff < bestDiff) {
                    bestDiff = diff;
                    best = i;
                }
            }
            if (best >= 0) {
                List<String> labels = matchedLabels.computeIfAbsent(best, key -> new ArrayList<>());
                for (String label : entry.labels) {
                    if (!labels.contains(label)) labels.add(label);
                }
                matchedApple.putIfAbsent(best, apple);
                matchedOrder.merge(best, entry.sourceOrder, Math::min);
            } else {
                // 未匹配：无候选条目只作补搜目标，snapshot 分流后不上屏。
                result.add(new UnifiedTrack(
                        "apple|" + entry.nameKey + "|" + entry.singerKey,
                        apple.name, apple.singer == null ? "" : apple.singer,
                        apple.album == null ? "" : apple.album,
                        apple.cover == null ? "" : apple.cover, apple.durationMs,
                        new ArrayList<>(), entry.labels, entry.sourceOrder));
            }
        }
        for (Map.Entry<Integer, MusicTrack> entry : matchedApple.entrySet()) {
            int index = entry.getKey();
            UnifiedTrack track = result.get(index);
            MusicTrack apple = entry.getValue();
            List<String> labels = matchedLabels.get(index);
            labels.sort(Comparator.comparingInt(MusicUnified::appleLabelRank));
            result.set(index, new UnifiedTrack(track.key, track.name, track.singer, track.album,
                    TextUtils.isEmpty(track.cover) ? apple.cover : track.cover,
                    track.durationMs > 0 ? track.durationMs : apple.durationMs,
                    track.candidates, labels,
                    Math.min(track.sourceOrder,
                            matchedOrder.getOrDefault(index, Integer.MAX_VALUE))));
        }
        sortByRelevance(result, query);
        return result;
    }

    /**
     * explicit 抑制判定（与 domesticCards 下标对齐）：国内卡与任一 Apple
     * explicit 标记同歌、且没有同歌干净版 Apple 条目时抑制整卡。
     * 同歌口径同 sameSongMatch（歌名先剥 explicit/clean 版本词对齐，
     * 歌手别名主名，时长差 ≤3 秒过、3–5 秒须歌手强一致、&gt;5 秒不过）；
     * 与挂徽标不同，这里不做歌手/时长双未知守卫——国内 T4 卡歌手常为
     * 来源名兜底、时长常为 0，只剩歌名相同时宁可过拦也不放 explicit
     * 音频上屏；歌手两边已知且不一致（同名不同歌手）不抑制。
     * 干净版救回须双重同歌：干净条目既与国内卡同歌、又与命中的标记
     * 同歌（同歌手），同名异歌手的干净条目救不回，避免借名放行。
     */
    private static boolean[] explicitSuppressedCards(List<UnifiedTrack> domesticCards,
                                                     List<String> domesticSingerKeys,
                                                     List<AppleEntry> cleanEntries,
                                                     List<MusicTrack> explicitMarkers) {
        List<AppleEntry> markers = new ArrayList<>();
        for (MusicTrack marker : explicitMarkers) {
            String agnostic = explicitAgnosticName(marker.name);
            markers.add(new AppleEntry(marker, matchKey(agnostic), variantKey(agnostic),
                    matchSingerKey(marker.singer), 0));
        }
        List<String> cleanNameKeys = new ArrayList<>(cleanEntries.size());
        List<String> cleanVariantKeys = new ArrayList<>(cleanEntries.size());
        for (AppleEntry entry : cleanEntries) {
            String agnostic = explicitAgnosticName(entry.track.name);
            cleanNameKeys.add(matchKey(agnostic));
            cleanVariantKeys.add(variantKey(agnostic));
        }
        boolean[] suppressed = new boolean[domesticCards.size()];
        for (int i = 0; i < domesticCards.size(); i++) {
            UnifiedTrack card = domesticCards.get(i);
            String agnostic = explicitAgnosticName(card.name);
            String cardNameKey = matchKey(agnostic);
            String cardVariantKey = variantKey(agnostic);
            String cardSingerKey = domesticSingerKeys.get(i);
            List<AppleEntry> hits = new ArrayList<>();
            for (AppleEntry marker : markers) {
                if (sameSongMatch(cardNameKey, cardVariantKey, cardSingerKey,
                        card.durationMs, marker.nameKey, marker.variantKey,
                        marker.singerKey, marker.track.durationMs)) {
                    hits.add(marker);
                }
            }
            if (hits.isEmpty()) continue;
            boolean hasCleanVersion = false;
            for (int c = 0; c < cleanEntries.size() && !hasCleanVersion; c++) {
                AppleEntry clean = cleanEntries.get(c);
                if (!sameSongMatch(cardNameKey, cardVariantKey, cardSingerKey,
                        card.durationMs, cleanNameKeys.get(c), cleanVariantKeys.get(c),
                        clean.singerKey, clean.track.durationMs)) continue;
                for (AppleEntry marker : hits) {
                    if (sameSongMatch(cleanNameKeys.get(c), cleanVariantKeys.get(c),
                            clean.singerKey, clean.track.durationMs,
                            marker.nameKey, marker.variantKey,
                            marker.singerKey, marker.track.durationMs)) {
                        hasCleanVersion = true;
                        break;
                    }
                }
            }
            suppressed[i] = !hasCleanVersion;
        }
        return suppressed;
    }

    /** Apple 去重条目 + 预计算匹配键（锁内比较只用缓存值）。 */
    private static final class AppleEntry {
        final MusicTrack track;
        final String nameKey;
        final String variantKey;
        final String singerKey;
        final List<String> labels = new ArrayList<>();
        /** 定序后原始序（三区合并取最小），同档 tiebreak 用。 */
        int sourceOrder;

        AppleEntry(MusicTrack track, String nameKey, String variantKey, String singerKey,
                   int sourceOrder) {
            this.track = track;
            this.nameKey = nameKey;
            this.variantKey = variantKey;
            this.singerKey = singerKey;
            this.sourceOrder = sourceOrder;
        }
    }

    /** Apple 区定序：US=0 / HK=1 / CN=2，未知区垫底（id 形如 apple:US:trackId）。 */
    private static int appleRegionRank(MusicTrack track) {
        String id = track == null || track.id == null ? "" : track.id;
        if (id.startsWith("apple:US:")) return 0;
        if (id.startsWith("apple:HK:")) return 1;
        if (id.startsWith("apple:CN:")) return 2;
        return appleLabelRank(track == null ? "" : track.sourceLabel);
    }

    /** Apple 区徽标定序（与 appleRegionRank 同序），徽标展示恒为美区/港区/中国区。 */
    private static int appleLabelRank(String label) {
        if ("Apple美区".equals(label)) return 0;
        if ("Apple港区".equals(label)) return 1;
        if ("Apple中国区".equals(label)) return 2;
        return 3;
    }

    /**
     * 国内卡歌手匹配键：T4 无演员时歌手兜底为来源名，匹配时视为未知（返回空）。
     * 直接遍历候选比对，不分配 sourceLabels 列表。
     */
    private static String knownSingerKey(UnifiedTrack track) {
        if (track == null || TextUtils.isEmpty(track.singer)) return "";
        for (Candidate candidate : track.candidates) {
            if (track.singer.equals(candidate.sourceLabel)) return "";
        }
        return matchSingerKey(track.singer);
    }

    /**
     * 同一首歌判定（预计算键版，Apple↔国内 / Apple 三区去重 / 补搜候选过滤共用）：
     * <ul>
     *   <li>歌名：matchKey 相等为强名匹配；仅 variantKey 相等（去非版本括号后缀，
     *       如 From/OST/feat）为变体名匹配，必须歌手两边已知且别名主名一致才算，
     *       防同名不同歌靠剥括号误合并。Live/伴奏/Remix 等版本括号不剥，
     *       现场版与录音室版 variantKey 不同，不会误合并。</li>
     *   <li>歌手：别名主名比对（Jay Chou=周杰伦）；两边已知且不一致不合并
     *       （一边包含另一边如组合名/合唱串放行但不算强匹配）；
     *       一边未知（国内 T4 歌手兜底为空/来源名）时放行靠歌名+时长。</li>
     *   <li>时长：两边已知时差 ≤3 秒直接过；3–5 秒仅歌名+歌手强匹配
     *       （强名或变体名 + 歌手主名一致）才过；&gt;5 秒视为不同版本不合并。
     *       一边未知时不因时长否决（T4 集时长常为 0，歌名+歌手已足够强）。</li>
     * </ul>
     * 双未知不匹配的守卫在 attachApple 国内匹配处单独做（三区去重不适用）。
     */
    private static boolean sameSongMatch(String nameKeyA, String variantKeyA, String singerKeyA,
                                         long durationA, String nameKeyB, String variantKeyB,
                                         String singerKeyB, long durationB) {
        boolean exactName = !nameKeyA.isEmpty() && nameKeyA.equals(nameKeyB);
        boolean variantName = !variantKeyA.isEmpty() && variantKeyA.equals(variantKeyB);
        if (!exactName && !variantName) return false;
        boolean singerKnown = !singerKeyA.isEmpty() && !singerKeyB.isEmpty();
        boolean singerEqual = singerKnown && singerKeyA.equals(singerKeyB);
        if (singerKnown && !singerEqual) {
            // 组合/合唱串包含主名（如「五月天/陈绮贞」取首位已处理，仍有串连写法）放行，
            // 但短键包含长键太弱（短歌手名易被无关长串包含）不放行，下限 3 字。
            boolean contained = Math.min(singerKeyA.length(), singerKeyB.length()) >= 3
                    && (singerKeyA.contains(singerKeyB) || singerKeyB.contains(singerKeyA));
            if (!contained) return false;
        }
        if (!exactName && !singerEqual) return false;
        if (durationA <= 0 || durationB <= 0) return true;
        long diff = Math.abs(durationA - durationB);
        if (diff <= 3000) return true;
        return diff <= 5000 && singerEqual;
    }

    /**
     * 匹配用歌名规范化：在相关性规范化（小写、去空格标点、繁简/全半角对齐）基础上，
     * 去掉 feat./ft./featuring 及其后内容、含 feat 的括号段；
     * 其它括号后缀（Live/伴奏/Remix 等版本标记）保留，避免不同版本误合并。
     */
    static String matchKey(String name) {
        if (TextUtils.isEmpty(name)) return "";
        return relevanceNormalize(stripFeat(name));
    }

    /** 变体歌名键：在 matchKey 基础上再剥非版本括号/横线后缀（From/OST/Single 等）。 */
    static String variantKey(String name) {
        if (TextUtils.isEmpty(name)) return "";
        return relevanceNormalize(variantName(name));
    }

    /** 预编译正则：快照在锁内全量重算，variantName/stripFeat 每卡都跑，不反复编译。 */
    private static final Pattern FEAT_BRACKET_PATTERN =
            Pattern.compile("(?i)[(（\\[【][^)）\\]】]*\\b(feat|ft|featuring)\\b[^)）\\]】]*[)）\\]】]");
    private static final Pattern FEAT_SUFFIX_PATTERN =
            Pattern.compile("(?i)[\\s\\-–—]*\\b(feat|ft|featuring)\\b.*$");
    private static final Pattern BRACKET_PATTERN =
            Pattern.compile("[(（\\[【]([^)）\\]】]*)[)）\\]】]");
    private static final Pattern DASH_SUFFIX_PATTERN = Pattern.compile(
            "(?i)\\s*[-–—]\\s*(single|ep|from\\b.*|soundtrack|ost|theme.*|remaster(ed)?)$");

    /** 去 feat 括号段与裸 feat 后缀，如「歌名 (feat. X)」「歌名 - feat. X」。 */
    private static String stripFeat(String name) {
        String text = FEAT_BRACKET_PATTERN.matcher(name).replaceAll(" ");
        return FEAT_SUFFIX_PATTERN.matcher(text).replaceAll(" ");
    }

    /** 版本标记词：括号里含这些词的是不同版本，变体剥离时保留整段。 */
    private static final String[] VERSION_MARKERS = {
            "live", "remix", "acoustic", "instrumental", "karaoke", "demo", "sped",
            "explicit", "clean",
            "slowed", "nightcore", "medley", "cover", "version", "伴奏", "现场",
            "不插电", "纯音乐", "演奏", "串烧", "翻唱", "铃声", "片段", "dj版", "夜店"
    };

    /**
     * 变体歌名展示形（补搜查询与 variantKey 共用）：去 feat、去非版本括号段
     * （(From "…")、（电影主题曲）、[Single]、(Remastered) 等）、去横线后缀
     * （- Single / - From … / - EP）；含版本标记的括号段保留，
     * 如「晴天 (Live)」仍是「晴天 (Live)」，不与录音室版混同。
     */
    static String variantName(String name) {
        if (TextUtils.isEmpty(name)) return "";
        String text = stripFeat(name);
        Matcher matcher = BRACKET_PATTERN.matcher(text);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String inside = matcher.group(1) == null ? "" : matcher.group(1).toLowerCase(Locale.ROOT);
            boolean version = false;
            for (String marker : VERSION_MARKERS) {
                if (inside.contains(marker)) {
                    version = true;
                    break;
                }
            }
            matcher.appendReplacement(buffer, version ? Matcher.quoteReplacement(matcher.group()) : " ");
        }
        matcher.appendTail(buffer);
        text = buffer.toString();
        text = DASH_SUFFIX_PATTERN.matcher(text).replaceAll(" ");
        return text.replaceAll("\\s+", " ").trim();
    }

    /** 匹配用歌手键：第一位歌手归到别名主名（Jay Chou/周杰倫 → 周杰伦）；未知返回空。 */
    static String matchSingerKey(String singer) {
        return canonicalSingerKey(singer);
    }

    /** 歌手别名主名键：取第一位、去 feat/括号，再查别名表，未登记原样规范化。 */
    static String canonicalSingerKey(String singer) {
        if (TextUtils.isEmpty(singer)) return "";
        String first = singer.split("[/／、&＆，,;；|｜+＋]")[0];
        first = stripFeat(first);
        first = first.replaceAll("[(（\\[【][^)）\\]】]*[)）\\]】]", " ");
        String norm = relevanceNormalize(first);
        String canonical = SINGER_ALIAS_TO_CANONICAL.get(norm);
        return canonical == null ? norm : canonical;
    }

    /**
     * 歌手是否匹配目标歌手（手机歌手页过滤用；共享代码新增纯查询方法，
     * TV 不调用、行为不变）：多歌手逐个拆开比，别名/繁简形态归到主名
     * （Jay Chou/周杰倫 与周杰伦互认），任一位命中即算该歌手的歌；
     * 歌手为空/未知不命中。只做精确形态比对，不做包含猜测，避免同名噪声混入。
     */
    public static boolean singerMatches(String singer, String target) {
        if (TextUtils.isEmpty(singer) || TextUtils.isEmpty(target)) return false;
        String targetCanonical = canonicalSingerKey(target);
        if (targetCanonical.isEmpty()) return false;
        String targetNorm = relevanceNormalize(target);
        for (String part : singer.split("(?i)[/／、&＆，,;；|｜+＋]|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b")) {
            if (targetCanonical.equals(canonicalSingerKey(part))) return true;
            for (String form : singerForms(part)) {
                if (form.equals(targetCanonical) || form.equals(targetNorm)) return true;
            }
        }
        return targetCanonical.equals(canonicalSingerKey(singer));
    }

    /**
     * 歌手全部规范化形态（相关性用）：原名 + 别名主名 + 全部别名，
     * 搜「Jay Chou」能命中歌手「周杰伦」，搜「周杰伦」也能命中「Jay Chou」。
     */
    private static List<String> singerForms(String singer) {
        List<String> forms = new ArrayList<>();
        if (TextUtils.isEmpty(singer)) return forms;
        String first = singer.split("[/／、&＆，,;；|｜+＋]")[0];
        String norm = relevanceNormalize(stripFeat(first));
        if (!norm.isEmpty()) forms.add(norm);
        String full = relevanceNormalize(singer);
        if (!full.isEmpty() && !forms.contains(full)) forms.add(full);
        String canonical = canonicalSingerKey(singer);
        if (!canonical.isEmpty() && !forms.contains(canonical)) forms.add(canonical);
        List<String> aliases = SINGER_CANONICAL_TO_ALIASES.get(canonical);
        if (aliases != null) {
            for (String alias : aliases) {
                String aliasNorm = relevanceNormalize(alias);
                if (!aliasNorm.isEmpty() && !forms.contains(aliasNorm)) forms.add(aliasNorm);
            }
        }
        return forms;
    }

    /**
     * 补搜查询用歌手名：登记表主名是中文时用主名（Jay Chou → 周杰伦，国内源认中文）；
     * 主名本身是英文艺名（如 Beyond）或未登记时用原第一位歌手，不拿成员名冒充乐队名。
     */
    private static String preferredSingerName(String singer) {
        if (TextUtils.isEmpty(singer)) return "";
        List<String> aliases = SINGER_CANONICAL_TO_ALIASES.get(canonicalSingerKey(singer));
        if (aliases != null && !aliases.isEmpty()) {
            String main = aliases.get(0);
            for (int i = 0; i < main.length(); i++) {
                char c = main.charAt(i);
                if (c >= '一' && c <= '鿿') return main;
            }
        }
        return singer.split("[/／、&＆，,;；|｜+＋]")[0].trim();
    }

    /**
     * 相关性规范化：全角转半角、繁体转简体（常用字表），再走 {@link #normalize}
     * （小写、去空格标点、去音质词）。只用于聚合搜索评分/匹配，不改全局口径。
     */
    static String relevanceNormalize(String text) {
        if (TextUtils.isEmpty(text)) return "";
        StringBuilder builder = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '！' && c <= '～') c = (char) (c - '！' + '!');
            else if (c == '　') c = ' ';
            Character simp = TRAD_TO_SIMP.get(c);
            builder.append(simp == null ? c : simp.charValue());
        }
        return normalize(builder.toString());
    }

    /** 查询拆词：按空白/标点切分后逐词规范化去重（多词逐词命中加分用）。 */
    private static List<String> queryTokens(String query) {
        List<String> tokens = new ArrayList<>();
        if (TextUtils.isEmpty(query)) return tokens;
        for (String part : query.split("[\\s,，、/&+|·\\-–—_()（）\\[\\]【】]+")) {
            String token = relevanceNormalize(part);
            if (!token.isEmpty() && !tokens.contains(token)) tokens.add(token);
        }
        return tokens;
    }

    /** 文本是否含汉字（多词覆盖判定里中文词走子串、英文词走整词）。 */
    private static boolean hasCjk(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '一' && c <= '鿿') return true;
        }
        return false;
    }

    /**
     * 相关性排序键（字典序元组，严禁跨字段加分）：旧版歌名/歌手/专辑/逐词
     * 分数相加后按 score/100 分档再比可播，歌手+专辑+逐词可把歌名仅前缀/
     * 包含的歌抬过歌名完全相等的歌，同档内可播又压过更高分，Lin 真机反馈
     * 「排前面的都是跟名字无关的歌曲」。现改为逐级比较、永不叠加跨级：
     * 歌名档（完全相等6 &gt; 前缀5 &gt; 包含全查询4 &gt; 词=歌名/查询含歌名3
     * &gt; 词前缀或包含2 &gt; 单字词命中1 &gt; 无关0）绝对优先，其次歌手档、
     * 专辑档、逐词覆盖数；可播/源数/音质只在以上全同后才比。
     * 因此与歌名无关的歌（歌名档0）无论歌手/专辑命中、可播与否、源数多少，
     * 都不可能排到任何歌名命中的歌之前。歌手页以歌手名为查询且已过滤歌手，
     * 歌名档多为0、歌手档相同，退化为可播/源数序，行为合理。
     * <p>拼写近似（Lin 搜 hashwalon、原名 Hoshwalon）：精确/前缀/包含全不命中，
     * 只靠公共子串与无关歌同落 2 档、再被歌名长度 tiebreak 压后。现加模糊档：
     * 查询词与歌名词编辑距离足够小（长词容 1–2 个字母差，见 fuzzyMatch 阈值）
     * 时歌名档升到 4（与包含档同级，仍低于前缀/完全相等），模糊相似度作
     * 元组末位在同档内细排；短词不升档，防无关歌靠一字之差误升。
     * <p>多词查询整体优先：模糊升档须覆盖多数查询词（精确或近似命中数过半），
     * 单个近似词（如搜 Shape of You 时歌名只有 Shapes）不升到包含档；
     * 歌名命中两个以上查询词、或歌名命中一词且歌名+歌手+专辑覆盖过半
     * （歌名+歌手式查询，如「周杰伦 晴天」对晴天/周杰伦）落 3 档，
     * 只命中单个词/单字的歌名最高 2 档，不得压过整体/多词命中。
     * 单词查询（晴天、hashwalon）口径不变。
     * 版本降档：歌名/专辑带伴奏/Instrumental/Karaoke/Remix/Live/翻唱/Cover/
     * Tribute 等标记、而查询没带版本词时，歌手档之后降一档——同名同歌手档时
     * 原唱/录音室版在前、伴奏版靠后；查询本身带版本词（用户就想找伴奏）不降。
     * 元组：{歌名档, 歌手档, 版本降档(0/-1), 专辑档, 逐词覆盖, 模糊相似度}。
     */
    private static int[] relevanceKey(UnifiedTrack track, String queryNorm, List<String> tokens) {
        if (queryNorm.isEmpty()) return new int[]{0, 0, 0, 0, 0, 0};
        String nameNorm = relevanceNormalize(track.name);
        String variantNorm = relevanceNormalize(variantName(track.name));
        List<String> singers = singerForms(track.singer);
        String albumNorm = relevanceNormalize(track.album);
        int nameTier;
        if (nameNorm.equals(queryNorm) || variantNorm.equals(queryNorm)) nameTier = 6;
        else if (nameNorm.startsWith(queryNorm) || variantNorm.startsWith(queryNorm)) nameTier = 5;
        else if (nameNorm.contains(queryNorm) || variantNorm.contains(queryNorm)) nameTier = 4;
        else if (tokens.contains(nameNorm) || tokens.contains(variantNorm)
                || (nameNorm.length() >= 2 && queryNorm.contains(nameNorm))
                || (variantNorm.length() >= 2 && queryNorm.contains(variantNorm))) nameTier = 3;
        else {
            nameTier = 0;
            for (String token : tokens) {
                if (token.length() >= 2 && (nameNorm.startsWith(token)
                        || variantNorm.startsWith(token) || nameNorm.contains(token)
                        || variantNorm.contains(token))) {
                    nameTier = Math.max(nameTier, 2);
                } else if (!token.isEmpty() && (nameNorm.contains(token)
                        || variantNorm.contains(token))) {
                    nameTier = Math.max(nameTier, 1);
                }
            }
        }
        if (nameTier == 0 && (longestCommonSubstring(nameNorm, queryNorm) >= 2
                || longestCommonSubstring(variantNorm, queryNorm) >= 2)) {
            // 中文连写查询（周杰伦晴天）或歌名带版本后缀（晴天Live）时
            // 全查询匹配失效，靠最长公共子串给部分歌名档，仍低于词命中档，
            // 且歌手档在其后区分同子串的无关歌（杰伦 vs 晴天+周杰伦）。
            nameTier = 2;
        }
        List<String> nameTokens = queryTokens(variantName(track.name));
        int[] fuzzy = fuzzyMatch(nameTokens, tokens);
        if (nameTier < 4 && fuzzy[1] == 1
                && (tokens.size() <= 1 || fuzzy[2] * 2 > tokens.size())) {
            // 拼写近似升到包含档：hashwalon→Hoshwalon 这类一字之差不再与
            // 无关歌同档靠长度排；仍低于前缀/完全相等，精确命中恒在前。
            // 多词查询须多数词被精确/近似覆盖才升：Shapes 单词近似
            // Shape of You 里的一个词，不许顶到整体命中前面。
            nameTier = 4;
        }
        int singerTier = 0;
        for (String form : singers) {
            if (form.equals(queryNorm) || tokens.contains(form)) singerTier = Math.max(singerTier, 3);
            else if (form.contains(queryNorm)
                    || (form.length() >= 2 && queryNorm.contains(form))) singerTier = Math.max(singerTier, 2);
            else {
                for (String token : tokens) {
                    if (token.length() >= 2 && form.contains(token)) singerTier = Math.max(singerTier, 1);
                }
            }
        }
        int albumTier = 0;
        if (!albumNorm.isEmpty() && albumNorm.equals(queryNorm)) albumTier = 2;
        else if (!albumNorm.isEmpty() && albumNorm.contains(queryNorm)) albumTier = 1;
        int coverage = 0;
        for (String token : tokens) {
            if (nameNorm.contains(token) || variantNorm.contains(token)
                    || singers.contains(token) || albumNorm.contains(token)) coverage++;
        }
        if (tokens.size() > 1 && nameTier < 4) {
            // 多词整体优先：歌名整词命中数（英文按歌名词整词比，防 of 命中
            // soft 这类子串假覆盖；中文词按子串比，晴天命中晴天娃娃）。
            int nameCoverage = 0;
            for (String token : tokens) {
                if (nameTokens.contains(token)
                        || (hasCjk(token) && (nameNorm.contains(token)
                        || variantNorm.contains(token)))) {
                    nameCoverage++;
                }
            }
            if (nameCoverage >= 2
                    || (nameCoverage >= 1 && coverage * 2 > tokens.size())) {
                // 多词命中（Shape of My Heart 对 Shape of You 命中两词）或
                // 歌名+歌手覆盖过半（周杰伦 晴天 对晴天/周杰伦）落 3 档。
                nameTier = Math.max(nameTier, 3);
            } else {
                // 只命中单个词/单字（歌名 You、Shape、Shapes）最高 2 档，
                // 不压过上面的多词命中，更不压过整体精确/前缀/包含档。
                nameTier = Math.min(nameTier, 2);
            }
        }
        int penalty = versionPenalty(track, queryNorm, tokens);
        return new int[]{nameTier, singerTier, penalty, albumTier, coverage, fuzzy[0]};
    }

    /** 版本标记英文词（整词匹配，防 Alive/Oliver 里含 live 误判；歌名首词不算，
     *  如 Live Forever/Cover Me 这类标题本身以版本词开头的录音室歌曲）。 */
    private static final String[] VERSION_WORDS_EN = {
            "instrumental", "karaoke", "remix", "remixed", "live", "cover", "covers",
            "tribute", "acoustic", "demo", "nightcore", "medley", "slowed", "sped",
            "unplugged", "ringtone"
    };
    /** 版本标记中文词（歌名/专辑规范化串子串匹配）。 */
    private static final String[] VERSION_WORDS_ZH = {
            "伴奏", "翻唱", "纯音乐", "串烧", "不插电", "铃声", "现场版", "演奏版", "dj版"
    };

    /**
     * 版本降档：歌名（首词外）/专辑带版本标记且查询未带版本词时 -1，否则 0。
     * 查询带任一版本词视为用户就想找该版本，全部不降（覆盖数再区分具体版本）。
     */
    private static int versionPenalty(UnifiedTrack track, String queryNorm, List<String> tokens) {
        for (String token : tokens) {
            for (String marker : VERSION_WORDS_EN) if (marker.equals(token)) return 0;
        }
        for (String marker : VERSION_WORDS_ZH) if (queryNorm.contains(marker)) return 0;
        List<String> nameTokens = queryTokens(track.name);
        for (int i = 1; i < nameTokens.size(); i++) {
            for (String marker : VERSION_WORDS_EN) if (marker.equals(nameTokens.get(i))) return -1;
        }
        for (String token : queryTokens(track.album)) {
            for (String marker : VERSION_WORDS_EN) if (marker.equals(token)) return -1;
        }
        String nameAlbumNorm = relevanceNormalize(track.name) + relevanceNormalize(track.album);
        for (String marker : VERSION_WORDS_ZH) if (nameAlbumNorm.contains(marker)) return -1;
        return 0;
    }

    /**
     * 模糊相似度：每个查询词（长度≥2）与歌名词逐一算编辑距离相似度取最佳，
     * 再对查询词取平均，放大 1000 倍作元组末位。
     * 返回 {相似度, 是否有近似命中, 被覆盖的查询词数}：覆盖 = 该词与某歌名词
     * 精确相等或近似命中，多词升档靠它判多数覆盖（见 relevanceKey）。
     * 近似阈值防误升无关歌——词长≥5 且距离≤1，或词长≥8 且距离≤2
     * （hashwalon/hoshwalon 距离1升档；晴天/情天这类短词一字之差不升）。
     */
    private static int[] fuzzyMatch(List<String> nameTokens, List<String> tokens) {
        int counted = 0;
        int covered = 0;
        double total = 0;
        boolean promotable = false;
        for (String token : tokens) {
            if (token.length() < 2) continue;
            counted++;
            double best = 0;
            boolean tokenCovered = false;
            for (String nameToken : nameTokens) {
                if (nameToken.length() < 2 || nameToken.length() > 40 || token.length() > 40) continue;
                int distance = editDistance(token, nameToken);
                int maxLength = Math.max(token.length(), nameToken.length());
                double similarity = 1.0 - (double) distance / maxLength;
                if (similarity > best) best = similarity;
                if (distance == 0) tokenCovered = true;
                // 只认近似命中（距离≥1）作升档信号：多词查询里一个词精确命中
                // （如 Shape of You 里的 Shape）本身不升档，否则 Shape of My
                // Heart 会被抬到包含档；精确命中只计入覆盖数。
                if (distance >= 1 && ((maxLength >= 5 && distance <= 1)
                        || (maxLength >= 8 && distance <= 2))) {
                    promotable = true;
                    tokenCovered = true;
                }
            }
            if (tokenCovered) covered++;
            total += best;
        }
        if (counted == 0) return new int[]{0, 0, 0};
        return new int[]{(int) Math.round(total / counted * 1000), promotable ? 1 : 0, covered};
    }

    /** 编辑距离（歌名词/查询词都很短，O(n·m) 可接受，锁内调用）。 */
    private static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            prev = cur;
        }
        return prev[b.length()];
    }

    /** 最长公共子串长度（歌名/查询都很短，O(n·m) 可接受，锁内调用）。 */
    private static int longestCommonSubstring(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        int best = 0;
        int[] prev = new int[b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            for (int j = 1; j <= b.length(); j++) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    if (cur[j] > best) best = cur[j];
                }
            }
            prev = cur;
        }
        return best;
    }

    /**
     * 聚合搜索排序：歌名档绝对优先（见 relevanceKey），可播只在相关性
     * 元组全同后排前。首卡即排序第一，名字最接近的作首卡。
     * 排序键/源数预计算一次，比较器只查缓存（本方法在 SearchState 锁内调用）。
     */
    static void sortByRelevance(List<UnifiedTrack> tracks, String query) {
        String queryNorm = relevanceNormalize(query);
        List<String> tokens = queryTokens(query);
        Map<UnifiedTrack, int[]> keys = new HashMap<>();
        Map<UnifiedTrack, Integer> sourceCounts = new HashMap<>();
        for (UnifiedTrack track : tracks) {
            keys.put(track, relevanceKey(track, queryNorm, tokens));
            sourceCounts.put(track, track.playableSourceCount());
        }
        tracks.sort((a, b) -> {
            int[] keyA = keys.get(a);
            int[] keyB = keys.get(b);
            for (int i = 0; i < keyA.length; i++) {
                int compare = Integer.compare(keyB[i], keyA[i]);
                if (compare != 0) return compare;
            }
            int compare = Boolean.compare(b.isPlayable(), a.isPlayable());
            if (compare != 0) return compare;
            compare = Integer.compare(sourceCounts.getOrDefault(b, 0),
                    sourceCounts.getOrDefault(a, 0));
            if (compare != 0) return compare;
            int qualityA = a.candidates.isEmpty() ? 0 : a.candidates.get(0).qualityRank;
            int qualityB = b.candidates.isEmpty() ? 0 : b.candidates.get(0).qualityRank;
            compare = Integer.compare(qualityB, qualityA);
            if (compare != 0) return compare;
            // 同档最后保留源原始序（Apple/平台自己的相关性序），
            // 不让歌名长度/字典序把源排第一的原唱顶到后面；都未知才比长度。
            compare = Integer.compare(a.sourceOrder, b.sourceOrder);
            if (compare != 0) return compare;
            compare = Integer.compare(String.valueOf(a.name).length(),
                    String.valueOf(b.name).length());
            if (compare != 0) return compare;
            compare = String.valueOf(a.name).compareTo(String.valueOf(b.name));
            if (compare != 0) return compare;
            return String.valueOf(a.singer).compareTo(String.valueOf(b.singer));
        });
    }

    private static final class TrackBuilder {
        final String nameKey;
        String singerKey = "";
        String name = "";
        String singer = "";
        String album = "";
        String cover = "";
        long durationMs;
        /** 候选里最靠前的来源原始序，合并后作同档 tiebreak。 */
        int sourceOrder = Integer.MAX_VALUE;
        final List<Candidate> candidates = new ArrayList<>();
        final Set<String> candidateIds = new HashSet<>();

        TrackBuilder(String nameKey) {
            this.nameKey = nameKey;
        }

        void add(Candidate candidate, String candidateSingerKey) {
            MusicTrack track = candidate.track;
            String identity = candidate.kind + "|" + track.source + "|" + track.t4SiteKey + "|" + track.id;
            if (candidateIds.add(identity)) candidates.add(candidate);
            sourceOrder = Math.min(sourceOrder, candidate.sourceOrder);
            if (singerKey.isEmpty() && !candidateSingerKey.isEmpty()) {
                singerKey = candidateSingerKey;
                singer = track.singer == null ? "" : track.singer;
            }
            if (name.isEmpty() || (track.name != null && track.name.length() < name.length()
                    && (normalize(track.name).equals(nameKey)
                    || matchKey(track.name).equals(nameKey)))) {
                name = track.name == null ? "" : track.name;
            }
            if (album.isEmpty() && !TextUtils.isEmpty(track.album)) album = track.album;
            if (cover.isEmpty() && !TextUtils.isEmpty(track.effectiveCover())) cover = track.effectiveCover();
            durationMs = Math.max(durationMs, track.durationMs);
        }

        UnifiedTrack build() {
            List<Candidate> sorted = new ArrayList<>(candidates);
            sorted.sort(Comparator.comparingInt((Candidate c) -> c.qualityRank).reversed());
            String displaySinger = singer;
            if (displaySinger.isEmpty() && !sorted.isEmpty()) displaySinger = sorted.get(0).track.singer;
            return new UnifiedTrack(nameKey + "|" + singerKey, name,
                    displaySinger == null ? "" : displaySinger, album, cover, durationMs, sorted,
                    new ArrayList<>(), sourceOrder);
        }
    }

    private static int relevance(UnifiedTrack track, String queryNorm) {
        if (queryNorm.isEmpty()) return track.candidates.size();
        String nameNorm = normalize(track.name);
        String singerNorm = normalize(track.singer);
        int score = 0;
        if (nameNorm.equals(queryNorm)) score += 100;
        else if (nameNorm.contains(queryNorm)) score += 60;
        else if (queryNorm.contains(nameNorm) && !nameNorm.isEmpty()) score += 40;
        if (!singerNorm.isEmpty() && (singerNorm.contains(queryNorm) || queryNorm.contains(singerNorm))) score += 30;
        score += track.candidates.size() * 2;
        if (!track.candidates.isEmpty()) score += track.candidates.get(0).qualityRank / 10;
        return score;
    }

    // ---------- 播放解析容灾 ----------

    /** 异步容灾解析（主线程回调）：候选按音质降序逐个试，成功即返回。 */
    public static Token resolve(MusicTrack track, ResolveCallback callback) {
        Token token = new Token();
        EXECUTOR.execute(() -> {
            try {
                ResolvedTrack resolved = resolveSync(track);
                post(token, () -> callback.onSuccess(resolved));
            } catch (Exception e) {
                String message = messageOf(e);
                post(token, () -> callback.onError(message));
            }
        });
        return token;
    }

    /** 统一搜索点歌：等价 resolve(track.toPlayableTrack(), callback)。 */
    public static Token resolve(UnifiedTrack track, ResolveCallback callback) {
        return resolve(track == null ? null : track.toPlayableTrack(), callback);
    }

    /**
     * 同步容灾解析（后台线程调用，MusicService 播放路径用）：
     * track 带 unifiedCandidates 时按音质排序逐个候选试（本地文件优先；
     * T4 候选内先试高音质线路并自动选最高音质；洛雪候选走多音源容灾），
     * 无候选时只试 track 本身（兼容旧队列/收藏/下载）。全部失败抛汇总原因。
     */
    public static ResolvedTrack resolveSync(MusicTrack track) throws IOException {
        if (track == null) throw new IOException("歌曲信息无效");
        // 代表名本身是 explicit 版（旧收藏/最近/已下载）整首不播，
        // 不拿干净候选音频顶 explicit 标题；代表名干净时只剔 explicit 候选。
        if (isAdultBlockedTrack(track)) throw new IOException("该歌曲已被成人内容屏蔽");
        List<MusicTrack> candidates = new ArrayList<>();
        if (!track.candidates().isEmpty()) candidates.addAll(track.candidates());
        else candidates.add(track);
        // 解析层复查成人屏蔽：旧队列/收藏里代表名干净、候选是 explicit 版
        // 时不播 explicit 音频，只在干净候选间容灾；全是 explicit 版直接
        // 报错（不删收藏/下载，关屏蔽后可播）。本地文件同口径。
        candidates.removeIf(MusicUnified::isAdultBlockedTrack);
        if (candidates.isEmpty()) throw new IOException("该歌曲已被成人内容屏蔽");
        candidates.sort(Comparator.comparingInt(MusicUnified::candidateRank).reversed());
        List<String> failures = new ArrayList<>();
        Set<String> tried = new HashSet<>();
        for (MusicTrack candidate : candidates) {
            if (candidate == null) continue;
            String identity = candidate.source + "|" + candidate.t4SiteKey + "|" + candidate.t4Flag
                    + "|" + candidate.t4EpisodeUrl + "|" + candidate.id + "|" + candidate.localPath;
            if (!tried.add(identity)) continue;
            String label = TextUtils.isEmpty(candidate.sourceLabel) ? labelOf(candidate) : candidate.sourceLabel;
            try {
                ResolvedTrack resolved = resolveCandidate(candidate, label);
                // 把实际音质信息回填代表 track，播放页音质入口据此展示。
                if (resolved.resolved.qualityNames != null && !resolved.resolved.qualityNames.isEmpty()) {
                    track.t4QualityNames = new ArrayList<>(resolved.resolved.qualityNames);
                    track.t4QualityIndex = resolved.resolved.qualityIndex;
                }
                if (!TextUtils.isEmpty(resolved.qualityLabel)) track.qualityLabel = resolved.qualityLabel;
                if (!TextUtils.isEmpty(resolved.sourceLabel)) track.sourceLabel = resolved.sourceLabel;
                return resolved;
            } catch (Exception e) {
                failures.add(label + "：" + messageOf(e));
            }
        }
        if (failures.size() == 1) throw new IOException(failures.get(0));
        throw new IOException("全部来源解析失败（" + String.join("；", failures.subList(0, Math.min(4, failures.size()))) + "）");
    }

    private static ResolvedTrack resolveCandidate(MusicTrack candidate, String label) throws Exception {
        // 无可播源的 Apple 条目（旧队列/收藏等漏网）：直接报错，不走洛雪/T4 解析，
        // 容灾循环会继续试其余候选，全是这种条目时把原因报给播放页。
        if (candidate.isAppleOnly()) {
            throw new IOException("该歌曲暂无可播放来源");
        }
        if (candidate.isLocal() && new File(candidate.localPath).exists()) {
            return new ResolvedTrack(
                    new MusicT4.Resolved(Uri.fromFile(new File(candidate.localPath)).toString(), null),
                    candidate, TextUtils.isEmpty(label) ? "本地" : label, "本地文件");
        }
        if (candidate.isT4()) {
            // 站内线路（音质）按等级降序逐个试，线路内再自动选最高音质。
            List<String[]> variants = new ArrayList<>();
            variants.add(new String[]{candidate.t4Flag == null ? "" : candidate.t4Flag, candidate.t4EpisodeUrl,
                    TextUtils.isEmpty(candidate.qualityLabel) ? "" : candidate.qualityLabel});
            if (candidate.t4FlagKeys != null && candidate.t4FlagUrls != null) {
                int count = Math.min(candidate.t4FlagKeys.size(), candidate.t4FlagUrls.size());
                for (int i = 0; i < count; i++) {
                    String name = candidate.t4FlagNames != null && i < candidate.t4FlagNames.size()
                            ? candidate.t4FlagNames.get(i) : "";
                    variants.add(new String[]{candidate.t4FlagKeys.get(i), candidate.t4FlagUrls.get(i), name});
                }
            }
            variants.sort(Comparator.comparingInt((String[] v) -> MusicT4.qualityRank(v[2])).reversed());
            List<String> failures = new ArrayList<>();
            Set<String> tried = new HashSet<>();
            for (String[] variant : variants) {
                if (TextUtils.isEmpty(variant[1]) || !tried.add(variant[0] + "|" + variant[1])) continue;
                MusicTrack clone = candidate.copy();
                clone.unifiedCandidates = new ArrayList<>();
                clone.t4Flag = variant[0];
                clone.t4EpisodeUrl = variant[1];
                clone.t4QualityIndex = -1;
                try {
                    MusicT4.Resolved resolved = siteCall(candidate.t4SiteKey, () -> MusicT4.resolvePreferHighest(clone));
                    String quality = variant[2];
                    if (resolved.qualityNames != null && resolved.qualityIndex >= 0
                            && resolved.qualityIndex < resolved.qualityNames.size()) {
                        quality = resolved.qualityNames.get(resolved.qualityIndex);
                    }
                    if (TextUtils.isEmpty(quality)) quality = "自动音质";
                    return new ResolvedTrack(resolved, candidate, label, quality);
                } catch (Exception e) {
                    failures.add(messageOf(e));
                }
            }
            throw new IOException(failures.isEmpty() ? "站点解析失败" : failures.get(0));
        }
        String url = LxHost.resolve(candidate);
        String quality = TextUtils.isEmpty(candidate.qualityLabel) ? "洛雪自动" : candidate.qualityLabel;
        return new ResolvedTrack(new MusicT4.Resolved(url, null), candidate, label, quality);
    }

    /** 候选有效音质等级：本地最高；T4 看最高线路/音质提示；洛雪可用时按 320K 档、未导入垫底。 */
    public static int candidateRank(MusicTrack track) {
        if (track == null) return 0;
        if (track.isAppleOnly()) return 0;
        if (track.isLocal() && new File(track.localPath).exists()) return 1000;
        if (track.isT4()) {
            int rank = MusicT4.qualityRank(track.qualityLabel);
            if (track.t4FlagNames != null) {
                for (String name : track.t4FlagNames) rank = Math.max(rank, MusicT4.qualityRank(name));
            }
            return rank;
        }
        return MusicSourceManager.hasEnabledSources() ? 70 : 10;
    }

    private static String labelOf(MusicTrack track) {
        if ("apple".equals(track.source)) {
            return TextUtils.isEmpty(track.sourceLabel) ? "Apple" : track.sourceLabel;
        }
        if (track.isT4()) {
            Site site = findSite(track.t4SiteKey);
            String label = site == null ? "" : MusicT4.shortName(site);
            return label.isEmpty() ? "网络源" : label;
        }
        return MusicPlatforms.nameOf(track.source);
    }

    // ---------- 工具 ----------

    private interface SiteCall<T> {
        T run() throws Exception;
    }

    /** 同站串行、异站并行地执行 SiteApi 调用。 */
    private static <T> T siteCall(String siteKey, SiteCall<T> call) throws Exception {
        Object lock = SITE_LOCKS.computeIfAbsent(siteKey == null ? "" : siteKey, key -> new Object());
        synchronized (lock) {
            return call.run();
        }
    }

    /** 按 key 找站：先全部汇入音乐站（配置源+脚本源），再跨两源兜底（旧队列/收藏）。 */
    private static Site findSite(String siteKey) {
        for (Site site : MusicT4.allMusicSites()) {
            if (site.getKey().equals(siteKey)) return site;
        }
        return com.fongmi.android.tv.api.config.VodConfig.get().getSite(siteKey == null ? "" : siteKey);
    }

    /**
     * 洛雪歌单/榜单/歌手/新碟转混排 Item：合成 Vod 填 id/name/pic，
     * platformId/kind 标明来源，description 供 remarks()；成人项返回 null。
     */
    private static Item lxItem(MusicPlatforms.Platform platform, String kind, String id,
                               String name, String cover, String description) {
        if (platform == null || TextUtils.isEmpty(id) || TextUtils.isEmpty(name)) return null;
        if (AdultFilter.isEnabled() && AdultFilter.matchesExplicit(name, description)) return null;
        Vod vod = new Vod();
        vod.setId(id);
        vod.setName(name);
        vod.setPic(cover == null ? "" : cover);
        return new Item(vod, LX_SITE_PREFIX + platform.id, platform.name, platform.id, kind, description);
    }

    /** 洛雪歌曲转热歌榜候选：填来源/音质徽标、成人过滤、上限截断。 */
    private static List<Candidate> lxCandidates(MusicPlatforms.Platform platform,
                                                List<MusicTrack> tracks, String playlistCover) {
        List<Candidate> candidates = new ArrayList<>();
        if (tracks == null) return candidates;
        String quality = MusicSourceManager.hasEnabledSources() ? "洛雪自动" : "洛雪未导入";
        int rank = MusicSourceManager.hasEnabledSources() ? 70 : 10;
        for (MusicTrack track : tracks) {
            if (candidates.size() >= MAX_HOT_TRACKS_PER_SOURCE) break;
            if (track == null || TextUtils.isEmpty(track.id) || TextUtils.isEmpty(track.name)) continue;
            if (isAdultBlockedTrack(track)) continue;
            if (TextUtils.isEmpty(track.source)) track.source = platform.id;
            track.sourceLabel = platform.name;
            track.qualityLabel = quality;
            if (TextUtils.isEmpty(track.playlistCover) && !TextUtils.isEmpty(playlistCover)) {
                track.playlistCover = playlistCover;
            }
            candidates.add(new Candidate(track, "lx", platform.name, quality, rank));
        }
        return candidates;
    }

    private static List<Item> toItems(Site site, List<Vod> vods) {
        return toItems(site, null, vods);
    }

    private static List<Item> toItems(Site site, SiteCategory siteCategory, List<Vod> vods) {
        List<Item> items = new ArrayList<>();
        if (vods == null) return items;
        String siteKey = siteCategory != null ? siteCategory.siteKey : site == null ? "" : site.getKey();
        String label = siteCategory != null ? siteCategory.sourceLabel
                : site == null ? "" : MusicT4.shortName(site);
        for (Vod vod : vods) {
            if (vod == null || TextUtils.isEmpty(vod.getId()) || TextUtils.isEmpty(vod.getName())) continue;
            if (AdultFilter.isEnabled()
                    && AdultFilter.matchesExplicit(vod.getName(), vod.getRemarks(), vod.getTypeName())) continue;
            items.add(new Item(vod, siteKey, label));
        }
        return items;
    }

    private static boolean isArtistCategory(Category category) {
        if (category == null) return false;
        if ("歌手".equals(category.name)) return true;
        for (SiteCategory siteCategory : category.sites) {
            if (KIND_ARTIST.equals(siteCategory.kind)) return true;
        }
        return false;
    }

    /**
     * 歌手去重合并源：同名歌手（归一化）只留一张卡，保留首现位置与封面（首现无封面取后续），
     * 其余来源挂到 merged，徽标拼全部来源名，点开各源歌曲合并（见 mergedTracksSync）。
     * 同源重复同名也合并；名字归一化为空的不合并。
     */
    private static List<Item> mergeArtists(List<Item> items) {
        Map<String, Item> firstByKey = new LinkedHashMap<>();
        Map<String, List<Item>> alternates = new LinkedHashMap<>();
        List<Item> order = new ArrayList<>();
        for (Item item : items) {
            String key = normalize(item.name());
            if (key.isEmpty() || !firstByKey.containsKey(key)) {
                if (!key.isEmpty()) {
                    firstByKey.put(key, item);
                    alternates.put(key, new ArrayList<>());
                }
                order.add(item);
            } else {
                alternates.get(key).add(item);
            }
        }
        List<Item> result = new ArrayList<>();
        for (Item item : order) {
            List<Item> others = alternates.get(normalize(item.name()));
            if (others == null || others.isEmpty()) {
                result.add(item);
                continue;
            }
            List<String> labels = new ArrayList<>();
            if (!TextUtils.isEmpty(item.sourceLabel)) labels.add(item.sourceLabel);
            String cover = item.cover();
            for (Item other : others) {
                if (!TextUtils.isEmpty(other.sourceLabel) && !labels.contains(other.sourceLabel)) {
                    labels.add(other.sourceLabel);
                }
                if (TextUtils.isEmpty(cover)) cover = other.cover();
            }
            Vod vod = new Vod();
            vod.setId(item.id());
            vod.setName(item.name());
            vod.setPic(cover == null ? "" : cover);
            String label = String.join("·", labels);
            String description = "歌手 · " + (others.size() + 1) + "个源";
            result.add(new Item(vod, item.siteKey, label, item.platformId, item.kind, description, others));
        }
        return result;
    }

    /** 按源序轮转混排并按 站+kind+id 去重（洛雪歌单/榜单 id 可能同号），任一源排前面都不会整段霸屏。 */
    private static List<Item> interleave(List<List<Item>> perSite) {
        List<Item> mixed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int max = 0;
        for (List<Item> items : perSite) max = Math.max(max, items.size());
        for (int i = 0; i < max; i++) {
            for (List<Item> items : perSite) {
                if (i >= items.size()) continue;
                Item item = items.get(i);
                if (seen.add(item.siteKey + "|" + item.kind + "|" + item.id())) mixed.add(item);
            }
        }
        return mixed;
    }

    /** 归一化歌名/歌手：小写、去音质词、只留字母数字（去空格标点），供合并与相关性判断。 */
    static String normalize(String text) {
        if (TextUtils.isEmpty(text)) return "";
        String lower = text.toLowerCase(Locale.ROOT)
                .replace("flac", "").replace("320k", "").replace("128k", "")
                .replace("无损", "").replace("高品质", "").replace("标准音质", "");
        StringBuilder builder = new StringBuilder();
        lower.codePoints().forEach(cp -> {
            if (Character.isLetterOrDigit(cp)) builder.appendCodePoint(cp);
        });
        return builder.toString();
    }

    private static boolean containsNormalized(String text, String queryNorm) {
        if (queryNorm.isEmpty()) return false;
        String norm = normalize(text);
        return !norm.isEmpty() && (norm.contains(queryNorm) || queryNorm.contains(norm));
    }

    /** 歌手合并键：取第一位歌手归一化；歌手为空或只是来源名（T4 兜底）时为空，表示未知。 */
    private static String singerKey(MusicTrack track, String sourceLabel) {
        String singer = track.singer == null ? "" : track.singer.trim();
        if (singer.isEmpty() || singer.equals(sourceLabel)) return "";
        String first = singer.split("[/／、&＆，,;；|｜+＋]")[0];
        int feat = first.toLowerCase(Locale.ROOT).indexOf("feat");
        if (feat > 0) first = first.substring(0, feat);
        return normalize(first);
    }

    private static void post(Token token, Runnable runnable) {
        App.post(() -> {
            if (!token.isCancelled()) runnable.run();
        });
    }

    private static void postError(Token token, Runnable runnable) {
        post(token, runnable);
    }

    private static String messageOf(Exception e) {
        String message = e == null ? "" : e.getMessage();
        return TextUtils.isEmpty(message) ? "网络异常" : message;
    }
}
