package com.fongmi.android.tv.utils;

import static android.widget.ImageView.ScaleType.CENTER_CROP;
import static android.widget.ImageView.ScaleType.FIT_CENTER;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.model.LazyHeaders;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.impl.CustomTarget;
import com.github.catvod.utils.Json;
import com.google.common.net.HttpHeaders;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import jahirfiquitiva.libs.textdrawable.TextDrawable;

public class ImgUtil {

    private static final Set<String> failed = Collections.synchronizedSet(new HashSet<>());

    /**
     * 首页 logo 随源变：优先加载当前配置的 logo 字段（相对路径按配置地址拼绝对，
     * 如 "./files/file_04.gif"），GIF 用 Glide 默认 Drawable 加载可动；
     * 无 logo 或重试后仍失败回退应用图标。手机 VodFragment 与电视 HomeActivity
     * 都在配置加载完成（ConfigEvent.VOD）时调用本方法刷新。
     *
     * 显示一律圆形裁切：裁切在 View 层用 outline 完成（见 applyCircleClip），
     * 不走 Glide 的 circleCrop 变换——变换会让 GIF 只剩首帧变静态，
     * outline 裁切只裁绘制区域，GIF 动画保留。CENTER_CROP 让图片填满圆。
     */
    public static void logo(ImageView view) {
        logo(view, 0);
    }

    private static void logo(ImageView view, int attempt) {
        try {
            applyCircleClip(view);
            view.setScaleType(CENTER_CROP);
            String url = resolveLogoUrl();
            if (TextUtils.isEmpty(url)) {
                Glide.with(view).load(R.mipmap.ic_launcher_img).circleCrop().into(view);
                return;
            }
            // 不加 circleCrop/centerCrop 等 Glide 变换：变换会让 GIF 只剩首帧，logo 需可动；
            // 圆形由 outline 裁切，填充由 ImageView 的 CENTER_CROP 完成。
            // 加载失败先重试 2 次（跳过缓存，防源站刚恢复/相对路径刚拼好时被旧失败结果粘住），
            // 仍失败才回退应用图标；重试前核对当前源 logo 没变，防切源后旧重试盖掉新 logo。
            RequestBuilder<Drawable> builder = Glide.with(view).load(getUrl(url))
                    .placeholder(R.mipmap.ic_launcher_img)
                    .error(R.mipmap.ic_launcher_img)
                    .listener(new RequestListener<Drawable>() {
                        @Override
                        public boolean onLoadFailed(@Nullable GlideException e, Object model, @NonNull Target<Drawable> target, boolean isFirstResource) {
                            view.post(() -> {
                                try {
                                    if (attempt < 2 && url.equals(resolveLogoUrl())) {
                                        view.postDelayed(() -> {
                                            if (url.equals(resolveLogoUrl())) logo(view, attempt + 1);
                                        }, attempt == 0 ? 1500 : 3000);
                                    } else {
                                        view.setScaleType(CENTER_CROP);
                                        Glide.with(view).load(R.mipmap.ic_launcher_img).circleCrop().into(view);
                                    }
                                } catch (Throwable ignored) {
                                }
                            });
                            return true;
                        }

                        @Override
                        public boolean onResourceReady(Drawable resource, Object model, Target<Drawable> target, DataSource dataSource, boolean isFirstResource) {
                            return false;
                        }
                    });
            if (attempt > 0) builder = builder.skipMemoryCache(true).diskCacheStrategy(DiskCacheStrategy.NONE);
            builder.into(view);
        } catch (Throwable e) {
            e.printStackTrace();
            try {
                view.setImageResource(R.mipmap.ic_launcher_img);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 给 logo 的 ImageView 装圆形 outline 并开启裁切：以宽高较小边为直径居中取圆，
     * 源 logo（GIF/静态图）、占位图、回退狗猫图标都显示为圆形，GIF 动画不受影响。
     * 手机 36dp、电视 48dp 均为正方形，圆即内切圆。minSdk 24，outline API 可用。
     */
    private static void applyCircleClip(ImageView view) {
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                int size = Math.min(v.getWidth(), v.getHeight());
                if (size <= 0) {
                    outline.setEmpty();
                    return;
                }
                int left = (v.getWidth() - size) / 2;
                int top = (v.getHeight() - size) / 2;
                outline.setOval(left, top, left + size, top + size);
            }
        });
        view.setClipToOutline(true);
        view.invalidateOutline();
    }

