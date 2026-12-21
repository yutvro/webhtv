package com.fongmi.android.tv.miniapp;

import android.text.TextUtils;
import android.util.Base64;
import androidx.collection.ArrayMap;

import com.github.catvod.net.OkHttp;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 海阔式云口令 / 明文口令的识别、拉取与生成（照 OK影视/海阔功能形态独立实现）。
 *
 * <p>云口令格式：{@code 云N oooole/路径[@密码]}（实际分享文本里常无空格，
 * 如 {@code 云6oooole/xxxxxx/abcd1234}，也可能被 {@code $...$} 包裹或后跟
 * {@code @import=...}）。{@code oooole} 是占位段，真实域名由通道号 N 决定，
 * 路径原样拼到通道域名后；云端存的是规则 JSON 的 base64（也兼容明文 JSON）。
 *
 * <p>通道表（N → 服务）：1=pastebin、2=apidb、5=textdb、6=pasteme、
 * 7=note.ms、9=txtpad、10=hastebin；cmd.im 作为云5 的备用域名一并尝试。
 * 拉取时按候选域名顺序尝试，首个能解出规则内容的胜出，单通道域名变更
 * 不至于整条口令失效。上传仅实现有公开免登录接口的通道
 * （hastebin / note.ms / pasteme / txtpad / cmd.im 尽力而为），
 * pastebin 需开发者 key、apidb/textdb 无公开写入接口，明确报错不假装成功。
 *
 * <p>明文口令：{@code 小程序￥home_rule￥<base64或JSON>}、
 * {@code ￥home_rule_url￥<链接>}（￥/¥ 均可）。本类只做文本搬运与编解码，
 * 规则入库与成人过滤仍走 {@link MiniStore}，不绕过任何过滤。
 */
public final class MiniCloud {

    public enum Kind {NONE, CLOUD_TOKEN, PLAIN_RULE, RULE_URL, JSON, LINK}

    /** 剪贴板/粘贴文本的识别结果。 */
    public static final class Detected {
        public final Kind kind;
        /** 命中的口令原文（云口令/明文口令），JSON/LINK 时为原文修剪版。 */
        public final String token;
        /** 云通道号，非云口令为 0。 */
        public final int channel;
        /** 口令自带密码（@密码），无则为空。 */
        public final String password;

        Detected(Kind kind, String token, int channel, String password) {
            this.kind = kind;
            this.token = token == null ? "" : token;
            this.channel = channel;
            this.password = password == null ? "" : password;
        }
    }

    /** 一条云通道：编号、名称、拉取候选域名（按序尝试）、是否支持上传。 */
    public static final class Channel {
        public final int id;
        public final String name;
        public final String[] hosts;
        public final boolean uploadable;

        Channel(int id, String name, boolean uploadable, String... hosts) {
            this.id = id;
            this.name = name;
            this.uploadable = uploadable;
            this.hosts = hosts;
        }

        public String label() {
            return "云" + id + " · " + name;
        }
    }

    private static final Channel[] CHANNELS = {
            new Channel(1, "pastebin", false, "https://pastebin.com"),
            new Channel(2, "apidb", false, "https://pasteme.tyrantg.com", "https://apidb.tyrantg.com"),
            new Channel(5, "textdb", true, "https://cmd.im", "https://textdb.online"),
            new Channel(6, "pasteme", true, "https://pasteme.tyrantg.com"),
            new Channel(7, "note.ms", true, "https://note.ms"),
            new Channel(9, "txtpad", true, "https://txtpad.cn"),
            new Channel(10, "hastebin", true, "https://hastebin.com"),
    };

    // 云N [空格] oooole/路径 [@密码]；路径不含空白/$，密码止于空白/$。
    private static final Pattern CLOUD_PATTERN =
            Pattern.compile("云\\s*(\\d{1,2})\\s*oooole/([^\\s$@]+)(?:@([^\\s$]+))?");
    // 无 oooole 占位的变体：云N/路径 或 云N 路径（路径至少含一个 / 或为纯 id）。
    private static final Pattern CLOUD_BARE_PATTERN =
            Pattern.compile("云\\s*(\\d{1,2})\\s*/\\s*([A-Za-z0-9_\\-./]+)(?:@([^\\s$]+))?");
    private static final Pattern PLAIN_PATTERN =
            Pattern.compile("[￥¥]\\s*home_rule\\s*[￥¥]\\s*([^\\s$]+)");
    private static final Pattern PLAIN_URL_PATTERN =
            Pattern.compile("[￥¥]\\s*home_rule_url\\s*[￥¥]\\s*(https?://[^\\s$]+)");
    private static final Pattern LINK_PATTERN =
            Pattern.compile("https?://[^\\s$\"'<>]+");
    // 已知云服务直链（粘贴整条链接也能识别为云口令来源）。
    private static final Pattern KNOWN_HOST_PATTERN = Pattern.compile(
            "https?://(pasteme\\.tyrantg\\.com|pastebin\\.com|hastebin\\.com|note\\.ms|txtpad\\.cn|cmd\\.im)/([^\\s$\"'<>]+)");

