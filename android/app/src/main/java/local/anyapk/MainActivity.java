package local.anyapk;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Bundle;
import android.widget.Toast;
import io.flutter.embedding.android.FlutterActivity;
import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.plugin.common.MethodChannel;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONObject;

public final class MainActivity extends FlutterActivity {
    private static final String CHANNEL = "local.anyapk/apk";
    private static final String REPOSITORY_URL = "https://github.com/JulieSapir/anyapk";
    private static final String LATEST_RELEASE = "https://api.github.com/repos/juliesapir/anyapk/releases/latest";
    private static final String AUTO_CHECK_UPDATES = "autoCheckUpdates";
    private static final String SENTRY_ENABLED = "sentryEnabled";
    private static final int REQUEST_APK = 1;
    private static final int REQUEST_VPN = 2;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private MethodChannel channel;
    private MethodChannel.Result picker;
    private MethodChannel.Result vpnConsent;
    private Uri incoming;
    private AppMeta replacement;
    private MethodChannel.Result afterStop;
    private boolean importing;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        if (savedInstanceState == null && (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            receivePackage(intent);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        receivePackage(intent);
    }

    private void receivePackage(Intent intent) {
        boolean multiple = Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction());
        boolean send = multiple || Intent.ACTION_SEND.equals(intent.getAction());
        if (!send && !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        Uri uri = intent.getData();
        ClipData clip = intent.getClipData();
        if (send) {
            List<?> streams = multiple ? intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM) : null;
            if ((streams != null && streams.size() > 1) || (clip != null && clip.getItemCount() > 1)) {
                Toast.makeText(this, "请一次只分享一个安装包", Toast.LENGTH_SHORT).show();
                return;
            }
            Object stream = streams != null && !streams.isEmpty() ? streams.get(0)
                    : intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream instanceof Uri) uri = (Uri) stream;
        }
        if (uri == null && clip != null && clip.getItemCount() > 0) uri = clip.getItemAt(0).getUri();
        if (uri == null || !isLocalFile(uri)) {
            Toast.makeText(this, "请选择本地安装包文件", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!send && intent.getType() == null && ContentResolver.SCHEME_FILE.equals(uri.getScheme())
                && !ApkArchive.hasPackageExtension(uri.getPath())) {
            Toast.makeText(this, "请选择 APK、XAPK、APKS 或 APK.1 文件", Toast.LENGTH_SHORT).show();
            return;
        }
        incoming = uri;
        notifyFlutter();
    }

    private static boolean isLocalFile(Uri uri) {
        if (ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) return true;
        String path = uri.getPath();
        return ContentResolver.SCHEME_FILE.equals(uri.getScheme()) && path != null
                && (path.startsWith("/storage/") || path.startsWith("/sdcard/"))
                && !path.contains("/../");
    }

