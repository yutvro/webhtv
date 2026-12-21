package com.fongmi.android.tv.setting.script;

import com.github.catvod.net.OkHttp;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Proxy;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 脚本/接口文件下载（本地化用）。proxy=true 走应用当前代理规则（OkHttp 全局
 * selector），proxy=false 直连（NO_PROXY），与 +URL 表单的代理开关对应。
 * 只做有上限的整文件下载，脚本与接口文件体积都不大。
 */
public final class ScriptDownloader {

    private ScriptDownloader() {
    }

    public static byte[] download(String url, boolean proxy, long maxBytes) throws Exception {
        OkHttpClient client = proxy ? OkHttp.client() : OkHttp.client().newBuilder().proxy(Proxy.NO_PROXY).build();
        Request request = new Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IllegalStateException("下载失败，HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IllegalStateException("下载失败，响应为空");
            long length = body.contentLength();
            if (length > maxBytes) throw new IllegalStateException("文件过大，已取消下载");
            try (InputStream input = body.byteStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[16 * 1024];
                long total = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    total += read;
                    if (total > maxBytes) throw new IllegalStateException("文件过大，已取消下载");
                    output.write(buffer, 0, read);
                }
                if (total == 0) throw new IllegalStateException("下载失败，文件为空");
                return output.toByteArray();
            }
        }
    }
}