    private MiniCloud() {
    }

    public static List<Channel> channels() {
        List<Channel> list = new ArrayList<>();
        for (Channel channel : CHANNELS) list.add(channel);
        return list;
    }

    public static Channel channel(int id) {
        for (Channel channel : CHANNELS) if (channel.id == id) return channel;
        return null;
    }

    /**
     * 剪贴板口令识别：从任意文本（分享文案里夹带口令也行）中找出
     * 云口令 / 明文口令 / 规则链接 / JSON / 普通链接。识别不到返回 Kind.NONE。
     */
    public static Detected detect(String text) {
        if (TextUtils.isEmpty(text)) return new Detected(Kind.NONE, "", 0, "");
        Matcher plainUrl = PLAIN_URL_PATTERN.matcher(text);
        if (plainUrl.find()) return new Detected(Kind.RULE_URL, plainUrl.group(1), 0, "");
        Matcher cloud = CLOUD_PATTERN.matcher(text);
        if (cloud.find()) {
            return new Detected(Kind.CLOUD_TOKEN, cloud.group(0),
                    parseInt(cloud.group(1)), nullToEmpty(cloud.group(3)));
        }
        Matcher plain = PLAIN_PATTERN.matcher(text);
        if (plain.find()) return new Detected(Kind.PLAIN_RULE, plain.group(0), 0, "");
        Matcher bare = CLOUD_BARE_PATTERN.matcher(text);
        if (bare.find() && channel(parseInt(bare.group(1))) != null) {
            return new Detected(Kind.CLOUD_TOKEN, bare.group(0),
                    parseInt(bare.group(1)), nullToEmpty(bare.group(3)));
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return new Detected(Kind.JSON, trimmed, 0, "");
        }
        Matcher known = KNOWN_HOST_PATTERN.matcher(text);
        if (known.find()) return new Detected(Kind.LINK, known.group(0), channelOfHost(known.group(1)), "");
        Matcher link = LINK_PATTERN.matcher(text);
        if (link.find()) return new Detected(Kind.LINK, link.group(0), 0, "");
        return new Detected(Kind.NONE, "", 0, "");
    }

    public static boolean isCloudToken(String text) {
        return detect(text).kind == Kind.CLOUD_TOKEN;
    }

    private static int channelOfHost(String host) {
        for (Channel channel : CHANNELS) {
            for (String candidate : channel.hosts) if (candidate.contains(host)) return channel.id;
        }
        return 0;
    }

