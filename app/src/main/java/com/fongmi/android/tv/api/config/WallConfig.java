package com.fongmi.android.tv.api.config;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.text.TextUtils;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.event.ConfigEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.utils.Download;
import com.fongmi.android.tv.utils.FileUtil;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Path;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.util.concurrent.atomic.AtomicInteger;

public class WallConfig extends BaseConfig {

    private static final String TAG = WallConfig.class.getSimpleName();

    // 壁纸加载代次：手动切内置壁纸时推进，迟到的异步下载结果不得覆盖新选择。
    private final AtomicInteger loadGeneration = new AtomicInteger(0);
    private volatile int activeGeneration;

    public static WallConfig get() {
        return Loader.INSTANCE;
    }

    public static String getUrl() {
        return get().getConfig().getUrl();
    }

    public static String getDesc() {
        return get().getConfig().getDesc();
    }

    public static void load(Config config, Callback callback) {
        // 显式选用某个壁纸地址（设置/远程/管理页）：先把选择切到自定义壁纸，
        // 否则 load() 完成时的守卫会以为用户已切走内置壁纸而丢弃结果。
        Setting.putWall(0);
        get().config(config).load(callback);
    }

    /** 手动切内置壁纸前调用：取消在途的壁纸下载，旧结果不许覆盖新选择。 */
    public void cancelPendingWallLoad() {
        loadGeneration.incrementAndGet();
        cancelPendingLoad();
    }

    @Override
    public void load(Callback callback) {
        activeGeneration = loadGeneration.incrementAndGet();
        super.load(callback);
    }

    public WallConfig init() {
        return config(Config.wall());
    }

    public WallConfig config(Config config) {
        this.config = config;
        if (config.isEmpty()) return this;
        this.sync = config.getUrl().equals(VodConfig.get().getWall());
        return this;
    }

    public void load() {
        if (sync) return;
        load(new Callback());
    }

    @Override
    protected String getTag() {
        return TAG;
    }

    @Override
    protected Config defaultConfig() {
        return Config.wall();
    }

    @Override
    protected void postEvent() {
        super.postEvent();
        ConfigEvent.wall();
    }

    @Override
    protected void load(Config config) throws Throwable {
        int generation = activeGeneration;
        // 没有壁纸地址时保持当前壁纸（多为内置静态图），不报配置错误。
        if (config == null || TextUtils.isEmpty(config.getUrl())) return;
        File file = FileUtil.getWall(0);
        checkUrl(config.getUrl(), file);
        int type = wallType(file);
        // 快照只是静态兜底/主题取色，抽帧失败绝不能让整个壁纸切换失败：
        // 否则 Glide 的 GlideException 会被 BaseConfig 包装成“配置取得失败”弹出。
        boolean snapshot = setSnapshot(file, type);
        // 期间已被更新的切换取消：不落盘旧选择，交给 BaseConfig 静默丢弃。
        // 三重守卫：中断标志、加载代次、当前选择是否已切到内置壁纸——
        // 任一命中都说明这次下载的结果已经过期，绝不能把选择打回旧壁纸。
        if (Thread.currentThread().isInterrupted() || generation != loadGeneration.get() || Setting.getWall() != 0) {
            SpiderDebug.log("wall", "stale wall load dropped generation=%s current=%s wall=%s", generation, loadGeneration.get(), Setting.getWall());
            throw new InterruptedException();
        }
        if (!snapshot && type == 0) {
            // 快照生成失败不等于壁纸不能用：保留用户选的自定义壁纸，
            // CustomWallView 会直接解码原图显示，实在解不开才垫内置图。
            // 以前这里直接 putWall(梦幻紫霞)，快照一失败选择就被打回默认。
            SpiderDebug.log("wall", "snapshot failed, keep custom wall url=%s", config.getUrl());
        }
        // 视频/GIF 即使抽帧失败也照常启用，由 CustomWallView 播放，
        // 播放再失败时它会回退到静态图（见 onPlayerError）。
        Setting.putWall(0);
        Setting.putWallType(type);
    }

    @Override
    protected boolean isLoaded() {
        return false;
    }

    private void checkUrl(String url, File file) throws Throwable {
        if (url.startsWith("file")) Path.copy(Path.local(url), file);
        else Download.create(UrlUtil.convert(url), file).tag(TAG).get();
        if (!Path.exists(file)) throw new FileNotFoundException();
    }

