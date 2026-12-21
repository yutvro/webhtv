package com.fongmi.android.tv.ui.activity;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.TextUtils;

import androidx.fragment.app.FragmentActivity;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.miniapp.MiniRule;
import com.fongmi.android.tv.miniapp.MiniStore;
import com.fongmi.android.tv.setting.AdultFilter;
import com.fongmi.android.tv.setting.PySourceSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.PermissionUtil;
import com.fongmi.android.tv.utils.Task;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 文件管理器「打开方式」导入（手机版）：.py 进脚本源、.json 进小程序规则、
 * .js 进脚本管理默认本地目录。入口 intent-filter 在 mobile AndroidManifest
 * 的 HomeActivity 上（扩展名 pathPattern + 专用 mime 两路匹配，content/file）。
 * 导入走与手动导入完全相同的存储路径，成人过滤不做旁路：
 * 成人 PY 站点照常被 AdultFilter 拦截、成人小程序规则照常整卡隐藏，
 * 提示里只说被隐藏，不报标题。
 */
public final class FileImport {

    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024;

    private FileImport() {
    }

    public static final class Result {
        /** 导入后切到的底栏位置：0 点播（脚本源/脚本管理），6 小程序。 */
        public int navPosition;
        public boolean openScriptManage;
        public boolean pyImported;
    }

    private static final class Item {
        final Uri uri;
        final String name;
        final String type; // py / json / js

        Item(Uri uri, String name, String type) {
            this.uri = uri;
            this.name = name;
            this.type = type;
        }
    }

    /** 是否是可导入的 .py/.json/.js 文件 intent（VIEW 数据或 SEND 附件）。 */
    public static boolean isImportIntent(Context context, Intent intent) {
        return !collect(context, intent).isEmpty();
    }

    public static void handle(FragmentActivity activity, Intent intent, Consumer<Result> callback) {
        List<Item> items = collect(activity, intent);
        if (items.isEmpty()) {
            if (callback != null) callback.accept(new Result());
            return;
        }
        boolean needFileAccess = false;
        for (Item item : items) if (!"json".equals(item.type)) needFileAccess = true;
        // .py/.js 要写外部存储（TV/PySource、Download/影视/默认本地目录），先要文件权限；
        // .json 只读 content uri 写 Prefers，不需要。权限被拒时 json 照常导入。
        if (needFileAccess) PermissionUtil.requestFile(activity, granted -> start(activity, items, granted, callback));
        else start(activity, items, true, callback);
    }

    private static void start(FragmentActivity activity, List<Item> items, boolean fileAccess, Consumer<Result> callback) {
        Context appContext = activity.getApplicationContext();
        Task.execute(() -> {
            Result result = new Result();
            List<String> messages = new ArrayList<>();
            boolean destinationSet = false;
            for (Item item : items) {
                try {
                    String message = switch (item.type) {
                        case "py" -> importPy(appContext, item, fileAccess, result);
                        case "json" -> importJson(appContext, item);
                        default -> importJs(appContext, item, fileAccess);
                    };
                    messages.add(message);
                    if (!destinationSet) {
                        destinationSet = true;
                        result.navPosition = "json".equals(item.type) ? 6 : 0;
                        result.openScriptManage = "js".equals(item.type);
                    }
                    if ("py".equals(item.type)) result.pyImported = true;
                } catch (Throwable e) {
                    String reason = TextUtils.isEmpty(e.getMessage()) ? e.toString() : e.getMessage();
                    messages.add(appContext.getString(R.string.file_import_failed, item.name, reason));
                }
            }
            App.post(() -> {
                Notify.show(TextUtils.join("\n", messages));
                if (callback != null) callback.accept(result);
            });
        });
    }

    private static String importPy(Context context, Item item, boolean fileAccess, Result result) throws Exception {
        if (!fileAccess) throw new IllegalStateException(context.getString(R.string.setting_py_source_permission_required));
        byte[] bytes = readBytes(context, item.uri);
        File dir = new File(context.getCacheDir(), "file_import");
        if (!dir.exists()) dir.mkdirs();
        File temp = new File(dir, sanitize(item.name, ".py"));
        try {
            writeBytes(temp, bytes);
            PySourceSetting.Item saved = PySourceSetting.importFile(temp, null, null);
            boolean hidden = AdultFilter.isEnabled() && AdultFilter.isAdultSite(saved.site());
            // 成人站点被屏蔽时不切到脚本源，避免首页直接落在被拦的站上；
            // 正常站点切到脚本源，导入完就能在脚本源里看到。
            if (!hidden) PySourceSetting.setSourceActive(true);
            return context.getString(hidden ? R.string.file_import_py_hidden : R.string.file_import_py_done, saved.getName());
        } finally {
            temp.delete();
        }
    }

