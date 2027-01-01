package local.anyapk;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONObject;

final class AppMeta {
    final String label;
    final String packageName;
    final long versionCode;
    final String versionName;
    final int minSdk;
    final long size;
    final String signer;
    final String format;
    final int apkCount;

    AppMeta(String label, String packageName, long versionCode, String versionName,
            int minSdk, long size, String signer, String format, int apkCount) {
        this.label = label;
        this.packageName = packageName;
        this.versionCode = versionCode;
        this.versionName = versionName;
        this.minSdk = minSdk;
        this.size = size;
        this.signer = signer;
        this.format = format;
        this.apkCount = apkCount;
    }

    boolean isXapk() {
        return format.equals("XAPK") || apkCount > 1;
    }

    static AppMeta load(File dir) {
        File file = new File(dir, "selected.json");
        if (!file.isFile()) return null;
        try {
            JSONObject json = new JSONObject(
                    new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            String packageName = json.optString("packageName", "").trim();
            if (packageName.isEmpty()) return null;
            String label = json.optString("label", packageName);
            return new AppMeta(
                    label.isEmpty() ? packageName : label,
                    packageName,
                    json.optLong("versionCode"),
                    json.optString("versionName", ""),
                    json.optInt("minSdk"),
                    json.optLong("size"),
                    json.optString("signer", ""),
                    json.optString("format", "APK"),
                    json.optInt("apkCount", 1));
        } catch (Exception e) {
            return null;
        }
    }

    void save(File dir) throws IOException {
        File temp = new File(dir, "selected.json.tmp");
        write(temp);
        Files.move(temp.toPath(), new File(dir, "selected.json").toPath(),
                StandardCopyOption.REPLACE_EXISTING);
    }

    void write(File file) throws IOException {
        try {
            JSONObject json = new JSONObject();
            json.put("label", label);
            json.put("packageName", packageName);
            json.put("versionCode", versionCode);
            json.put("versionName", versionName);
            json.put("minSdk", minSdk);
            json.put("size", size);
            json.put("signer", signer);
            json.put("format", format);
            json.put("apkCount", apkCount);
            Files.write(file.toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
        } catch (org.json.JSONException e) {
            throw new IOException("无法写入 APK 信息", e);
        }
    }
}
