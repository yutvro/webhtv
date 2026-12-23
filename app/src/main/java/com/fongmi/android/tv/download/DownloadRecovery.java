package com.fongmi.android.tv.download;

import android.content.ContentResolver;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.provider.MediaStore;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Download;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.utils.Task;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    /** 正在删除的 downloadId 墓碑（引用计数，连删两次不提前摘）：文件异步删完前，恢复扫描/meta 补写都不能把记录复活。 */
    private static final Map<String, Integer> DELETING = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile long lastNoMediaMs;
    private static final String[] MEDIA_EXTS = {".mp4", ".mkv", ".mov", ".avi", ".ts", ".flv", ".webm", ".m4v", ".mpg", ".mpeg", ".wmv", ".rmvb"};

    private DownloadRecovery() {
    }

    // ------------------------- 删除墓碑 / 不进相册 -------------------------

    /** 删除开始时打墓碑（DownloadCenter.remove 在删 Room 行之前调用，每次删除记一次）。 */
    public static void markDeleting(String downloadId) {
        if (!TextUtils.isEmpty(downloadId)) DELETING.merge(downloadId, 1, Integer::sum);
    }

    public static boolean isDeleting(String downloadId) {
        return downloadId != null && DELETING.containsKey(downloadId);
    }

    /** 文件真删完后摘墓碑（FileDownloadEngine.cancelAndDelete 收尾调用，与 markDeleting 一一对应）。 */
    public static void unmarkDeleting(String downloadId) {
        if (downloadId == null) return;
        DELETING.computeIfPresent(downloadId, (id, count) -> count <= 1 ? null : count - 1);
    }

    /**
     * 下载目录加 .nomedia，系统相册/媒体扫描不再收录下载的视频与分片。
     * 已有文件光加 .nomedia 不会清掉旧索引，另由 {@link #purgeMediaIndexUnderRoot()} 清。
     */
    public static void ensureNoMedia(File root) {
        try {
            if (root == null) return;
            if (!root.exists()) root.mkdirs();
            File noMedia = new File(root, ".nomedia");
            if (!noMedia.exists()) noMedia.createNewFile();
        } catch (Exception ignored) {
        }
    }

    /** 启动/打开下载页时异步补 .nomedia 并清已有相册索引（30 秒内只跑一次，防反复扫）。 */
    public static void ensureNoMediaAsync() {
        long now = System.currentTimeMillis();
        if (now - lastNoMediaMs < 30_000) return;
        lastNoMediaMs = now;
        Task.execute(() -> {
            ensureNoMedia(FileDownloadEngine.downloadRoot());
            purgeMediaIndexUnderRoot();
        });
    }

    /**
     * 清掉 MediaStore 里下载目录下的旧索引（已有下载文件不进系统相册）。
     *
     * <p>绝不能用 ContentResolver.delete 删 MediaStore 行：Android 上删媒体行会
     * 连带删掉底层文件，旧逻辑按 {@code DATA LIKE root/%} 批量删，等于把全部
     * 已下载视频文件物理删除（记录还在、离线播不了）。这里只查询被索引的路径，
     * 再触发 MediaScanner 重扫：下载目录已有 .nomedia，重扫只移除索引行、
     * 不动文件本身。</p>
     */
    public static void purgeMediaIndexUnderRoot() {
        try {
            String rootPath = FileDownloadEngine.downloadRoot().getAbsolutePath();
            String pattern = rootPath.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%";
            ContentResolver resolver = App.get().getContentResolver();
            Set<String> indexed = new HashSet<>();
            for (Uri uri : mediaUris()) {
                try (android.database.Cursor cursor = resolver.query(uri,
                        new String[]{MediaStore.MediaColumns.DATA},
                        MediaStore.MediaColumns.DATA + " LIKE ? ESCAPE '\\'",
                        new String[]{pattern}, null)) {
                    if (cursor == null) continue;
                    while (cursor.moveToNext() && indexed.size() < 5000) {
                        String path = cursor.getString(0);
                        if (!TextUtils.isEmpty(path)) indexed.add(path);
                    }
                } catch (Exception ignored) {
                    // 无权限/系统限制时靠 .nomedia 挡后续收录，旧索引等系统重扫自然失效。
                }
            }
            scanPaths(new ArrayList<>(indexed));
        } catch (Exception ignored) {
        }
    }

    /** 删除单个下载后清它在相册里的索引：文件已删，只触发重扫让残留条目消失，不删 MediaStore 行。 */
    public static void purgeMediaIndex(Collection<String> paths) {
        if (paths == null || paths.isEmpty()) return;
        List<String> list = new ArrayList<>();
        for (String path : paths) if (!TextUtils.isEmpty(path)) list.add(path);
        scanPaths(list);
    }

    /** 分批触发媒体重扫（.nomedia 目录内文件重扫后索引行被移除，文件保留）。 */
    private static void scanPaths(List<String> paths) {
        if (paths == null || paths.isEmpty()) return;
        try {
            for (int i = 0; i < paths.size(); i += 500) {
                List<String> chunk = paths.subList(i, Math.min(paths.size(), i + 500));
                MediaScannerConnection.scanFile(App.get(), chunk.toArray(new String[0]), null, null);
            }
        } catch (Exception ignored) {
        }
    }

    private static List<Uri> mediaUris() {
        List<Uri> uris = new ArrayList<>();
        uris.add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
        try {
            uris.add(MediaStore.Files.getContentUri("external"));
        } catch (Exception ignored) {
        }
        return uris;
    }

    // ------------------------- meta 写入 -------------------------

    /** 把当前 Room 记录写成 meta 文件（后台线程调用；记录不存在则不写）。 */
    public static void writeMeta(String downloadId) {
        if (!FileDownloadEngine.isSafeDownloadId(downloadId) || isDeleting(downloadId)) return;
        try {
            Download item = Download.find(downloadId);
            if (item == null) return;
            File root = FileDownloadEngine.downloadRoot();
            ensureNoMedia(root);
            File dir = new File(root, downloadId);
            File meta;
            if (dir.isDirectory() || DownloadEligibility.isHls(item.getResolvedUrl(), item.getMimeType())) {
                if (!dir.exists() && !dir.mkdirs()) return;
                meta = new File(dir, "meta.json");
            } else {
                if (!root.exists() && !root.mkdirs()) return;
                meta = new File(root, downloadId + ".meta.json");
            }
            // 写之前再核一遍：期间被删就不要把 meta 建出来（扫描会靠它复活记录）。
            if (isDeleting(downloadId) || Download.find(downloadId) == null) return;
            File tmp = new File(meta.getParentFile(), meta.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(App.gson().toJson(item).getBytes(StandardCharsets.UTF_8));
            }
            if (meta.exists()) meta.delete();
            tmp.renameTo(meta);
            // 写完瞬间被删且删除线程已先删过文件：把刚写的 meta 清掉，不留复活种子。
            if (isDeleting(downloadId) || Download.find(downloadId) == null) meta.delete();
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
        // 打开下载页时补 .nomedia 并清已有相册索引（含旧版本已收录的下载视频）。
        ensureNoMedia(root);
        purgeMediaIndexUnderRoot();
        File[] children = root.listFiles();
        if (children == null) return;
        // 扫描顺序不能影响恢复结果：单文件先处理媒体、再处理 .part、最后 meta。
        // 旧逻辑 meta 先被扫到时会先建一条 PAUSED 记录并占用 handled，随后完整
        // 媒体文件被跳过，更新/重装后明明文件还在却显示需要继续/重新下载。
        Arrays.sort(children, Comparator
                .comparingInt(DownloadRecovery::scanPriority)
                .thenComparing(File::getName));
        Map<String, Download> knownItems = new HashMap<>();
        for (Download item : Download.getAll()) knownItems.put(item.getId(), item);
        Set<String> known = knownItems.keySet();
        Set<String> handled = new HashSet<>();
        for (File child : children) {
            try {
                if (child.isDirectory()) {
                    String id = child.getName();
                    // 正在删除的目录残留不能复活成记录。
                    if (isDeleting(id)) continue;
                    if (!handled.add(id)) continue;
                    if (known.contains(id)) {
                        backfillCover(knownItems.get(id));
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
        // 单文件记录不在目录分支里，同样补封面。
        for (Download item : knownItems.values()) backfillCover(item);
        // 先自愈已被误标的记录：文件实际还在（更新后权限/存储恢复、旧版 meta
        // 先扫建了暂停记录等）就恢复已完成，不让用户重新下载一份已有文件。
        for (Download item : knownItems.values()) reconcileKnown(item, root);
        // 已完成但本地文件已不在（曾被误删/存储变化）：标失败让用户能点继续重新下载，
        // 不再假装已下载、点开却播不了。DASH 无 localPath 不在此列；正在删除的不碰。
        // 但更新后文件访问权限未恢复/存储未就绪时，目录会暂时看不到文件；这种
        // 一次扫描的“找不到”绝不能永久把已完成降级成失败，等权限恢复后自愈也来不及。
        boolean meaningfulChildren = false;
        for (File child : children) if (!".nomedia".equals(child.getName())) meaningfulChildren = true;
        if (!Setting.hasFileAccess() || !root.isDirectory() || !root.canRead() || !meaningfulChildren) return;
        for (Download item : knownItems.values()) {
            if (!item.isDone() || TextUtils.isEmpty(item.getLocalPath())) continue;
            if (isDeleting(item.getId()) || FileDownloadEngine.isActive(item.getId())) continue;
            if (DownloadCenter.localFile(item) != null) continue;
            item.setStatus(Download.FAILED);
            item.setFailureReason("本地文件已丢失，可重新下载");
            if (item.getPercent() >= 100) item.setPercent(-1);
            item.save();
        }
    }

    /** 旧记录没存封面：按 historyKey 从 History 补 vodPic 并落库/meta，补不到保持占位。 */
    private static void backfillCover(Download item) {
        if (item == null || !TextUtils.isEmpty(item.getVodPic()) || TextUtils.isEmpty(item.getHistoryKey())) return;
        if (isDeleting(item.getId())) return;
        try {
            History history = History.find(item.getHistoryKey());
            if (history == null || TextUtils.isEmpty(history.getVodPic())) return;
            item.setVodPic(history.getVodPic());
            item.save();
            writeMeta(item.getId());
        } catch (Exception ignored) {
        }
    }

    private static int scanPriority(File file) {
        if (file.isDirectory()) return 0;
        String lower = file.getName().toLowerCase(Locale.US);
        if (lower.endsWith(".meta.json")) return 3;
        if (lower.endsWith(".part")) return 2;
        return mediaExt(file.getName()) != null ? 1 : 4;
    }

    /**
     * 已有记录与磁盘文件对账：DONE 记录只刷新失效的 localPath；曾被标
     * “本地文件已丢失”的 FAILED、或 meta/百分比证明已下完却被建为 PAUSED
     * 的记录，文件完整存在时恢复 DONE。未下完的暂停/失败不碰。
     */
    private static void reconcileKnown(Download item, File root) {
        if (item == null || isDeleting(item.getId()) || FileDownloadEngine.isActive(item.getId())) return;
        File local = DownloadCenter.localFile(item);
        if (local == null) return;
        boolean lostMarked = item.isFailed() && "本地文件已丢失，可重新下载".equals(item.getFailureReason());
        boolean completePaused = item.isPaused() && (item.getPercent() >= 100 || metaStatusDone(root, item.getId()));
        if (!item.isDone() && !lostMarked && !completePaused) return;
        if (!item.isDone() && !isCompleteLocal(item, local)) return;
        long bytes = "local.m3u8".equals(local.getName()) && local.getParentFile() != null
                ? dirSize(local.getParentFile()) : local.length();
        boolean changed = !item.isDone()
                || !local.getAbsolutePath().equals(item.getLocalPath())
                || item.getPercent() != 100
                || !TextUtils.isEmpty(item.getFailureReason());
        item.setStatus(Download.DONE);
        item.setLocalPath(local.getAbsolutePath());
        item.setPercent(100);
        item.setFailureReason(null);
        if (bytes > 0) {
            item.setDownloadedBytes(bytes);
            item.setTotalBytes(bytes);
        }
        if (changed) {
            item.save();
            writeMeta(item.getId());
        }
    }

    private static boolean isCompleteLocal(Download item, File local) {
        if ("local.m3u8".equals(local.getName())) {
            File dir = local.getParentFile();
            if (dir == null) return false;
            File[] files = dir.listFiles();
            if (files != null) for (File file : files) {
                if (file.getName().toLowerCase(Locale.US).endsWith(".part")) return false;
            }
            int[] segments = countSegments(dir, local, 0);
            return segments[0] > 0 && segments[1] >= segments[0];
        }
        return local.length() > 0 && (item.getTotalBytes() <= 0 || local.length() >= item.getTotalBytes());
    }

    private static boolean metaStatusDone(File root, String id) {
        File[] metas = {new File(new File(root, id), "meta.json"), new File(root, id + ".meta.json")};
        for (File meta : metas) {
            if (!meta.isFile()) continue;
            try {
                String text = new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8);
                Download saved = App.gson().fromJson(text, Download.class);
                if (saved != null && saved.isDone()) return true;
            } catch (Exception ignored) {
            }
        }
        return false;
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
        if (TextUtils.isEmpty(id) || isDeleting(id) || !handled.add(id)) return;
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
                    if (TextUtils.isEmpty(item.getVodPic()) && !TextUtils.isEmpty(item.getHistoryKey())) {
                        History history = History.find(item.getHistoryKey());
                        if (history != null && !TextUtils.isEmpty(history.getVodPic())) item.setVodPic(history.getVodPic());
                    }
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
        // 扫描途中用户删了这一集：墓碑在就不复活（删除竞态的主防线）。
        if (isDeleting(item.getId())) return;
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