    private static String importJson(Context context, Item item) throws Exception {
        String text = decodeText(readBytes(context, item.uri));
        int count = MiniStore.importRules(MiniStore.parse(text, MiniRule.SOURCE_LOCAL, ""));
        int hidden = MiniStore.all().size() - MiniStore.visible().size();
        return context.getString(hidden > 0 ? R.string.file_import_json_hidden : R.string.file_import_json_done, count);
    }

    private static String importJs(Context context, Item item, boolean fileAccess) throws Exception {
        if (!fileAccess) throw new IllegalStateException(context.getString(R.string.setting_py_source_permission_required));
        byte[] bytes = readBytes(context, item.uri);
        File dir = PySourceSetting.defaultDir();
        String name = sanitize(item.name, ".js");
        File target = new File(dir, name);
        if (target.isFile() && Arrays.equals(readFileBytes(target), bytes)) {
            return context.getString(R.string.file_import_js_exists, name);
        }
        // 同名不同内容不覆盖原脚本，另存为「名称 (1).js」一起列在脚本管理里。
        int index = 1;
        while (target.exists()) {
            String base = name.substring(0, name.length() - 3);
            target = new File(dir, base + " (" + index++ + ").js");
        }
        writeBytes(target, bytes);
        return context.getString(R.string.file_import_js_done, target.getName());
    }

    private static List<Item> collect(Context context, Intent intent) {
        List<Item> items = new ArrayList<>();
        if (intent == null) return items;
        String action = intent.getAction();
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_VIEW.equals(action)) {
            if (intent.getData() != null) uris.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            addStreamUris(intent, uris);
            ClipData clip = intent.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri uri = clip.getItemAt(i).getUri();
                    if (uri != null && !uris.contains(uri)) uris.add(uri);
                }
            }
        } else {
            return items;
        }
        for (Uri uri : uris) {
            String scheme = uri.getScheme();
            if (!ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(scheme)
                    && !ContentResolver.SCHEME_FILE.equalsIgnoreCase(scheme)) continue;
            String name = displayName(context, uri);
            String type = typeOf(name, intent.getType(), context.getContentResolver().getType(uri));
            if (type == null) continue;
            if (TextUtils.isEmpty(name)) name = "import." + type;
            items.add(new Item(uri, name, type));
        }
        return items;
    }

    @SuppressWarnings({"deprecation", "unchecked"})
    private static void addStreamUris(Intent intent, List<Uri> uris) {
        try {
            Object stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream instanceof Uri uri && !uris.contains(uri)) uris.add(uri);
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) for (Uri uri : list) if (uri != null && !uris.contains(uri)) uris.add(uri);
        } catch (Throwable ignored) {
        }
    }

    private static String typeOf(String name, String... mimeTypes) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".py")) return "py";
        if (lower.endsWith(".json")) return "json";
        if (lower.endsWith(".js")) return "js";
        for (String mime : mimeTypes) {
            if (TextUtils.isEmpty(mime)) continue;
            String value = mime.toLowerCase(Locale.ROOT).split(";")[0].trim();
            switch (value) {
                case "application/json", "text/json" -> {
                    return "json";
                }
                case "application/javascript", "text/javascript", "application/x-javascript" -> {
                    return "js";
                }
                case "text/x-python", "application/x-python", "application/x-python-code", "text/x-script.python" -> {
                    return "py";
                }
                default -> {
                }
            }
        }
        return null;
    }

    private static String displayName(Context context, Uri uri) {
        if (ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(uri.getScheme())) {
            try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    String name = cursor.getString(0);
                    if (!TextUtils.isEmpty(name)) return name;
                }
            } catch (Throwable ignored) {
            }
        }
        String segment = uri.getLastPathSegment();
        if (TextUtils.isEmpty(segment)) return "";
        int slash = segment.lastIndexOf('/');
        return slash >= 0 ? segment.substring(slash + 1) : segment;
    }

    private static byte[] readBytes(Context context, Uri uri) throws Exception {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IllegalStateException(context.getString(R.string.file_import_read_failed));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
                if (output.size() > MAX_FILE_SIZE) throw new IllegalStateException(context.getString(R.string.file_import_too_large));
            }
            if (output.size() == 0) throw new IllegalStateException(context.getString(R.string.file_import_read_failed));
            return output.toByteArray();
        }
    }

    private static byte[] readFileBytes(File file) {
        try (InputStream input = new java.io.FileInputStream(file)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private static void writeBytes(File target, byte[] bytes) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(bytes);
        }
    }

    private static String decodeText(byte[] bytes) {
        int offset = bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, offset, bytes.length - offset, Charset.forName("GBK"));
        }
    }

    private static String sanitize(String name, String extension) {
        String value = name == null ? "" : name.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        if (value.isEmpty()) value = "import" + extension;
        if (!value.toLowerCase(Locale.ROOT).endsWith(extension)) value = value + extension;
        return value;
    }
}
