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

    /** 当前激活源：优先持久化的 id（须启用），否则第一个启用源；无启用源返回 null。 */
    public static synchronized MusicSource getActive() {
        String id = Prefers.getString(KEY_ACTIVE, "");
        List<MusicSource> sources = getSources();
        for (MusicSource source : sources) if (source.id.equals(id) && source.isEnabled()) return source;
        for (MusicSource source : sources) if (source.isEnabled()) return source;
        return null;
    }

    public static synchronized void setActive(String id) {
        Prefers.put(KEY_ACTIVE, id);
        LxHost.reset();
    }

    /** 是否已导入任意洛雪音源（不看启用状态，UI 决定是否提示导入）。 */
    public static synchronized boolean hasSources() {
        return !getSources().isEmpty();
    }

    /** 是否有可用的（已启用）洛雪音源，统一搜索候选排序/可用性判断用。 */
    public static synchronized boolean hasEnabledSources() {
        for (MusicSource source : getSources()) if (source.isEnabled()) return true;
        return false;
    }

    /**
     * 启用列表（容灾顺序）：激活源在前，其余启用源按导入列表顺序；
     * 停用的源不参与解析。LxHost.resolve 按此顺序逐个尝试。
     */
    public static synchronized List<MusicSource> enabledSources() {
        List<MusicSource> ordered = new ArrayList<>();
        MusicSource active = getActive();
        if (active != null) ordered.add(active);
        for (MusicSource source : getSources()) {
            if (!source.isEnabled()) continue;
            boolean duplicate = false;
            for (MusicSource added : ordered) if (added.id.equals(source.id)) duplicate = true;
            if (!duplicate) ordered.add(source);
        }
        return ordered;
    }

    /** 启用/停用一个音源；停用激活源时激活自动落到下一个启用源。 */
    public static synchronized void setEnabled(String id, boolean enabled) {
        List<MusicSource> sources = getSources();
        for (MusicSource source : sources) if (source.id.equals(id)) source.enabled = enabled;
        save(sources);
        MusicSource active = getActive();
        Prefers.put(KEY_ACTIVE, active == null ? "" : active.id);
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

    /** 本地 .js 文件导入（文件选择器拿到路径后调用；后台线程）。非 .js 后缀直接拒绝。 */
    public static MusicSource importFromFile(File file) throws IOException {
        if (file == null || !file.isFile()) throw new IOException("音源文件不存在");
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".js")) throw new IOException("请选择洛雪音源 .js 文件");
        if (file.length() > 5 * 1024 * 1024) throw new IOException("音源脚本过大");
        try (InputStream input = new FileInputStream(file)) {
            return importFromStream(input);
        }
    }

    /** 异步导入回调：主线程回调（App.post），UI 无需再切线程。 */
    public interface ImportCallback {
        void onImported(MusicSource source);

        void onError(String message);
    }

    /** 链接导入（异步）：下载+校验在后台线程，结果主线程回调。 */
    public static void importFromUrlAsync(String url, ImportCallback callback) {
        com.fongmi.android.tv.utils.Task.execute(() -> {
            try {
                MusicSource source = importFromUrl(url);
                if (callback != null) App.post(() -> callback.onImported(source));
            } catch (Exception e) {
                String message = TextUtils.isEmpty(e.getMessage()) ? "导入失败" : e.getMessage();
                if (callback != null) App.post(() -> callback.onError(message));
            }
        });
    }

    /** 本地 .js 文件导入（异步）：读文件+校验在后台线程，结果主线程回调。 */
    public static void importFromFileAsync(File file, ImportCallback callback) {
        com.fongmi.android.tv.utils.Task.execute(() -> {
            try {
                MusicSource source = importFromFile(file);
                if (callback != null) App.post(() -> callback.onImported(source));
            } catch (Exception e) {
                String message = TextUtils.isEmpty(e.getMessage()) ? "导入失败" : e.getMessage();
                if (callback != null) App.post(() -> callback.onError(message));
            }
        });
    }

    public static synchronized MusicSource importScript(String script) throws IOException {
        if (TextUtils.isEmpty(script) || script.length() > 5 * 1024 * 1024) throw new IOException("音源脚本为空或过大");
        // 洛雪音源多为混淆脚本，"lx"/"inited" 常被写成 \x6c\x78 等转义，不能只认明文子串。
        // 以 @name 元数据头 + 对 lx 宿主 API 的引用（明文或混淆形态）作为有效性判断。
        boolean looksLikeLx = script.contains("@name")
                && (script.contains("EVENT_NAMES") || script.contains("inited")
                || script.contains("\\x6c\\x78") || script.contains("globalThis"));
        if (!looksLikeLx) throw new IOException("这不是有效的洛雪音源脚本");
        // 重复导入同一脚本：不新增条目，启用并设为激活后返回已有源，避免列表越导越长。
        String hash = sha256(script);
        for (MusicSource existing : getSources()) {
            if (!hash.isEmpty() && hash.equals(existing.scriptHash)) {
                existing.enabled = true;
                List<MusicSource> sources = getSources();
                for (MusicSource item : sources) if (item.id.equals(existing.id)) item.enabled = true;
                save(sources);
                Prefers.put(KEY_ACTIVE, existing.id);
                LxHost.reset();
                return existing;
            }
        }
        MusicSource source = parseMetadata(script);
        source.enabled = true;
        source.scriptHash = hash;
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
        if (target == null) return;
        boolean wasActive = target.id.equals(Prefers.getString(KEY_ACTIVE, ""));
        List<MusicSource> sources = getSources();
        sources.removeIf(source -> source.id.equals(target.id));
        File file = file(target);
        if (file.exists()) file.delete();
        save(sources);
        MusicSource active = getActive();
        Prefers.put(KEY_ACTIVE, active == null ? "" : active.id);
        // 删的不是激活源时已加载上下文不受影响，不必 reset 逼下一首重载脚本。
        if (wasActive) LxHost.reset();
    }

    private static String sha256(String text) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (byte value : digest) builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return builder.toString();
        } catch (Exception e) {
            return "";
        }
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
