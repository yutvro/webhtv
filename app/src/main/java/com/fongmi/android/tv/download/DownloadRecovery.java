package com.fongmi.android.tv.download;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.utils.Task;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 重装恢复：Room 记录随卸载丢失，但下载文件在 {@code Path.tv()/Download}（外部存储）还在。
 * 下载入队/完成时把记录写一份 meta（HLS 在 {@code <id>/meta.json}，MP4 等单文件在
 * {@code <id>.meta.json} 旁车文件）；打开下载页时扫描目录，对无记录的目录/文件补建记录：
 * 有完整 local.m3u8（引用分片齐全）/完整单文件标已完成，有 .part/分片不全标暂停可继续。
 * 旧目录无 meta 时用占位标题，仍可离线播放/删除。已有记录不重复建，顺带补写缺失的 meta。
 */
public final class DownloadRecovery {

    private static final AtomicBoolean SCANNING = new AtomicBoolean(false);
    private static final String[] MEDIA_EXTS = {".mp4", ".mkv", ".mov", ".avi", ".ts", ".flv", ".webm", ".m4v", ".mpg", ".mpeg", ".wmv", ".rmvb"};

    private DownloadRecovery() {
    }

    // ------------------------- meta 写入 -------------------------

    /** 把当前 Room 记录写成 meta 文件（后台线程调用；记录不存在则不写）。 */
    public static void writeMeta(String downloadId) {
        if (TextUtils.isEmpty(downloadId)) return;
        try {
            Download item = Download.find(downloadId);
            if (item == null) return;
            File root = FileDownloadEngine.downloadRoot();
            File dir = new File(root, downloadId);
            File meta;
            if (dir.isDirectory() || DownloadEligibility.isHls(item.getResolvedUrl(), item.getMimeType())) {
                if (!dir.exists() && !dir.mkdirs()) return;
                meta = new File(dir, "meta.json");
            } else {
                if (!root.exists() && !root.mkdirs()) return;
                meta = new File(root, downloadId + ".meta.json");
            }
            File tmp = new File(meta.getParentFile(), meta.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(App.gson().toJson(item).getBytes(StandardCharsets.UTF_8));
            }
            if (meta.exists()) meta.delete();
            tmp.renameTo(meta);
        } catch (Exception ignored) {
            // meta 写失败不影响下载本身，重装时退回占位标题恢复。
        }
    }

    /** 异步写 meta（入队/完成时调用，不阻塞调用方）。 */
    public static void writeMetaAsync(String downloadId) {
        Task.execute(() -> writeMeta(downloadId));
    }

    // ------------------------- 扫描恢复 -------------------------

    /** 后台扫描 Download 目录补建缺失记录，完成后在主线程回调 onDone（可为 null）。 */
    public static void scanAndRestore(Runnable onDone) {
        if (!SCANNING.compareAndSet(false, true)) return;
        Task.execute(() -> {
            try {
                scan();
            } catch (Exception ignored) {
            } finally {
                SCANNING.set(false);
                if (onDone != null) App.post(onDone);
            }
        });
    }

    private static void scan() {
        File root = FileDownloadEngine.downloadRoot();
        File[] children = root.listFiles();
        if (children == null) return;
        Set<String> known = new HashSet<>();
        for (Download item : Download.getAll()) known.add(item.getId());
        Set<String> handled = new HashSet<>();
        for (File child : children) {
            try {
                if (child.isDirectory()) {
                    String id = child.getName();
                    if (!handled.add(id)) continue;
                    if (known.contains(id)) {
                        if (!new File(child, "meta.json").exists()) writeMeta(id);
                        continue;
                    }
                    restoreHlsDir(id, child);
                } else if (child.isFile()) {
                    restoreFile(root, child, known, handled);
                }
            } catch (Exception ignored) {
                // 单个条目恢复失败不挡其他条目。
            }
        }
    }

    /** HLS 目录：local.m3u8 引用分片齐全标完成，否则（有分片/.part）标暂停。空目录跳过。 */
    private static void restoreHlsDir(String id, File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        boolean hasPart = false;
        boolean hasMedia = false;
        for (File file : files) {
            String name = file.getName().toLowerCase(Locale.US);
            if (name.endsWith(".part")) hasPart = true;
            else if (!name.equals("meta.json") && !name.endsWith(".tmp") && file.length() > 0) hasMedia = true;
        }
        if (!hasMedia && !hasPart) return;
        File local = new File(dir, "local.m3u8");
        int[] segments = local.exists() ? countSegments(dir, local, 0) : new int[]{0, 0};
        boolean complete = local.exists() && !hasPart && segments[0] > 0 && segments[1] >= segments[0];
        Download item = readMeta(new File(dir, "meta.json"), id);
        item.setLocalPath(local.getAbsolutePath());
        item.setDownloadedBytes(dirSize(dir));
        if (complete) {
            item.setStatus(Download.DONE);
            item.setTotalBytes(item.getDownloadedBytes());
            item.setPercent(100);
        } else {
            item.setStatus(Download.PAUSED);
            if (segments[0] > 0) item.setPercent(Math.min(99, segments[1] * 100 / segments[0]));
            else if (item.getPercent() >= 100) item.setPercent(-1);
        }
        item.setFailureReason(null);
        insertIfAbsent(item, dir.lastModified());
    }