    /**
     * 拉取云口令内容并解码为规则文本（JSON 字符串）。
     * password 为空时用口令自带的 @密码；须在后台线程调用。
     */
    public static String fetch(String token, String password) throws IOException {
        Detected detected = detect(token);
        if (detected.kind == Kind.PLAIN_RULE) return decodePlain(detected.token);
        if (detected.kind == Kind.RULE_URL) return fetchUrlText(detected.token);
        if (detected.kind != Kind.CLOUD_TOKEN) throw new IOException("不是云口令");
        Channel channel = channel(detected.channel);
        if (channel == null) throw new IOException("不支持的云通道：云" + detected.channel);
        String path = cloudPath(detected.token);
        String pass = TextUtils.isEmpty(password) ? detected.password : password;
        IOException last = null;
        for (String url : candidateUrls(channel, path, pass)) {
            try {
                String body = httpGet(url);
                String decoded = decodeCloudBody(body);
                if (!TextUtils.isEmpty(decoded)) return decoded;
                last = new IOException("云" + channel.id + " 返回内容无法识别为规则");
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("云口令拉取失败");
    }

    /** 从口令原文提取 oooole/ 之后的路径（裸变体取云N/ 之后）。 */
    static String cloudPath(String token) {
        Matcher cloud = CLOUD_PATTERN.matcher(token);
        if (cloud.find()) return cloud.group(2);
        Matcher bare = CLOUD_BARE_PATTERN.matcher(token);
        if (bare.find()) return bare.group(2);
        return "";
    }

    /** 通道候选拉取地址：域名 × 路径形态（原样 / 去服务前缀 / raw 形态）。 */
    static List<String> candidateUrls(Channel channel, String path, String password) {
        List<String> urls = new ArrayList<>();
        String clean = path.startsWith("/") ? path.substring(1) : path;
        List<String> paths = new ArrayList<>();
        paths.add(clean);
        // 路径自带服务段（apidb/xxx、xxxxxx/xxx）时也试去掉首段与保留首段两种拼法。
        int slash = clean.indexOf('/');
        if (slash > 0) paths.add(clean.substring(slash + 1));
        for (String host : channel.hosts) {
            for (String candidate : paths) {
                String url = host + "/" + candidate;
                if (channel.id == 1 && !candidate.startsWith("raw/")) url = host + "/raw/" + lastSegment(candidate);
                if (channel.id == 10 && !candidate.startsWith("raw/")) url = host + "/raw/" + lastSegment(candidate);
                if (!TextUtils.isEmpty(password)) {
                    // pasteme/txtpad 形态：路径@密码；其余服务多用 ?password=，两种都试。
                    urls.add(url + "@" + password);
                    urls.add(url + "?password=" + urlEncode(password));
                } else {
                    urls.add(url);
                }
            }
        }
        return urls;
    }

    private static String lastSegment(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /**
     * 云端正文解码：可能是 base64 规则、明文 JSON、HTML 页面里嵌的
     * base64/JSON（note.ms/txtpad/cmd.im 返回网页时）。解不出返回空串。
     */
    static String decodeCloudBody(String body) {
        if (TextUtils.isEmpty(body)) return "";
        String text = body.trim();
        if (looksLikeRuleJson(text)) return text;
        String decoded = tryBase64(text);
        if (looksLikeRuleJson(decoded)) return decoded;
        // HTML 页面：剥标签后在正文里找最长的 base64 串 / JSON 片段。
        String stripped = text.replaceAll("(?s)<script.*?</script>", " ")
                .replaceAll("(?s)<style.*?</style>", " ")
                .replaceAll("<[^>]+>", " ")
                .replace("&quot;", "\"").replace("&amp;", "&")
                .replace("&lt;", "<").replace("&gt;", ">");
        int brace = stripped.indexOf('{');
        int bracket = stripped.indexOf('[');
        int start = brace < 0 ? bracket : (bracket < 0 ? brace : Math.min(brace, bracket));
        if (start >= 0) {
            String json = stripped.substring(start).trim();
            if (looksLikeRuleJson(json)) return json;
        }
        Matcher matcher = Pattern.compile("[A-Za-z0-9+/=_\\-]{80,}").matcher(stripped);
        String best = "";
        while (matcher.find()) if (matcher.group(0).length() > best.length()) best = matcher.group(0);
        if (!best.isEmpty()) {
            decoded = tryBase64(best);
            if (looksLikeRuleJson(decoded)) return decoded;
        }
        return "";
    }

    static boolean looksLikeRuleJson(String text) {
        if (TextUtils.isEmpty(text)) return false;
        String trimmed = text.trim();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return false;
        return trimmed.contains("find_rule") || trimmed.contains("searchFind")
                || trimmed.contains("\"title\"") || trimmed.contains("home_rule");
    }

    static String tryBase64(String text) {
        if (TextUtils.isEmpty(text)) return "";
        String compact = text.replaceAll("\\s+", "");
        if (compact.length() < 16) return "";
        try {
            byte[] bytes = Base64.decode(compact, Base64.DEFAULT);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            try {
                byte[] bytes = Base64.decode(compact, Base64.URL_SAFE);
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                return "";
            }
        }
    }

    /** 明文口令解码：小程序￥home_rule￥ 后是 base64 规则或明文 JSON。 */
    public static String decodePlain(String token) throws IOException {
        Matcher matcher = PLAIN_PATTERN.matcher(token == null ? "" : token);
        if (!matcher.find()) throw new IOException("不是明文口令");
        String payload = matcher.group(1).trim();
        if (looksLikeRuleJson(payload)) return payload;
        String decoded = tryBase64(payload);
        if (looksLikeRuleJson(decoded)) return decoded;
        throw new IOException("明文口令内容无法解码");
    }

    /** 生成明文口令分享文本。 */
    public static String plainToken(String ruleJson) {
        String base64 = Base64.encodeToString(ruleJson.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        return "小程序￥home_rule￥" + base64;
    }

    /**
     * 上传规则到指定云通道并生成云口令。password 可空（支持密码的通道才生效）。
     * 须在后台线程调用；不支持上传的通道抛 IOException 说明原因。
     */
    public static String upload(int channelId, String ruleJson, String password) throws IOException {
        Channel channel = channel(channelId);
        if (channel == null) throw new IOException("不支持的云通道：云" + channelId);
        if (!channel.uploadable) {
            throw new IOException("云" + channelId + "（" + channel.name + "）无公开免登录上传接口，请换其它通道分享");
        }
        String base64 = Base64.encodeToString(ruleJson.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String path;
        switch (channelId) {
            case 10:
                path = uploadHastebin(base64);
                break;
            case 7:
                path = uploadNoteMs(base64);
                break;
            case 6:
                path = uploadPasteme(base64, password);
                break;
            case 9:
                path = uploadTxtpad(base64, password);
                break;
            case 5:
                path = uploadCmdIm(base64, password);
                break;
            default:
                throw new IOException("云" + channelId + " 暂不支持上传");
        }
        String token = "云" + channelId + "oooole/" + path;
        if (!TextUtils.isEmpty(password) && (channelId == 6 || channelId == 9 || channelId == 5)) {
            token += "@" + password;
        }
        return token;
    }

    private static String uploadHastebin(String base64) throws IOException {
        String body = httpPost("https://hastebin.com/documents",
                RequestBody.create(base64, MediaType.parse("text/plain; charset=utf-8")));
        try {
            JsonObject object = JsonParser.parseString(body).getAsJsonObject();
            String key = object.has("key") ? object.get("key").getAsString() : "";
            if (!TextUtils.isEmpty(key)) return key;
        } catch (Exception ignored) {
        }
        throw new IOException("hastebin 上传失败：" + abbreviate(body));
    }

    private static String uploadNoteMs(String base64) throws IOException {
        String name = "mini" + randomToken(10);
        ArrayMap<String, String> params = new ArrayMap<>();
        params.put("t", base64);
        String body = httpPost("https://note.ms/" + name, OkHttp.toBody(params));
        // note.ms 保存成功返回页面本身；回读校验内容确实落盘才算成功。
        String back = httpGet("https://note.ms/" + name);
        if (decodeCloudBody(back).isEmpty() && !back.contains(base64.substring(0, Math.min(40, base64.length())))) {
            throw new IOException("note.ms 上传未确认成功：" + abbreviate(body));
        }
        return name;
    }

    private static String uploadPasteme(String base64, String password) throws IOException {
        ArrayMap<String, String> params = new ArrayMap<>();
        params.put("content", base64);
        params.put("text", base64);
        if (!TextUtils.isEmpty(password)) params.put("password", password);
        String body = httpPost("https://pasteme.tyrantg.com/xxxxxx", OkHttp.toBody(params));
        Matcher matcher = Pattern.compile("xxxxxx/([A-Za-z0-9_\\-]+)").matcher(body);
        if (matcher.find()) return "xxxxxx/" + matcher.group(1);
        throw new IOException("pasteme 上传失败（接口可能已变更）：" + abbreviate(body));
    }

    private static String uploadTxtpad(String base64, String password) throws IOException {
        ArrayMap<String, String> params = new ArrayMap<>();
        params.put("content", base64);
        params.put("text", base64);
        if (!TextUtils.isEmpty(password)) params.put("password", password);
        String body = httpPost("https://txtpad.cn/api/text", OkHttp.toBody(params));
        Matcher matcher = Pattern.compile("txtpad\\.cn/([A-Za-z0-9_\\-/]+)").matcher(body);
        if (matcher.find()) return matcher.group(1);
        throw new IOException("txtpad 上传失败（接口可能已变更）：" + abbreviate(body));
    }

    private static String uploadCmdIm(String base64, String password) throws IOException {
        ArrayMap<String, String> params = new ArrayMap<>();
        params.put("content", base64);
        params.put("text", base64);
        if (!TextUtils.isEmpty(password)) params.put("password", password);
        String body = httpPost("https://cmd.im/api/share", OkHttp.toBody(params));
        Matcher matcher = Pattern.compile("cmd\\.im/([A-Za-z0-9_\\-/]+)").matcher(body);
        if (matcher.find()) return matcher.group(1);
        throw new IOException("cmd.im 上传失败（接口可能已变更）：" + abbreviate(body));
    }

    static String fetchUrlText(String url) throws IOException {
        String body = httpGet(url);
        String decoded = decodeCloudBody(body);
        return TextUtils.isEmpty(decoded) ? body : decoded;
    }

    static String httpGet(String url) throws IOException {
        try (Response response = OkHttp.newCall(OkHttp.client(15000), url).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code() + " " + url);
            if (TextUtils.isEmpty(body)) throw new IOException("返回为空 " + url);
            return body;
        }
    }

    static String httpPost(String url, RequestBody body) throws IOException {
        try (Response response = OkHttp.newCall(OkHttp.client(15000), url, body).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code() + " " + url);
            return text;
        }
    }

    static String randomToken(int length) {
        String alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
        SecureRandom random = new SecureRandom();
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < length; i++) builder.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return builder.toString();
    }

    private static String urlEncode(String text) {
        try {
            return URLEncoder.encode(text, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return text;
        }
    }

    private static String abbreviate(String text) {
        if (TextUtils.isEmpty(text)) return "无返回";
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 80 ? flat.substring(0, 80) + "…" : flat;
    }

    private static int parseInt(String text) {
        try {
            return Integer.parseInt(text);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }

    /** 通道显示名（UI 选通道用），未知通道返回「云N」。 */
    public static String channelName(int channelId) {
        Channel channel = channel(channelId);
        return channel == null ? "云" + channelId : channel.label();
    }

}
