package local.anyapk;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;

final class ApkInfo {
    private ApkInfo() {}

    static AppMeta describe(Context context, File apk, File iconOut) throws Exception {
        PackageManager pm = context.getPackageManager();
        int flags = PackageManager.GET_META_DATA | PackageManager.GET_ACTIVITIES;
        if (Build.VERSION.SDK_INT >= 28) flags |= PackageManager.GET_SIGNING_CERTIFICATES;
        else flags |= PackageManager.GET_SIGNATURES;
        PackageInfo info = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        if (info == null || info.applicationInfo == null || info.packageName == null
                || info.packageName.trim().isEmpty()) {
            throw new IOException("无法解析 APK");
        }
        ApplicationInfo app = info.applicationInfo;
        app.sourceDir = apk.getAbsolutePath();
        app.publicSourceDir = apk.getAbsolutePath();
        CharSequence label = pm.getApplicationLabel(app);
        String name = label == null ? "" : label.toString().trim();
        if (name.isEmpty()) name = info.packageName;
        long versionCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        String versionName = info.versionName == null ? "" : info.versionName;
        int minSdk = app.minSdkVersion;
        String signer = signer(info);
        Drawable drawable = null;
        try {
            drawable = pm.getApplicationIcon(app);
        } catch (Exception ignored) {}
        if (drawable == null) drawable = context.getDrawable(R.drawable.anyapk);
        byte[] png;
        try {
            png = iconPng(drawable);
        } catch (Exception e) {
            png = iconPng(context.getDrawable(R.drawable.anyapk));
        }
        try (FileOutputStream out = new FileOutputStream(iconOut)) {
            out.write(png);
        }
        return new AppMeta(name, info.packageName, versionCode, versionName, minSdk,
                apk.length(), signer);
    }

    private static String signer(PackageInfo info) {
        Signature[] signatures = null;
        if (Build.VERSION.SDK_INT >= 28) {
            SigningInfo signing = info.signingInfo;
            if (signing != null) signatures = signing.getApkContentsSigners();
        }
        if ((signatures == null || signatures.length == 0) && info.signatures != null) {
            signatures = info.signatures;
        }
        if (signatures == null || signatures.length == 0) return "";
        StringBuilder result = new StringBuilder();
        try {
            for (Signature signature : signatures) {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(signature.toByteArray());
                if (result.length() > 0) result.append(", ");
                for (int i = 0; i < digest.length; i++) {
                    if (i > 0) result.append(':');
                    result.append(String.format("%02X", digest[i] & 0xff));
                }
            }
            return result.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] iconPng(Drawable drawable) throws IOException {
        int width = drawable == null ? 0 : drawable.getIntrinsicWidth();
        int height = drawable == null ? 0 : drawable.getIntrinsicHeight();
        int size = Math.max(192, Math.max(width, height));
        size = Math.min(size, 512);
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        if (drawable != null) {
            Canvas canvas = new Canvas(bitmap);
            if (width > 0 && height > 0) {
                float scale = Math.min((float) size / width, (float) size / height);
                int scaledWidth = Math.max(1, Math.round(width * scale));
                int scaledHeight = Math.max(1, Math.round(height * scale));
                int left = (size - scaledWidth) / 2;
                int top = (size - scaledHeight) / 2;
                drawable.setBounds(left, top, left + scaledWidth, top + scaledHeight);
            } else {
                drawable.setBounds(0, 0, size, size);
            }
            drawable.draw(canvas);
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
            bitmap.recycle();
            throw new IOException("无法导出图标");
        }
        bitmap.recycle();
        return out.toByteArray();
    }
}