    private int wallType(File file) {
        if (isGif(file)) return 1;
        if (isVideo(file)) return 2;
        return 0;
    }

    /**
     * 生成静态快照（wallpaper_cache）。全程 best-effort：除任务被取消外，
     * 任何失败都只返回 false 并清掉旧缓存，绝不向上抛。
     */
    private boolean setSnapshot(File file, int type) throws Throwable {
        Bitmap bitmap = null;
        try {
            bitmap = Glide.with(App.get()).asBitmap().frame(0).load(file).override(ResUtil.getScreenWidth(), ResUtil.getScreenHeight()).skipMemoryCache(true).diskCacheStrategy(DiskCacheStrategy.NONE).submit().get();
        } catch (Throwable e) {
            // 被更新的壁纸切换取消时必须照常中断，不能拿旧结果覆盖新选择。
            if (e instanceof InterruptedException || isCanceled(e)) throw e;
            // 典型：视频壁纸 Glide 走 MediaMetadataRetriever.setDataSourceCallback
            // 抽帧失败（GlideException: setDataSourceCallback failed），而按路径
            // setDataSource 是能打开的（wallType 分类时已验证），下面直抽兜底。
            SpiderDebug.log("wall", "glide snapshot failed type=%s error=%s", type, e.toString());
        }
        if (bitmap == null) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            bitmap = decodeSnapshot(file, type);
        }
        if (bitmap == null) {
            // 清掉上一张壁纸的缓存，避免静态兜底显示成旧壁纸；
            // CustomWallView 在无缓存时显示内置静态图（梦幻紫霞）。
            Path.clear(FileUtil.getWallCache());
            return false;
        }
        try {
            return writeSnapshot(bitmap);
        } finally {
            bitmap.recycle();
        }
    }

    private Bitmap decodeSnapshot(File file, int type) {
        try {
            if (type == 2) return videoFrame(file);
            return imageBitmap(file);
        } catch (Throwable e) {
            SpiderDebug.log("wall", "fallback snapshot failed type=%s error=%s", type, e.toString());
            return null;
        }
    }

    private Bitmap videoFrame(File file) {
        // minSdk=24：MediaMetadataRetriever.close() 是 API 29+，低版本用 release()。
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            Bitmap frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST);
            return scaleToScreen(frame);
        } catch (Exception e) {
            SpiderDebug.log("wall", "video frame failed error=%s", e.toString());
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    private Bitmap imageBitmap(File file) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight);
        return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
    }

    private int sampleSize(int width, int height) {
        int reqWidth = Math.max(1, ResUtil.getScreenWidth());
        int reqHeight = Math.max(1, ResUtil.getScreenHeight());
        int sample = 1;
        while (width / sample > reqWidth || height / sample > reqHeight) sample *= 2;
        return sample;
    }

    private Bitmap scaleToScreen(Bitmap bitmap) {
        if (bitmap == null) return null;
        int reqWidth = Math.max(1, ResUtil.getScreenWidth());
        int reqHeight = Math.max(1, ResUtil.getScreenHeight());
        if (bitmap.getWidth() <= reqWidth && bitmap.getHeight() <= reqHeight) return bitmap;
        float scale = Math.min((float) reqWidth / bitmap.getWidth(), (float) reqHeight / bitmap.getHeight());
        Bitmap scaled = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * scale)), Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
        if (scaled != bitmap) bitmap.recycle();
        return scaled;
    }

    private boolean writeSnapshot(Bitmap bitmap) {
        File cache = FileUtil.getWallCache();
        File temp = new File(cache.getAbsolutePath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(temp)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 100, fos)) throw new java.io.IOException("compress failed");
        } catch (Throwable e) {
            SpiderDebug.log("wall", "snapshot write failed error=%s", e.toString());
            Path.clear(temp);
            Path.clear(cache);
            return false;
        }
        // 先写临时文件再替换，写一半失败不会留下损坏的缓存图。
        Path.move(temp, cache);
        return Path.exists(cache);
    }

    private boolean isVideo(File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            return "yes".equalsIgnoreCase(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO));
        } catch (Exception e) {
            return false;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    private boolean isGif(File file) {
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            return "image/gif".equals(options.outMimeType);
        } catch (Exception e) {
            return false;
        }
    }

    private static class Loader {
        static volatile WallConfig INSTANCE = new WallConfig();
    }
}
