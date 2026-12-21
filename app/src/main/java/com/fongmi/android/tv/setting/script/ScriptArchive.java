package com.fongmi.android.tv.setting.script;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 压缩包导入：从 zip 里挑脚本/接口文件（.py/.js/.html/.htm/.json）解到临时目录，
 * 由 PySourceSetting 逐个登记。防 zip-slip（条目路径逃逸）、条目数与总大小上限，
 * 跳过目录、隐藏文件与 __MACOSX。解压出的文件用完由调用方清理临时目录。
 */
public final class ScriptArchive {

    private static final int MAX_ENTRIES = 200;
    private static final long MAX_TOTAL_BYTES = 50L * 1024 * 1024;
    private static final long MAX_ENTRY_BYTES = 10L * 1024 * 1024;

    private ScriptArchive() {
    }

    public static boolean isArchive(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    public static boolean isScriptEntry(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".py") || lower.endsWith(".js")
                || lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".json");
    }

    /** 解压 zip 文件中的脚本条目到 destDir（保留相对子目录），返回解出的文件列表。 */
    public static List<File> extract(File zip, File destDir) throws Exception {
        try (InputStream input = new BufferedInputStream(new FileInputStream(zip))) {
            return extract(input, destDir);
        }
    }

    /** 解压 zip 字节中的脚本条目到 destDir（保留相对子目录），返回解出的文件列表。 */
    public static List<File> extract(byte[] data, File destDir) throws Exception {
        try (InputStream input = new ByteArrayInputStream(data)) {
            return extract(input, destDir);
        }
    }

    private static List<File> extract(InputStream input, File destDir) throws Exception {
        if (!destDir.exists() && !destDir.mkdirs()) throw new IllegalStateException("无法创建解压目录");
        String root = destDir.getCanonicalPath();
        List<File> files = new ArrayList<>();
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (entry.isDirectory() || name.startsWith("__MACOSX/") || name.contains("/.")) continue;
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (base.startsWith(".") || !isScriptEntry(base)) continue;
                if (files.size() >= MAX_ENTRIES) throw new IllegalStateException("压缩包内脚本过多，已取消导入");
                File target = new File(destDir, name).getCanonicalFile();
                if (!target.getCanonicalPath().startsWith(root + File.separator)) continue;
                File parent = target.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IllegalStateException("无法创建解压目录");
                long written = 0;
                try (FileOutputStream output = new FileOutputStream(target)) {
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        written += read;
                        total += read;
                        if (written > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES) {
                            output.close();
                            target.delete();
                            throw new IllegalStateException("压缩包内文件过大，已取消导入");
                        }
                        output.write(buffer, 0, read);
                    }
                }
                if (written > 0) files.add(target);
                else target.delete();
            }
        }
        return files;
    }
}