    /** 单文件：<id>.<ext> 完整标完成，<id>.<ext>.part 标暂停；meta 旁车单独存在且带地址也标暂停可续。 */
    private static void restoreFile(File root, File file, Set<String> known, Set<String> handled) {
        String name = file.getName();
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".tmp")) return;
        boolean part = lower.endsWith(".part");
        String base = part ? name.substring(0, name.length() - ".part".length()) : name;
        String ext = mediaExt(base);
        if (ext == null && !lower.endsWith(".meta.json")) return;
        String id = ext != null ? base.substring(0, base.length() - ext.length()) : name.substring(0, name.length() - ".meta.json".length());
        if (TextUtils.isEmpty(id) || !handled.add(id)) return;
        if (known.contains(id)) {
            if (!new File(root, id + ".meta.json").exists() && !new File(root, id).isDirectory()) writeMeta(id);
            return;
        }
        Download item = readMeta(new File(root, id + ".meta.json"), id);
        if (ext == null) {
            // 只有 meta、媒体文件不在：带直链的标暂停，点继续可重新下载；无地址的跳过。
            if (TextUtils.isEmpty(item.getResolvedUrl())) return;
            item.setStatus(Download.PAUSED);
            item.setDownloadedBytes(0);
            if (item.getPercent() >= 100) item.setPercent(-1);
            insertIfAbsent(item, file.lastModified());
            return;
        }
        File target = new File(root, base);
        item.setLocalPath(target.getAbsolutePath());
        long bytes = file.length();
        item.setDownloadedBytes(bytes);
        boolean complete = !part && (item.getStatus() == Download.DONE
                || (item.getTotalBytes() > 0 && bytes >= item.getTotalBytes())
                || TextUtils.isEmpty(item.getResolvedUrl()));
        // 无 meta 的旧单文件无法区分下完/下了一半（渐进式直写目标文件），按已完成恢复至少能播；
        // 有 meta 且未完成标记的标暂停，点继续按 Range 续传。
        if (complete) {
            item.setStatus(Download.DONE);
            item.setTotalBytes(bytes);
            item.setPercent(100);
        } else {
            item.setStatus(Download.PAUSED);
            if (item.getTotalBytes() > 0) item.setPercent((int) Math.min(99, bytes * 100 / item.getTotalBytes()));
            else if (item.getPercent() >= 100) item.setPercent(-1);
        }
        item.setFailureReason(null);
        insertIfAbsent(item, file.lastModified());
    }

    /** 读 meta 还原记录；无 meta/解析失败时建占位记录（标题用 id 前缀）。 */
    private static Download readMeta(File meta, String id) {
        if (meta.exists()) {
            try {
                String text = new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8);
                Download item = App.gson().fromJson(text, Download.class);
                if (item != null) {
                    item.setId(id);
                    if (TextUtils.isEmpty(item.getVodName())) item.setVodName("已恢复的下载");
                    if (TextUtils.isEmpty(item.getEpisodeName())) item.setEpisodeName(shortId(id));
                    return item;
                }
            } catch (Exception ignored) {
            }
        }
        Download item = new Download();
        item.setId(id);
        item.setHistoryKey("");
        item.setVodName("已恢复的下载");
        item.setEpisodeName(shortId(id));
        item.setEpisodeUrl("");
        item.setResolvedUrl("");
        item.setHeadersJson("");
        item.setMimeType("");
        item.setFlagName(null);
        return item;
    }

    private static void insertIfAbsent(Download item, long fallbackTime) {
        if (Download.find(item.getId()) != null) return;
        if (item.getCreateTime() <= 0) item.setCreateTime(fallbackTime > 0 ? fallbackTime : System.currentTimeMillis());
        item.save();
    }

    /** 数 local.m3u8 引用的资源总数与已存在数（主清单递归一层 video/audio 清单）。返回 {总数, 已有}。 */
    private static int[] countSegments(File dir, File playlist, int depth) {
        int total = 0;
        int present = 0;
        try {
            String text = new String(Files.readAllBytes(playlist.toPath()), StandardCharsets.UTF_8);
            for (String raw : text.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("http://") || line.startsWith("https://")) continue;
                String name = line;
                int query = name.indexOf('?');
                if (query >= 0) name = name.substring(0, query);
                File ref = new File(dir, name);
                if (name.toLowerCase(Locale.US).endsWith(".m3u8") && depth < 2) {
                    if (ref.exists()) {
                        int[] sub = countSegments(dir, ref, depth + 1);
                        total += sub[0];
                        present += sub[1];
                    } else {
                        total += 1;
                    }
                } else {
                    total += 1;
                    if (ref.exists() && ref.length() > 0) present += 1;
                }
            }
        } catch (Exception ignored) {
        }
        return new int[]{total, present};
    }

    private static String mediaExt(String name) {
        String lower = name.toLowerCase(Locale.US);
        for (String ext : MEDIA_EXTS) if (lower.endsWith(ext)) return ext;
        return null;
    }

    private static String shortId(String id) {
        return id.length() > 8 ? id.substring(0, 8) : id;
    }

    private static long dirSize(File dir) {
        long size = 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        for (File file : files) size += file.isDirectory() ? dirSize(file) : file.length();
        return size;
    }
}
