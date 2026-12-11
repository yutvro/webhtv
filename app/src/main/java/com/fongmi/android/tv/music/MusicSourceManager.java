package com.fongmi.android.tv.music;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Prefers;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Request;
import okhttp3.Response;

/** 洛雪音源的本地存储与切换；应用不内置任何音源脚本。 */
public final class MusicSourceManager {

    private static final String KEY_SOURCES = "music_sources";
    private static final String KEY_ACTIVE = "music_active_source";
    private static final Pattern META = Pattern.compile("@(name|description|version|author|homepage)\\s+([^\\r\\n*]+)");

    private MusicSourceManager() {
    }

    public static synchronized List<MusicSource> getSources() {
        String json = Prefers.getString(KEY_SOURCES, "[]");
        try {
            List<MusicSource> list = App.gson().fromJson(json, new TypeToken<List<MusicSource>>() {}.getType());
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static synchronized MusicSource getActive() {
        String id = Prefers.getString(KEY_ACTIVE, "");
        List<MusicSource> sources = getSources();
        for (MusicSource source : sources) if (source.id.equals(id)) return source;
        return sources.isEmpty() ? null : sources.get(0);
    }

    public static synchronized void setActive(String id) {
        Prefers.put(KEY_ACTIVE, id);
        LxHost.reset();
    }

    public static MusicSource importFromUrl(String url) throws IOException {
        if (TextUtils.isEmpty(url) || !(url.startsWith("http://") || url.startsWith("https://"))) throw new IOException("音源链接无效");
        Request request = new Request.Builder().url(url.trim()).header("User-Agent", "Mozilla/5.0").build();
        try (Response response = OkHttp.client(20000).newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("下载音源失败（" + response.code() + "）");
            return importScript(response.body().string());
        }
    }

    public static MusicSource importFromStream(InputStream input) throws IOException {
        return importScript(new String(readAll(input), StandardCharsets.UTF_8));
    }

    public static synchronized MusicSource importScript(String script) throws IOException {
        if (TextUtils.isEmpty(script) || script.length() > 5 * 1024 * 1024) throw new IOException("音源脚本为空或过大");
        // 洛雪音源多为混淆脚本，"lx"/"inited" 常被写成 \x6c\x78 等转义，不能只认明文子串。
        // 以 @name 元数据头 + 对 lx 宿主 API 的引用（明文或混淆形态）作为有效性判断。
        boolean looksLikeLx = script.contains("@name")
                && (script.contains("EVENT_NAMES") || script.contains("inited")
                || script.contains("\\x6c\\x78") || script.contains("globalThis"));
        if (!looksLikeLx) throw new IOException("这不是有效的洛雪音源脚本");
        MusicSource source = parseMetadata(script);
        source.id = "user_api_" + Math.abs(new Random().nextInt()) + "_" + System.currentTimeMillis();
        source.fileName = source.id + ".js";
        source.importedAt = System.currentTimeMillis();
        File file = file(source);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("无法创建音源目录");
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(script.getBytes(StandardCharsets.UTF_8));
        }
        List<MusicSource> sources = getSources();
        sources.add(0, source);
        save(sources);
        Prefers.put(KEY_ACTIVE, source.id);
        LxHost.reset();
        return source;
    }

    public static synchronized void delete(MusicSource target) {
        List<MusicSource> sources = getSources();
        sources.removeIf(source -> source.id.equals(target.id));
        File file = file(target);
        if (file.exists()) file.delete();
        save(sources);
        MusicSource active = getActive();
        Prefers.put(KEY_ACTIVE, active == null ? "" : active.id);
        LxHost.reset();
    }

    public static String readScript(MusicSource source) throws IOException {
        if (source == null) throw new IOException("未导入音源，请先导入洛雪音源脚本");
        File file = file(source);
        if (!file.isFile()) throw new IOException("音源文件已丢失，请重新导入");
        try (InputStream input = new FileInputStream(file)) {
            return new String(readAll(input), StandardCharsets.UTF_8);
        }
    }

    private static MusicSource parseMetadata(String script) {
        MusicSource source = new MusicSource();
        String head = script.substring(0, Math.min(script.length(), 8192));
        Matcher matcher = META.matcher(head);
        while (matcher.find()) {
            String key = matcher.group(1).toLowerCase(Locale.ROOT);
            String value = matcher.group(2).trim();
            switch (key) {
                case "name" -> source.name = value;
                case "description" -> source.description = value;
                case "version" -> source.version = value;
                case "author" -> source.author = value;
                case "homepage" -> source.homepage = value;
            }
        }
        return source;
    }

    private static File file(MusicSource source) {
        return new File(new File(App.get().getFilesDir(), "music_sources"), source.fileName);
    }

    private static void save(List<MusicSource> sources) {
        Prefers.put(KEY_SOURCES, App.gson().toJson(sources));
    }

    private static byte[] readAll(InputStream input) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        return output.toByteArray();
    }
}
