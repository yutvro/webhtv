package com.fongmi.android.tv.setting;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 最近一次崩溃的落盘记录。无论调试日志开关开没开，崩溃页都会把堆栈写到这里，
 * 重启后在「设置 - 崩溃日志」里还能看，不用再截图拼日志。
 * 只保留最近一次，封顶 256KB，避免无限占空间。
 */
public final class CrashLog {

    private static final int MAX_BYTES = 256 * 1024;

    private CrashLog() {
    }

    private static File file(Context context) {
        return new File(context.getFilesDir(), "crash/last-crash.txt");
    }

    public static void save(Context context, String details) {
        if (context == null || details == null || details.isEmpty()) return;
        try {
            File file = file(context);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            String head = "崩溃时间: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date()) + "\n\n";
            byte[] bytes = (head + details).getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(bytes, 0, Math.min(bytes.length, MAX_BYTES));
                out.flush();
            }
        } catch (Throwable ignored) {
            // 落盘失败不能再引发二次崩溃，崩溃页本身照常显示。
        }
    }

    public static String read(Context context) {
        try {
            File file = file(context);
            if (!file.isFile() || file.length() == 0) return "";
            byte[] bytes = new byte[(int) Math.min(file.length(), MAX_BYTES)];
            try (FileInputStream in = new FileInputStream(file)) {
                int offset = 0;
                while (offset < bytes.length) {
                    int read = in.read(bytes, offset, bytes.length - offset);
                    if (read < 0) break;
                    offset += read;
                }
                return new String(bytes, 0, offset, StandardCharsets.UTF_8);
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static boolean exists(Context context) {
        try {
            File file = file(context);
            return file.isFile() && file.length() > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 设置行右侧摘要：有记录显示崩溃时间，没有显示「无」。 */
    public static String summary(Context context) {
        String text = read(context);
        if (text.isEmpty()) return "无";
        int end = text.indexOf('\n');
        String first = (end > 0 ? text.substring(0, end) : text).trim();
        return first.startsWith("崩溃时间:") ? first.substring("崩溃时间:".length()).trim() : "有记录";
    }

    public static void clear(Context context) {
        try {
            File file = file(context);
            if (file.exists()) file.delete();
        } catch (Throwable ignored) {
        }
    }
}
