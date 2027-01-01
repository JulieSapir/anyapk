package local.anyapk;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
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

    static AppMeta prepare(Context context, File payload, File icon) throws IOException {
        File parts = null;
        try {
            JSONObject manifest = null;
            List<String> paths;
            try (ZipFile zip = new ZipFile(payload)) {
                if (zip.getEntry("AndroidManifest.xml") != null) {
                    return new ApkInfo(context, payload, icon).describe(payload, "APK");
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
                parts = Files.createTempDirectory(payload.getParentFile().toPath(), "splits-").toFile();
                extract(zip, paths, parts);
            }
            ApkInfo apk = new ApkInfo(context, parts, icon);
            if (apk.apkCount != paths.size()) throw new IOException("分包数量不匹配");
            if (manifest != null) {
                if (!apk.info.packageName.equals(manifest.optString("package_name", apk.info.packageName))) {
                    throw new IOException("XAPK 清单与应用包名不匹配");
                }
                return apk.describe(payload, "XAPK");
            }
            if (apk.apkCount == 1) {
                Files.move(new File(apk.info.applicationInfo.sourceDir).toPath(), payload.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            } else {
                writeXapk(payload, apk, icon);
            }
            return apk.describe(payload, "APKS");
        } catch (ZipException e) {
            throw new IOException("安装包损坏或格式不受支持", e);
        } catch (JSONException e) {
            throw new IOException("XAPK 清单无效", e);
        } finally {
            if (parts != null) {
                File[] files = parts.listFiles();
                if (files != null) for (File file : files) file.delete();
                parts.delete();
            }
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

    private static List<String> apkPaths(ZipFile zip, JSONObject manifest) throws IOException, JSONException {
        List<String> paths = new ArrayList<>();
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            String path = entries.nextElement().getName();
            if (!safePath(path)) throw new IOException("安装包内包含无效路径");
            if (path.toLowerCase(Locale.ROOT).endsWith(".apk")) paths.add(path);
            if (manifest == null && path.toLowerCase(Locale.ROOT).endsWith(".obb")) {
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

    private static void extract(ZipFile zip, List<String> paths, File dir) throws IOException {
        long available = Math.min(dir.getUsableSpace(), 4L << 30);
        Set<String> seen = new HashSet<>();
        byte[] buffer = new byte[64 * 1024];
        for (String path : paths) {
            ZipEntry entry = zip.getEntry(path);
            if (entry == null || entry.getSize() <= 0 || !path.toLowerCase(Locale.ROOT).endsWith(".apk")
                    || !seen.add(path)) throw new IOException("分包缺失或重复");
            long remaining = entry.getSize();
            if (remaining > available) throw new IOException("分包过大或存储空间不足");
            available -= remaining;
            try (InputStream in = zip.getInputStream(entry);
                    OutputStream out = new FileOutputStream(new File(dir, seen.size() + ".apk"))) {
                int count;
                while ((count = in.read(buffer)) != -1) {
                    remaining -= count;
                    if (remaining < 0) throw new IOException("分包大小异常");
                    out.write(buffer, 0, count);
                }
                if (remaining != 0) throw new IOException("分包不完整");
            }
        }
    }

    private static void writeXapk(File payload, ApkInfo apk, File icon) throws IOException, JSONException {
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
        try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(payload)))) {
            out.setLevel(0);
            for (int i = 0; i < apk.apkCount; i++) {
                String id = i == 0 ? "base" : apk.info.splitNames[i - 1];
                String file = (i == 0 ? apk.info.packageName : id) + ".apk";
                if (!safePath(file)) throw new IOException("分包名称无效");
                splits.put(new JSONObject().put("id", id).put("file", file));
                out.putNextEntry(new ZipEntry(file));
                total += Files.copy(new File(i == 0 ? app.sourceDir : app.splitSourceDirs[i - 1]).toPath(), out);
            }
            manifest.put("split_apks", splits);
            manifest.put("total_size", total);
            out.putNextEntry(new ZipEntry("icon.png"));
            Files.copy(icon.toPath(), out);
            out.putNextEntry(new ZipEntry("manifest.json"));
            out.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
        }
    }
}
