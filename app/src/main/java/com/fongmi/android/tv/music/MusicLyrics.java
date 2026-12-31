package com.fongmi.android.tv.music;

import android.text.TextUtils;

import com.fongmi.android.tv.music.api.MusicApi;
import com.fongmi.android.tv.music.api.MusicPlatforms;
import com.fongmi.android.tv.music.bean.MusicLyric;
import com.fongmi.android.tv.music.bean.MusicTrack;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
* T4 音频站歌曲歌词：站源 detail/playerContent 没有歌词字段，
* 按歌名+歌手去公开歌词接口匹配（LRCLIB 优先，网易云/QQ 兜底）。
* A3：歌手已知时歌手必须匹配（同名不同唱直接淘汰），歌手未知时须歌名
* 精确+时长吻合；只有高置信结果才缓存，低置信不落盘。
* 缓存放在 Path.cache()/lyrics/music/（设置页「清理缓存」覆盖 lyrics 目录），
* 配错可清缓存纠正；旧 Path.tv()/music/lyrics/ 缓存不再读取。
* 必须后台线程调用；匹配不到返回空列表，不抛错。
*/
public final class MusicLyrics {

private static final Pattern TIME = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
private static final OkHttpClient CLIENT = OkHttp.client().newBuilder()
.connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build();

private MusicLyrics() {
}

public static List<MusicLyric> load(MusicTrack track) {
if (track == null) return new ArrayList<>();
String[] query = titleArtist(track);
String title = query[0], artist = query[1];
if (title.isEmpty()) return new ArrayList<>();
File cache = cacheFile(title, artist);
List<MusicLyric> cached = parse(read(cache));
if (!cached.isEmpty()) return cached;
deleteLegacyCache(title, artist);
Match match = fromLrcLib(title, artist, track.durationMs);
if (match == null) match = fromPlatform("wy", title, artist, track.durationMs);
if (match == null) match = fromPlatform("tx", title, artist, track.durationMs);
if (match == null) return new ArrayList<>();
List<MusicLyric> lyrics = parse(match.lrc);
// 低置信只本次显示、不缓存，下次仍可重新匹配纠正。
if (!lyrics.isEmpty() && match.confident) write(cache, match.lrc);
return lyrics;
}

/** 删掉本首歌的缓存并重新匹配（配错时纠正入口）。后台线程调用。 */
public static List<MusicLyric> refresh(MusicTrack track) {
if (track != null) {
String[] query = titleArtist(track);
try {
Files.deleteIfExists(cacheFile(query[0], query[1]).toPath());
} catch (Exception ignored) {
}
}
return load(track);
}

/** 清空全部音乐歌词缓存（只删 cache/lyrics/music 下文件）。后台线程调用。 */
public static void clearCache() {
File[] files = cacheDir().listFiles();
if (files == null) return;
for (File file: files) if (file.isFile()) file.delete();
}

/** 一次匹配结果：confident 才允许落盘缓存。 */
private static final class Match {
final String lrc;
final int score;
final boolean confident;

Match(String lrc, int score, boolean confident) {
this.lrc = lrc;
this.score = score;
this.confident = confident;
}
}

/** 歌名清洗：集名常是「歌名 - 专辑」，歌手在 actor；也兼容「歌手 - 歌名」。 */
static String[] titleArtist(MusicTrack track) {
String name = clean(track.name);
String singer = clean(track.singer);
// singer 是站点名兜底（含 | 或「音乐/电台」）时不当歌手用
if (singer.contains("|") || singer.contains("音乐") || singer.contains("电台")) singer = "";
String title = name;
int dash = name.indexOf(" - ");
if (dash > 0) {
String left = name.substring(0, dash).trim();
String right = name.substring(dash + 3).trim();
if (!singer.isEmpty() && normalize(left).equals(normalize(singer))) title = right;
else title = left;
}
title = title.replaceAll("(?i)\\s*[\\(\\[]", "").trim();
return new String[]{title, singer};
}

private static Match fromLrcLib(String title, String artist, long durationMs) {
try {
HttpUrl.Builder builder = HttpUrl.parse("https://lrclib.net/api/search").newBuilder()
.addQueryParameter("q", artist.isEmpty()? title: title + " " + artist);
Request request = new Request.Builder().url(builder.build())
.header("User-Agent", "WebHTV Lyrics/1.0").build();
try (Response response = CLIENT.newCall(request).execute()) {
if (!response.isSuccessful() || response.body() == null) return null;
JsonArray array = JsonParser.parseString(response.body().string()).getAsJsonArray();
Match best = null;
for (JsonElement element: array) {
if (!element.isJsonObject()) continue;
JsonObject item = element.getAsJsonObject();
String synced = string(item, "syncedLyrics");
if (synced.isEmpty()) continue;
long candDurationMs = item.has("duration") && !item.get("duration").isJsonNull()
? (long) (item.get("duration").getAsDouble() * 1000) : 0;
int score = score(title, artist, string(item, "trackName"),
string(item, "artistName"), durationMs, candDurationMs);
if (score < 0) continue;
boolean confident = confident(title, artist, string(item, "trackName"),
string(item, "artistName"), durationMs, candDurationMs);
if (best == null || score > best.score) best = new Match(synced, score, confident);
}
return best;
}
} catch (Exception e) {
return null;
}
}

private static Match fromPlatform(String platform, String title, String artist, long durationMs) {
try {
MusicApi api = MusicPlatforms.api(platform);
List<MusicTrack> results = api.search(artist.isEmpty()? title: title + " " + artist);
MusicTrack best = null;
int bestScore = -1;
for (MusicTrack item: results == null? new ArrayList<MusicTrack>(): results) {
int score = score(title, artist, clean(item.name), clean(item.singer),
durationMs, item.durationMs);
if (score > bestScore) {
bestScore = score;
best = item;
}
}
if (best == null) return null;
List<MusicLyric> lyrics = api.lyrics(best.id);
if (lyrics == null || lyrics.isEmpty()) return null;
StringBuilder sb = new StringBuilder();
for (MusicLyric line: lyrics) {
sb.append(String.format(Locale.US, "[%02d:%02d.%03d]%s\n",
line.timeMs / 60000, line.timeMs / 1000 % 60, line.timeMs % 1000, line.text));
}
return new Match(sb.toString(), bestScore,
confident(title, artist, clean(best.name), clean(best.singer), durationMs, best.durationMs));
} catch (Exception e) {
return null;
}
}

/**
* A3 匹配门槛（-1=淘汰）：
* - 歌名须精确，或一方包含另一方且长度比 >= 0.6；
* - 歌手已知时歌手必须匹配（精确或包含），同名不同唱直接淘汰，
*   不再靠歌名 60 分单独过线（旧阈值 50 即此漏洞）；
* - 歌手未知时只认歌名精确 + 时长差 <= 3 秒，无时长证据不匹配；
* - 双方时长差 > 30 秒视为不同版本淘汰，<= 3 秒加分。
*/
private static int score(String title, String artist, String candTitle, String candArtist,
long durationMs, long candDurationMs) {
String t = normalize(title), ct = normalize(candTitle);
if (t.isEmpty() || ct.isEmpty()) return -1;
boolean titleExact = t.equals(ct);
if (!titleExact && !containsStrong(t, ct)) return -1;
boolean durationClose = durationMs > 0 && candDurationMs > 0
&& Math.abs(durationMs - candDurationMs) <= 3000;
if (durationMs > 0 && candDurationMs > 0
&& Math.abs(durationMs - candDurationMs) > 30000) return -1;
int score = titleExact? 60: 35;
if (!artist.isEmpty()) {
String a = normalize(artist), ca = normalize(candArtist);
if (ca.isEmpty()) return -1;
if (a.equals(ca)) score += 40;
else if (containsStrong(a, ca)) score += 20;
else return -1;
} else {
if (!titleExact || !durationClose) return -1;
score += 20;
}
if (durationClose) score += 20;
return score;
}

/** 高置信才缓存：歌手精确，或歌名精确+歌手包含，或歌名精确+时长吻合。 */
private static boolean confident(String title, String artist, String candTitle, String candArtist,
long durationMs, long candDurationMs) {
String t = normalize(title), ct = normalize(candTitle);
boolean titleExact = !t.isEmpty() && t.equals(ct);
boolean durationClose = durationMs > 0 && candDurationMs > 0
&& Math.abs(durationMs - candDurationMs) <= 3000;
if (artist.isEmpty()) return titleExact && durationClose;
String a = normalize(artist), ca = normalize(candArtist);
if (a.equals(ca)) return titleExact || containsStrong(t, ct);
return titleExact && containsStrong(a, ca);
}

/** 一方包含另一方且短/长 >= 0.6，防弱包含误配。 */
private static boolean containsStrong(String a, String b) {
if (a.isEmpty() || b.isEmpty()) return false;
String shorter = a.length() <= b.length()? a: b;
String longer = a.length() <= b.length()? b: a;
return longer.contains(shorter) && shorter.length() * 5 >= longer.length() * 3;
}

static List<MusicLyric> parse(String text) {
List<MusicLyric> list = new ArrayList<>();
if (TextUtils.isEmpty(text)) return list;
for (String line: text.split("\\r?\\n")) {
Matcher matcher = TIME.matcher(line);
List<Long> times = new ArrayList<>();
int end = 0;
while (matcher.find()) {
long millis = 0;
if (matcher.group(3)!= null) millis = Long.parseLong((matcher.group(3) + "000").substring(0, 3));
times.add((Long.parseLong(matcher.group(1)) * 60 + Long.parseLong(matcher.group(2))) * 1000 + millis);
end = matcher.end();
}
String lyric = line.substring(end).trim();
if (times.isEmpty() || lyric.isEmpty()) continue;
for (long time: times) list.add(new MusicLyric(time, lyric));
}
list.sort(Comparator.comparingLong(item -> item.timeMs));
return list;
}

private static File cacheDir() {
File dir = new File(new File(Path.cache(), "lyrics"), "music");
if (!dir.exists()) dir.mkdirs();
return dir;
}

private static File cacheFile(String title, String artist) {
// v2 前缀：旧低门槛缓存即使被拷回来也不会被读到。
return new File(cacheDir(), "v2_" + md5(normalize(title) + "|" + normalize(artist)) + ".lrc");
}

/** 旧缓存目录里本首歌的那一个文件顺手删掉（只删单文件，不扫目录）。 */
private static void deleteLegacyCache(String title, String artist) {
try {
File legacy = new File(new File(new File(Path.tv(), "music"), "lyrics"),
md5(normalize(title) + "|" + normalize(artist)) + ".lrc");
if (legacy.isFile()) legacy.delete();
} catch (Exception ignored) {
}
}

private static String read(File file) {
try {
// 歌词缓存正常几 KB；异常大文件（损坏/被写坏）不整读进内存，视为无缓存重新匹配。
if (file == null || !file.isFile() || file.length() > 1024 * 1024) return "";
return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
} catch (Exception e) {
return "";
}
}

private static void write(File file, String text) {
try {
File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
Files.write(tmp.toPath(), text.getBytes(StandardCharsets.UTF_8));
if (!tmp.renameTo(file)) Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
} catch (Exception ignored) {
}
}

private static String clean(String text) {
if (text == null) return "";
return text.replaceAll("<[^>]+>", "")
.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
.replaceAll("\\s+", " ").trim();
}

private static String normalize(String text) {
return clean(text).toLowerCase(Locale.ROOT)
.replaceAll("[\\s\\-_/\\\\|·•:：,，.。!！?？'\"“”‘’()（）\\[\\]]", "");
}

private static String string(JsonObject object, String key) {
try {
return object!= null && object.has(key) &&!object.get(key).isJsonNull()
? object.get(key).getAsString(): "";
} catch (Exception e) {
return "";
}
}

private static String md5(String text) {
try {
byte[] digest = MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8));
StringBuilder sb = new StringBuilder();
for (byte b: digest) sb.append(String.format(Locale.US, "%02x", b));
return sb.toString();
} catch (Exception e) {
return String.valueOf(text.hashCode());
}
}
}
