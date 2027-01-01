package local.anyapk;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;

final class AppMeta implements AutoCloseable {
    final String label;
    final String packageName;
    final long versionCode;
    final String versionName;
    final int minSdk;
    final long size;
    final String signer;
    final String format;
    final int apkCount;
    final byte[] icon;
    final FileChannel payload;

    AppMeta(String label, String packageName, long versionCode, String versionName,
            int minSdk, File file, String signer, String format, int apkCount, byte[] icon) throws IOException {
        this.label = label;
        this.packageName = packageName;
        this.versionCode = versionCode;
        this.versionName = versionName;
        this.minSdk = minSdk;
        this.size = file.length();
        this.signer = signer;
        this.format = format;
        this.apkCount = apkCount;
        this.icon = icon;
        this.payload = new FileInputStream(file).getChannel();
    }

    boolean isXapk() {
        return format.equals("XAPK") || apkCount > 1;
    }

    @Override public void close() {
        try { payload.close(); } catch (IOException ignored) {}
    }
}