    @Override public void configureFlutterEngine(FlutterEngine engine) {
        super.configureFlutterEngine(engine);
        Context app = getApplicationContext();
        worker.execute(() -> SessionFiles.cleanAbandonedSessions(app));
        channel = new MethodChannel(engine.getDartExecutor().getBinaryMessenger(), CHANNEL);
        channel.setMethodCallHandler((call, result) -> {
            switch (call.method) {
                case "appInfo":
                    Map<String, Object> info = new HashMap<>();
                    info.put("version", BuildConfig.APP_VERSION + " (" + BuildConfig.VERSION_CODE + ")");
                    info.put("buildTime", BuildConfig.BUILD_TIME);
                    info.put("repository", REPOSITORY_URL);
                    try {
                        info.put("icon", ApkInfo.iconPng(getDrawable(getApplicationInfo().icon)));
                    } catch (IOException ignored) {}
                    result.success(info);
                    break;
                case "setAutoCheckUpdates":
                    getPreferences(MODE_PRIVATE).edit()
                            .putBoolean(AUTO_CHECK_UPDATES, (boolean) call.arguments).apply();
                    result.success(null);
                    break;
                case SENTRY_ENABLED:
                    result.success(getPreferences(MODE_PRIVATE).getBoolean(SENTRY_ENABLED, true));
                    break;
                case "setSentryEnabled":
                    getPreferences(MODE_PRIVATE).edit()
                            .putBoolean(SENTRY_ENABLED, (boolean) call.arguments).apply();
                    result.success(null);
                    break;
                case "checkUpdate":
                    new Thread(() -> result.success(checkUpdate()), "anyapk-update").start();
                    break;
                case "openUpdate":
                case "openRepository":
                    try {
                        String url = call.method.equals("openUpdate") ? (String) call.arguments : REPOSITORY_URL;
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                .addCategory(Intent.CATEGORY_BROWSABLE));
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
                    result.success(toMap(TunnelService.selected));
                    break;
                case "pick":
                    pickApk(result);
                    break;
                case "openPackage":
                    Uri uri = incoming;
                    incoming = null;
                    if (uri == null) result.success(null);
                    else importApk(uri, result);
                    break;
                case "replace":
                    replaceApk((boolean) call.arguments, result);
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

    private boolean autoCheckUpdates() {
        return getPreferences(MODE_PRIVATE).getBoolean(AUTO_CHECK_UPDATES, true);
    }

    private String checkUpdate() {
        if (!autoCheckUpdates()) return null;
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(LATEST_RELEASE).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(8000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "AnyAPK");
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            JSONObject asset;
            try (Scanner body = new Scanner(connection.getInputStream(), "UTF-8").useDelimiter("\\A")) {
                if (!body.hasNext()) return null;
                asset = new JSONObject(body.next()).getJSONArray("assets").getJSONObject(0);
            }
            String digest = asset.optString("digest");
            if (!digest.matches("(?i)sha256:[0-9a-f]{64}") || !autoCheckUpdates()) return null;

            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            try (FileInputStream apk = new FileInputStream(getApplicationInfo().sourceDir)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = apk.read(buffer)) != -1) sha256.update(buffer, 0, count);
            }
            StringBuilder local = new StringBuilder("sha256:");
            for (byte b : sha256.digest()) local.append(String.format("%02x", b & 0xff));
            if (digest.equalsIgnoreCase(local.toString())) return null;

            String url = asset.optString("browser_download_url");
            return url.startsWith("https://") && Uri.parse(url).getHost() != null
                    ? url : REPOSITORY_URL + "/releases";
        } catch (IOException | JSONException | NoSuchAlgorithmException | SecurityException ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void pickApk(MethodChannel.Result result) {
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
        if (importing || replacement != null || TunnelService.stopping) {
            result.error("busy", "请等待当前操作完成", null);
            return;
        }
        importing = true;
        final Context appContext = getApplicationContext();
        worker.execute(() -> {
            AppMeta selected;
            try {
                selected = ApkArchive.prepare(appContext, uri);
            } catch (Exception e) {
                String message = e.getMessage();
                runOnUiThread(() -> {
                    importing = false;
                    result.error("read", "导入失败：" + (message == null || message.isEmpty()
                            ? "无法读取安装包" : message), null);
                });
                return;
            }
            runOnUiThread(() -> {
                importing = false;
                if (isFinishing() || isDestroyed()) {
                    selected.close();
                    return;
                }
                replacement = selected;
                if (TunnelService.active) {
                    result.success(Collections.singletonMap("confirm",
                            selected.label + "（" + selected.packageName + "）"));
                    return;
                }
                replaceApk(true, result);
            });
        });
    }

    private void replaceApk(boolean accept, MethodChannel.Result result) {
        if (!accept || replacement == null) {
            if (replacement != null) replacement.close();
            replacement = null;
            result.success(null);
            return;
        }
        if (TunnelService.active && !requestDisconnect(result)) {
            replacement.close();
            replacement = null;
            return;
        }
        if (TunnelService.active || TunnelService.stopping) {
            afterStop = result;
            return;
        }
        TunnelService.select(replacement);
        replacement = null;
        result.success(toMap(TunnelService.selected));
    }

    private boolean requestDisconnect(MethodChannel.Result result) {
        try {
            if (startService(new Intent(this, TunnelService.class)
                    .setAction(TunnelService.ACTION_DISCONNECT)) != null) return true;
        } catch (RuntimeException ignored) {}
        result.error("vpn", "断开请求失败，请在系统 VPN 设置中断开", null);
        return false;
    }

    private void toggleVpn(MethodChannel.Result result) {
        if (TunnelService.stopping) {
            result.error("busy", "正在关闭接管", null);
            return;
        }
        if (TunnelService.active) {
            if (requestDisconnect(result)) result.success(null);
            return;
        }
        if (importing) {
            result.error("busy", "正在导入安装包", null);
            return;
        }
        if (TunnelService.selected == null) {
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
        AppMeta meta = TunnelService.selected;
        if (!TunnelService.active || meta == null) {
            result.error("state", "请先选择安装包并接管出境易", null);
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
        result.put("selected", TunnelService.selected != null);
        result.put("active", TunnelService.active);
        result.put("stopping", TunnelService.stopping);
        result.put("incoming", incoming != null);
        result.put("vending", hasVending());
        result.put(AUTO_CHECK_UPDATES, autoCheckUpdates());
        return result;
    }

    private static Map<String, Object> toMap(AppMeta meta) {
        if (meta == null) return null;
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
        result.put("icon", meta.icon);
        return result;
    }

    @Override protected void onStart() {
        super.onStart();
        TunnelService.onChange = this::notifyFlutter;
        notifyFlutter();
    }

    private void notifyFlutter() {
        runOnUiThread(() -> {
            if (channel != null && !isFinishing() && !isDestroyed()) {
                if (afterStop != null && !TunnelService.active && !TunnelService.stopping) {
                    MethodChannel.Result pending = afterStop;
                    afterStop = null;
                    replaceApk(true, pending);
                }
                channel.invokeMethod("state", state());
            }
        });
    }

    @Override protected void onDestroy() {
        TunnelService.onChange = null;
        if (replacement != null) replacement.close();
        if (!isChangingConfigurations() && !TunnelService.active && !TunnelService.stopping) {
            TunnelService.select(null);
        }
        worker.shutdown();
        super.onDestroy();
    }
}
