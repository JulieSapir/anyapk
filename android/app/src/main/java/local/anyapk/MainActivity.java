package local.anyapk;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.VpnService;
import android.widget.Toast;
import io.flutter.embedding.android.FlutterActivity;
import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.plugin.common.MethodChannel;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends FlutterActivity {
    private static final String CHANNEL = "local.anyapk/apk";
    private static final String REPOSITORY_URL = "https://github.com/JulieSapir/anyapk";
    private static final int REQUEST_APK = 1;
    private static final int REQUEST_VPN = 2;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private MethodChannel channel;
    private MethodChannel.Result picker;
    private MethodChannel.Result vpnConsent;
    private File selectedApk;
    private boolean importing;

    @Override public void configureFlutterEngine(FlutterEngine engine) {
        super.configureFlutterEngine(engine);
        selectedApk = new File(getFilesDir(), "selected.apk");
        channel = new MethodChannel(engine.getDartExecutor().getBinaryMessenger(), CHANNEL);
        channel.setMethodCallHandler((call, result) -> {
            switch (call.method) {
                case "appInfo":
                    Map<String, Object> info = new HashMap<>();
                    info.put("version", BuildConfig.APP_VERSION + " (" + BuildConfig.VERSION_CODE + ")");
                    info.put("buildTime", BuildConfig.BUILD_TIME);
                    info.put("repository", REPOSITORY_URL);
                    result.success(info);
                    break;
                case "openRepository":
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(REPOSITORY_URL)));
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(this, "未找到可打开链接的应用", Toast.LENGTH_SHORT).show();
                    }
                    result.success(null);
                    break;
                case "hevLicense":
                    try (Scanner license = new Scanner(getAssets().open("LICENSE-hev"), "UTF-8")) {
                        result.success(license.useDelimiter("\\A").next());
                    } catch (IOException e) {
                        result.error("license", "无法读取 hev-socks5-tunnel 许可", null);
                    }
                    break;
                case "selected":
                    readSelected(result);
                    break;
                case "pick":
                    pickApk(result);
                    break;
                case "state":
                    result.success(state());
                    break;
                case "toggle":
                    toggleVpn(result);
                    break;
                case "install":
                    startInstall(result);
                    break;
                default:
                    result.notImplemented();
            }
        });
    }

    private void pickApk(MethodChannel.Result result) {
        if (TunnelService.active) {
            result.error("vpn", "请先关闭接管", null);
            return;
        }
        if (TunnelService.stopping) {
            result.error("busy", "正在关闭接管", null);
            return;
        }
        if (importing) {
            result.error("busy", "正在导入安装包", null);
            return;
        }
        if (picker != null) {
            result.error("busy", "文件选择器已打开", null);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try {
            picker = result;
            startActivityForResult(intent, REQUEST_APK);
        } catch (RuntimeException e) {
            picker = null;
            result.error("picker", "无法打开文件选择器", null);
        }
    }

    private void readSelected(MethodChannel.Result result) {
        worker.execute(() -> {
            try {
                File dir = getFilesDir();
                AppMeta meta = AppMeta.load(dir);
                if (meta == null || !selectedApk.isFile()) {
                    runOnUiThread(() -> result.success(null));
                    return;
                }
                Map<String, Object> apk = toMap(meta, readIcon(dir));
                runOnUiThread(() -> result.success(apk));
            } catch (RuntimeException e) {
                runOnUiThread(() -> result.error("read", "无法读取已选安装包", null));
            }
        });
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_VPN) {
            MethodChannel.Result pending = vpnConsent;
            vpnConsent = null;
            if (pending == null) return;
            if (result == RESULT_OK) connect(pending);
            else pending.error("consent", "未获得网络授权", null);
            return;
        }
        if (request == REQUEST_APK) {
            MethodChannel.Result pending = picker;
            picker = null;
            if (pending == null) return;
            Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
            if (uri == null) pending.success(null);
            else importApk(uri, pending);
        }
    }

    private void importApk(Uri uri, MethodChannel.Result result) {
        if (TunnelService.active || TunnelService.stopping) {
            result.error("vpn", "无法在接管期间更换安装包", null);
            return;
        }
        importing = true;
        final Context appContext = getApplicationContext();
        worker.execute(() -> {
            Map<String, Object> response = null;
            String error = null;
            File tempApk = null;
            File tempIcon = null;
            File tempJson = null;
            try {
                File dir = appContext.getFilesDir();
                tempApk = File.createTempFile("import-", ".apk", dir);
                tempIcon = File.createTempFile("import-", ".png", dir);
                tempJson = File.createTempFile("import-", ".json", dir);
                copyUri(appContext, uri, tempApk);
                AppMeta meta = ApkArchive.prepare(appContext, tempApk, tempIcon);
                meta.write(tempJson);
                Files.move(tempApk.toPath(), new File(dir, "selected.apk").toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                Files.move(tempIcon.toPath(), new File(dir, "selected.png").toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                Files.move(tempJson.toPath(), new File(dir, "selected.json").toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                tempApk = null;
                tempIcon = null;
                tempJson = null;
                response = toMap(meta, readIcon(dir));
            } catch (Exception e) {
                String message = e.getMessage();
                error = "导入失败：" + (message == null || message.isEmpty()
                        ? "无法读取安装包" : message);
            } finally {
                deleteQuietly(tempApk);
                deleteQuietly(tempIcon);
                deleteQuietly(tempJson);
            }
            final Map<String, Object> finalResponse = response;
            final String finalError = error;
            runOnUiThread(() -> {
                importing = false;
                if (finalError != null) result.error("read", finalError, null);
                else result.success(finalResponse);
                notifyFlutter();
            });
        });
    }

    private void toggleVpn(MethodChannel.Result result) {
        if (TunnelService.stopping) {
            result.error("busy", "正在关闭接管", null);
            return;
        }
        if (TunnelService.active) {
            try {
                startService(new Intent(this, TunnelService.class)
                        .setAction(TunnelService.ACTION_DISCONNECT));
                result.success(null);
            } catch (RuntimeException e) {
                result.error("vpn", "断开请求失败，请在系统 VPN 设置中断开", null);
            }
            return;
        }
        if (importing) {
            result.error("busy", "正在导入安装包", null);
            return;
        }
        if (!hasSelection()) {
            result.error("missing", "请先选择安装包", null);
            return;
        }
        if (TunnelService.hasVpn(this)) {
            result.error("vpn", TunnelService.VPN_CONFLICT, null);
            return;
        }
        if (vpnConsent != null) {
            result.error("busy", "正在请求网络授权", null);
            return;
        }
        try {
            Intent consent = VpnService.prepare(this);
            if (consent != null) {
                vpnConsent = result;
                try {
                    startActivityForResult(consent, REQUEST_VPN);
                } catch (RuntimeException e) {
                    vpnConsent = null;
                    result.error("vpn", "无法请求网络授权，请检查系统设置", null);
                }
            } else {
                connect(result);
            }
        } catch (RuntimeException e) {
            vpnConsent = null;
            result.error("vpn", "无法接管出境易，请检查系统设置", null);
        }
    }

    private void connect(MethodChannel.Result result) {
        if (TunnelService.active || TunnelService.stopping) {
            result.error("busy", "接管状态正在变化", null);
            return;
        }
        if (TunnelService.hasVpn(this)) {
            result.error("vpn", TunnelService.VPN_CONFLICT, null);
            return;
        }
        try {
            startForegroundService(new Intent(this, TunnelService.class));
            result.success(null);
        } catch (RuntimeException e) {
            result.error("vpn", "无法接管出境易，请检查系统设置", null);
        }
    }

    private void startInstall(MethodChannel.Result result) {
        if (!TunnelService.active || !hasSelection()) {
            result.error("state", "请先选择安装包并接管出境易", null);
            return;
        }
        AppMeta meta = AppMeta.load(getFilesDir());
        if (meta == null) {
            result.error("missing", "请先选择安装包", null);
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=" + meta.packageName));
            intent.setClassName("com.android.vending",
                    "org.microg.vending.MarketIntentRedirect");
            startActivity(intent);
            result.success(null);
        } catch (RuntimeException e) {
            result.error("install", "无法打开出境易，可能原因是没安装", null);
        }
    }

    private boolean hasSelection() {
        return selectedApk.isFile() && AppMeta.load(getFilesDir()) != null;
    }

    private boolean hasVending() {
        try {
            getPackageManager().getPackageInfo("com.android.vending", 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private Map<String, Object> state() {
        Map<String, Object> result = new HashMap<>();
        result.put("active", TunnelService.active);
        result.put("stopping", TunnelService.stopping);
        result.put("vending", hasVending());
        return result;
    }

    private static Map<String, Object> toMap(AppMeta meta, byte[] icon) {
        Map<String, Object> result = new HashMap<>();
        result.put("label", meta.label);
        result.put("packageName", meta.packageName);
        result.put("versionCode", meta.versionCode);
        result.put("versionName", meta.versionName);
        result.put("minSdk", meta.minSdk);
        result.put("size", meta.size);
        result.put("signer", meta.signer);
        result.put("format", meta.format);
        result.put("apkCount", meta.apkCount);
        if (icon != null) result.put("icon", icon);
        return result;
    }

    private static byte[] readIcon(File dir) {
        File file = new File(dir, "selected.png");
        if (!file.isFile()) return null;
        try {
            return Files.readAllBytes(file.toPath());
        } catch (IOException e) {
            return null;
        }
    }

    private static void copyUri(Context context, Uri uri, File dest) throws IOException {
        InputStream source = context.getContentResolver().openInputStream(uri);
        if (source == null) throw new IOException("无法读取文件");
        try (InputStream input = source; OutputStream output = new FileOutputStream(dest)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count > 0) output.write(buffer, 0, count);
            }
            output.flush();
        }
    }

    private static void deleteQuietly(File file) {
        if (file == null) return;
        try {
            if (file.exists()) file.delete();
        } catch (SecurityException ignored) {
        }
    }

    @Override protected void onStart() {
        super.onStart();
        TunnelService.onChange = this::notifyFlutter;
        notifyFlutter();
    }

    @Override protected void onStop() {
        TunnelService.onChange = null;
        super.onStop();
    }

    private void notifyFlutter() {
        runOnUiThread(() -> {
            if (channel != null && !isFinishing() && !isDestroyed()) {
                channel.invokeMethod("state", state());
            }
        });
    }

    @Override protected void onDestroy() {
        TunnelService.onChange = null;
        worker.shutdown();
        super.onDestroy();
    }
}
