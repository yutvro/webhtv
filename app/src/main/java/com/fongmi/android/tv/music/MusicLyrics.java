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
* 按歌名+歌手去公开歌词接口匹配（LRCLIB 优先，网易云/QQ 兜底），
* 结果缓存到 Path.tv()/music/lyrics/，下载音乐离线也能显示。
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
String lrc = fromLrcLib(title, artist, track.durationMs);
if (lrc.isEmpty()) lrc = fromPlatform("wy", title, artist);
if (lrc.isEmpty()) lrc = fromPlatform("tx", title, artist);
List<MusicLyric> lyrics = parse(lrc);
if (!lyrics.isEmpty()) write(cache, lrc);
return lyrics;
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

private static String fromLrcLib(String title, String artist, long durationMs) {
try {
HttpUrl.Builder builder = HttpUrl.parse("https://lrclib.net/api/search").newBuilder()
.addQueryParameter("q", artist.isEmpty()? title: title + " " + artist);
Request request = new Request.Builder().url(builder.build())
.header("User-Agent", "WebHTV Lyrics/1.0").build();
try (Response response = CLIENT.newCall(request).execute()) {
if (!response.isSuccessful() || response.body() == null) return "";
JsonArray array = JsonParser.parseString(response.body().string()).getAsJsonArray();
String best = "";
int bestScore = 0;
for (JsonElement element: array) {
if (!element.isJsonObject()) continue;
JsonObject item = element.getAsJsonObject();
String synced = string(item, "syncedLyrics");
if (synced.isEmpty()) continue;
int score = score(title, artist, string(item, "trackName"), string(item, "artistName"));
if (durationMs > 0 && item.has("duration")) {
double diff = Math.abs(item.get("duration").getAsDouble() * 1000 - durationMs);
if (diff < 3000) score += 20;
else if (diff > 30000) score -= 20;
}
if (score > bestScore) {
bestScore = score;
best = synced;
}
}
return bestScore >= 50? best: "";
}
} catch (Exception e) {
return "";
}
}

private static String fromPlatform(String platform, String title, String artist) {
try {
MusicApi api = MusicPlatforms.api(platform);
List<MusicTrack> results = api.search(artist.isEmpty()? title: title + " " + artist);
MusicTrack best = null;
int bestScore = 0;
for (MusicTrack item: results == null? new ArrayList<MusicTrack>(): results) {
int score = score(title, artist, clean(item.name), clean(item.singer));
if (score > bestScore) {
bestScore = score;
best = item;
}
}
if (best == null || bestScore < 50) return "";
List<MusicLyric> lyrics = api.lyrics(best.id);
if (lyrics == null || lyrics.isEmpty()) return "";
StringBuilder sb = new StringBuilder();
for (MusicLyric line: lyrics) {
sb.append(String.format(Locale.US, "[%02d:%02d.%03d]%s\n",
line.timeMs / 60000, line.timeMs / 1000 % 60, line.timeMs % 1000, line.text));
}
return sb.toString();
} catch (Exception e) {
return "";
}
}

private static int score(String title, String artist, String candTitle, String candArtist) {
String t = normalize(title), ct = normalize(candTitle);
int score = 0;
if (!t.isEmpty() && t.equals(ct)) score += 60;
else if (!t.isEmpty() && (ct.contains(t) || t.contains(ct))) score += 35;
if (!artist.isEmpty()) {
String a = normalize(artist), ca = normalize(candArtist);
if (a.equals(ca)) score += 40;
else if (!ca.isEmpty() && (ca.contains(a) || a.contains(ca))) score += 20;
} else {
score += 10;
}
return score;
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

private static File cacheFile(String title, String artist) {
File dir = new File(new File(Path.tv(), "music"), "lyrics");
if (!dir.exists()) dir.mkdirs();
return new File(dir, md5(normalize(title) + "|" + normalize(artist)) + ".lrc");
}

private static String read(File file) {
try {
return file!= null && file.isFile()
? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8): "";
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