    private static String resolveLogoUrl() {
        try {
            com.fongmi.android.tv.bean.Config config = VodConfig.get().getConfig();
            if (config == null) return "";
            String logo = config.getLogo() == null ? "" : config.getLogo().trim();
            if (logo.isEmpty()) return "";
            // 已是绝对地址（http/https/data/file/assets/proxy 等带 scheme）直接用，
            // getUrl 会处理 assets/file/proxy 转换与 @Headers 等后缀。
            if (logo.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")) return logo;
            String base = config.getUrl() == null ? "" : config.getUrl().trim();
            if (base.isEmpty()) return "";
            if (logo.startsWith("//")) {
                String scheme = UrlUtil.scheme(base);
                return (scheme.isEmpty() ? "https" : scheme) + ":" + logo;
            }
            // "./files/x.gif"、"../x.gif"、"/x.gif"、"files/x.gif" 均按配置地址解析。
            return UrlUtil.resolve(base, logo);
        } catch (Throwable e) {
            e.printStackTrace();
            return "";
        }
    }

    public static void load(String url, CustomTarget<Bitmap> target) {
        try {
            Glide.with(App.get()).asBitmap().load(getUrl(url)).override(ResUtil.dp2px(96), ResUtil.dp2px(96)).error(R.drawable.artwork).into(target);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static void load(Context context, String url, CustomTarget<Drawable> target) {
        try {
            Glide.with(context).load(getUrl(url)).override(ResUtil.getScreenWidth(), ResUtil.getScreenHeight()).error(R.drawable.artwork).into(target);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static void load(Context context, String url, int width, int height, CustomTarget<Drawable> target) {
        try {
            Glide.with(context).load(getUrl(url)).override(width, height).error(R.drawable.artwork).into(target);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static void preload(Context context, String url) {
        if (TextUtils.isEmpty(url)) return;
        try {
            Glide.with(context).load(getUrl(url)).override(ResUtil.getScreenWidth(), ResUtil.getScreenHeight()).preload();
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static void load(String text, String url, ImageView view) {
        load(text, url, view, true);
    }

    public static void load(String text, String url, ImageView view, boolean vod) {
        load(text, url, view, vod, 0, 0);
    }

    public static void load(String text, String url, ImageView view, int width, int height) {
        load(text, url, view, true, width, height);
    }

    public static void load(String text, String url, ImageView view, boolean vod, int width, int height) {
        view.setScaleType(vod ? CENTER_CROP : FIT_CENTER);
        if (!vod) view.setVisibility(TextUtils.isEmpty(url) ? View.GONE : View.VISIBLE);
        if (TextUtils.isEmpty(url) || failed.contains(url)) view.setImageDrawable(getTextDrawable(text, vod));
        else try {
            RequestBuilder<Drawable> builder = Glide.with(view).load(getUrl(url)).listener(getListener(text, url, view, vod));
            if (width > 0 && height > 0) builder.override(width, height);
            if (vod) builder.centerCrop().into(view);
            else builder.fitCenter().into(view);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static Object getUrl(String url) {
        String param = null;
        url = UrlUtil.convert(url);
        if (url.startsWith("data:")) return url;
        LazyHeaders.Builder builder = new LazyHeaders.Builder();
        if (url.contains("@Headers=")) addHeader(builder, param = url.split("@Headers=")[1].split("@")[0]);
        if (url.contains("@Cookie=")) builder.addHeader(HttpHeaders.COOKIE, param = url.split("@Cookie=")[1].split("@")[0]);
        if (url.contains("@Referer=")) builder.addHeader(HttpHeaders.REFERER, param = url.split("@Referer=")[1].split("@")[0]);
        if (url.contains("@User-Agent=")) builder.addHeader(HttpHeaders.USER_AGENT, param = url.split("@User-Agent=")[1].split("@")[0]);
        url = param == null ? url : url.split("@")[0];
        return TextUtils.isEmpty(url) ? null : new GlideUrl(url, builder.build());
    }

    private static void addHeader(LazyHeaders.Builder builder, String header) {
        Map<String, String> map = Json.toMap(Json.parse(header));
        for (Map.Entry<String, String> entry : map.entrySet()) builder.addHeader(UrlUtil.fixHeader(entry.getKey()), entry.getValue());
    }

    private static Drawable getTextDrawable(String text, boolean vod) {
        TextDrawable.Builder builder = new TextDrawable.Builder();
        text = TextUtils.isEmpty(text) ? "！" : text.substring(0, 1);
        if (vod) builder.buildRect(text, ColorGenerator.get400(text));
        return builder.buildRoundRect(text, ColorGenerator.get400(text), ResUtil.dp2px(4));
    }

    private static RequestListener<Drawable> getListener(String text, String url, ImageView view, boolean vod) {
        return new RequestListener<>() {
            @Override
            public boolean onLoadFailed(@Nullable GlideException e, Object model, @NonNull Target<Drawable> target, boolean isFirstResource) {
                view.setImageDrawable(getTextDrawable(text, vod));
                failed.add(url);
                return true;
            }

            @Override
            public boolean onResourceReady(Drawable resource, Object model, Target<Drawable> target, DataSource dataSource, boolean isFirstResource) {
                return false;
            }
        };
    }
}
