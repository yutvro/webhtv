package com.fongmi.android.tv.api.loader;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.chaquo.Loader;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.crawler.SpiderNull;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class PyLoader {

    private final ConcurrentHashMap<String, Spider> spiders;
    private final ConcurrentHashMap<String, String> errors;
    private volatile Loader loader;
    private volatile String recent;

    public PyLoader() {
        spiders = new ConcurrentHashMap<>();
        errors = new ConcurrentHashMap<>();
        // Loader 懒创建：Chaquopy 运行时缺失/下载失败时只让 PY 站报错，
        // 不能在 BaseLoader 单例构造时就把整个 App 的蜘蛛加载拖崩。
    }

    public void clear() {
        spiders.values().forEach(Spider::destroy);
        spiders.clear();
        errors.clear();
        recent = null;
    }

    public void setRecent(String recent) {
        this.recent = recent;
    }

    /** 最近一次加载失败的具体原因（给 UI 显示，不要只给空白/笼统提示）。 */
    public String getLastError(String key) {
        String error = errors.get(key);
        return error == null ? "" : error;
    }

    private Loader loader() {
        Loader local = loader;
        if (local == null) {
            synchronized (this) {
                local = loader;
                if (local == null) loader = local = new Loader();
            }
        }
        return local;
    }

    public Spider getSpider(String key, String api, String ext) {
        Spider cached = spiders.get(key);
        if (cached != null) return cached;
        try {
            if (TextUtils.isEmpty(api)) throw new IllegalArgumentException("PY api 为空");
            // 本地型 api 是副本绝对路径；文件不在（被删/权限）时直接报路径，别让 Python 抛看不懂的错
            String source = api;
            if (!api.startsWith("http://") && !api.startsWith("https://")) {
                File file = new File(api);
                if (!file.isFile()) throw new IllegalStateException("PY 文件不存在：" + api);
                if (file.length() == 0) throw new IllegalStateException("PY 文件为空：" + api);
                // Chaquopy Loader.spider 对非 http 的 api 按内联代码处理（写进 hash 命名的 .py 再执行），
                // 直接传本地路径会把路径字符串当代码，首行就 SyntaxError。读出明文内容再传，
                // 新旧两版 loader 都按内联源码执行；BOM 必须去掉，str 带 BOM 编译同样报首行语法错。
                source = readSource(file);
            }
            Spider spider = loader().spider(source);
            if (spider == null) throw new IllegalStateException("Chaquopy 未返回蜘蛛：" + api);
            spider.siteKey = key;
            spider.init(App.get(), normalizeExt(ext));
            spiders.put(key, spider);
            errors.remove(key);
            return spider;
        } catch (Throwable e) {
            // 失败不缓存，下次进入重试（网络恢复/脚本修复后可直接进）；原因留给 UI 显示
            e.printStackTrace();
            String detail = detail(e);
            errors.put(key, detail);
            SpiderDebug.log("py-loader", "load failed key=%s api=%s error=%s", key, api, detail);
            return new SpiderNull();
        }
    }

    /** 异常摘要：类名 + 消息，Python 堆栈只留最后几行（真正的报错行在尾部）。 */
    public static String detail(Throwable e) {
        if (e == null) return "";
        String message = e.getMessage();
        if (TextUtils.isEmpty(message)) message = e.toString();
        String[] lines = message.trim().split("\n");
        StringBuilder builder = new StringBuilder(e.getClass().getSimpleName());
        int start = Math.max(0, lines.length - 3);
        for (int i = start; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.isEmpty()) builder.append(": ").append(line);
        }
        String text = builder.toString();
        return text.length() > 300 ? text.substring(0, 300) : text;
    }

    /** 读本地脚本明文：优先 UTF-8，失败退 GBK（老脚本常见）；去掉 BOM 与首行 shebang 外不做任何改写。 */
    private String readSource(File file) throws Exception {
        byte[] bytes = Files.readAllBytes(file.toPath());
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            text = new String(bytes, Charset.forName("GBK"));
        }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        if (text.trim().isEmpty()) throw new IllegalStateException("PY 文件为空：" + file.getAbsolutePath());
        return text;
    }

    private String normalizeExt(String ext) {
        String value = TextUtils.isEmpty(ext) ? "" : ext.trim();
        // 很多 PY 蜘蛛把 ext 当选项对象调 .get()：空串/[]/null 都会让 init 崩，
        // 统一成 {}。ext 是链接或 JSON 对象时原样传，蜘蛛自己处理。
        if (value.isEmpty() || "[]".equals(value) || "null".equalsIgnoreCase(value)) return "{}";
        return ext;
    }

    public Object[] proxy(Map<String, String> params) throws Exception {
        if (recent == null) return null;
        Spider spider = spiders.get(recent);
        return spider != null ? spider.proxy(params) : null;
    }
}
