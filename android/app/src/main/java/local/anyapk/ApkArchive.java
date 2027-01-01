package local.anyapk;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ApkArchive {
    private ApkArchive() {}

    static AppMeta prepare(Context context, Uri uri) throws IOException {
        try (SessionFiles files = new SessionFiles(context);
                AssetFileDescriptor source = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (source == null) throw new IOException("无法读取文件");
            File payload = openSource(source, files);
            File parts = new File(files.dir, "splits");
            JSONObject manifest = null;
            List<String> paths;
            long total;
            try (ZipFile zip = openZip(payload, files)) {
                if (zip.getEntry("AndroidManifest.xml") != null) {
                    return inspect(context, payload, files).describe(payload, "APK");
                }
                ZipEntry toc = zip.getEntry("toc.pb");
                ZipEntry json = zip.getEntry("manifest.json");
                if (toc != null) {
                    paths = BundleToc.select(readIndex(zip, toc), context.getResources());
                } else {
                    if (json != null) manifest = new JSONObject(new String(readIndex(zip, json), StandardCharsets.UTF_8));
                    paths = apkPaths(zip, manifest);
                }
                if (paths.isEmpty()) throw new IOException("请选择 APK、XAPK 或 APKS 文件");
                Files.createDirectory(parts.toPath());
                total = extract(zip, paths, parts, files);
            }
            if (manifest == null) files.release(payload);
            ApkInfo apk = inspect(context, parts, files);
            if (apk.apkCount != paths.size()) throw new IOException("分包数量不匹配");
            if (manifest != null) {
                if (!apk.info.packageName.equals(manifest.optString("package_name", apk.info.packageName))) {
                    throw new IOException("XAPK 清单与应用包名不匹配");
                }
                return apk.describe(payload, "XAPK");
            }
            if (apk.apkCount == 1) {
                return apk.describe(new File(apk.info.applicationInfo.sourceDir), "APKS");
            }
            File output = new File(files.dir, "output.xapk");
            writeXapk(output, apk, files, total + apk.icon.length + 65536);
            return apk.describe(output, "APKS");
        } catch (ZipException e) {
            throw new IOException("安装包损坏或格式不受支持", e);
        } catch (JSONException e) {
            throw new IOException("XAPK 清单无效", e);
        }
    }

    private static ZipFile openZip(File file, SessionFiles files) throws IOException {
        try {
            return new ZipFile(file);
        } catch (ZipException e) {
            throw e;
        } catch (IOException | SecurityException e) {
            if (!files.makeRegular(file)) throw e;
            return new ZipFile(file);
        }
    }

    private static ApkInfo inspect(Context context, File file, SessionFiles files) throws IOException {
        try {
            return new ApkInfo(context, file);
        } catch (IOException | SecurityException e) {
            if (!files.makeRegular(file)) throw e;
            return new ApkInfo(context, file);
        }
    }

    private static File openSource(AssetFileDescriptor source, SessionFiles files) throws IOException {
        ParcelFileDescriptor fd = source.getParcelFileDescriptor();
        long size = source.getLength();
        File original = new File(files.dir, "original.apk");
        if (source.getStartOffset() == 0 && size > 0 && size == fd.getStatSize()
                && SessionFiles.link(original, fd)) return original;

        try (InputStream in = source.createInputStream()) {
            byte[] buffer = new byte[64 * 1024];
            File prefix = new File(files.dir, "prefix.apk");
            int limit = 1024 * 1024;
            try (OutputStream out = size <= 0 ? files.memory(prefix, limit) : null) {
                if (out != null) {
                    while (limit > 0) {
                        int count = in.read(buffer, 0, Math.min(limit, buffer.length));
                        if (count < 0) return prefix;
                        out.write(buffer, 0, count);
                        limit -= count;
                    }
                }
            }
            File copy = new File(files.dir, "input.apk");
            try (OutputStream out = files.output(copy, size)) {
                if (limit == 0) {
                    Files.copy(prefix.toPath(), out);
                    files.release(prefix);
                }
                long written = 0;
                int count;
                while ((count = in.read(buffer)) != -1) {
                    written += count;
                    if (size > 0 && written > size) throw new IOException("安装包大小异常");
                    out.write(buffer, 0, count);
                }
            }
            return copy;
        }
    }

    private static byte[] readIndex(ZipFile zip, ZipEntry entry) throws IOException {
        if (entry.getSize() < 0 || entry.getSize() > 8 * 1024 * 1024) throw new IOException("安装包索引过大");
        byte[] bytes = new byte[(int) entry.getSize()];
        try (DataInputStream in = new DataInputStream(zip.getInputStream(entry))) {
            in.readFully(bytes);
        }
        return bytes;
    }

    static boolean hasPackageExtension(String path) {
        String name = path.toLowerCase(Locale.ROOT);
        return isApk(name) || name.endsWith(".xapk") || name.endsWith(".apks");
    }

    private static boolean isApk(String name) {
        return name.endsWith(".apk") || name.endsWith(".apk.1");
    }

    private static List<String> apkPaths(ZipFile zip, JSONObject manifest) throws IOException, JSONException {
        List<String> paths = new ArrayList<>();
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            String path = entries.nextElement().getName();
            if (!safePath(path)) throw new IOException("安装包内包含无效路径");
            String name = path.toLowerCase(Locale.ROOT);
            if (isApk(name)) paths.add(path);
            if (manifest == null && name.endsWith(".obb")) {
                throw new IOException("含 OBB 的安装包缺少 XAPK 清单");
            }
        }
        if (manifest != null) {
            for (String key : new String[]{"split_apks", "expansions"}) {
                JSONArray items = manifest.optJSONArray(key);
                if (items == null) continue;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    String file = item.getString("file");
                    if (zip.getEntry(file) == null || !safePath(item.optString("install_path", file))) {
                        throw new IOException("XAPK 清单中的文件缺失或路径无效");
                    }
                }
            }
        }
        return paths;
    }

    private static boolean safePath(String path) {
        return !path.startsWith("/") && !path.contains("\\") && !("/" + path + "/").contains("/../");
    }

    private static long extract(ZipFile zip, List<String> paths, File dir, SessionFiles files) throws IOException {
        long available = Math.min(dir.getUsableSpace(), 4L << 30);
        long total = 0;
        Set<String> seen = new HashSet<>();
        byte[] buffer = new byte[64 * 1024];
        for (String path : paths) {
            ZipEntry entry = zip.getEntry(path);
            if (entry == null || entry.getSize() <= 0 || !isApk(path.toLowerCase(Locale.ROOT))
                    || !seen.add(path)) throw new IOException("分包缺失或重复");
            long remaining = entry.getSize();
            if (remaining > available) throw new IOException("分包过大或存储空间不足");
            available -= remaining;
            total += remaining;
            File part = new File(dir, seen.size() + ".apk");
            try (InputStream in = zip.getInputStream(entry);
                    OutputStream out = files.output(part, remaining)) {
                int count;
                while ((count = in.read(buffer)) != -1) {
                    remaining -= count;
                    if (remaining < 0) throw new IOException("分包大小异常");
                    out.write(buffer, 0, count);
                }
                if (remaining != 0) throw new IOException("分包不完整");
            }
        }
        return total;
    }

    private static void writeXapk(File payload, ApkInfo apk, SessionFiles files, long size) throws IOException, JSONException {
        ApplicationInfo app = apk.info.applicationInfo;
        JSONObject manifest = new JSONObject();
        manifest.put("xapk_version", 2);
        manifest.put("package_name", apk.info.packageName);
        manifest.put("name", apk.name);
        manifest.put("version_code", String.valueOf(apk.versionCode));
        manifest.put("version_name", apk.versionName);
        manifest.put("min_sdk_version", String.valueOf(app.minSdkVersion));
        manifest.put("target_sdk_version", String.valueOf(app.targetSdkVersion));
        manifest.put("icon", "icon.png");
        manifest.put("split_configs", new JSONArray(apk.info.splitNames));
        JSONArray splits = new JSONArray();
        long total = 0;
        try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(files.output(payload, size)))) {
            out.setLevel(0);
            for (int i = 0; i < apk.apkCount; i++) {
                String id = i == 0 ? "base" : apk.info.splitNames[i - 1];
                String file = (i == 0 ? apk.info.packageName : id) + ".apk";
                if (!safePath(file)) throw new IOException("分包名称无效");
                splits.put(new JSONObject().put("id", id).put("file", file));
                out.putNextEntry(new ZipEntry(file));
                File part = new File(i == 0 ? app.sourceDir : app.splitSourceDirs[i - 1]);
                total += Files.copy(part.toPath(), out);
                files.release(part);
            }
            manifest.put("split_apks", splits);
            manifest.put("total_size", total);
            out.putNextEntry(new ZipEntry("icon.png"));
            out.write(apk.icon);
            out.putNextEntry(new ZipEntry("manifest.json"));
            out.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
        }
    }
}
