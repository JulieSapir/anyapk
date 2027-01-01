package local.anyapk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.net.VpnService;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int REQUEST_VPN = 1;
    private static final int REQUEST_APK = 2;

    private TextView status;
    private TextView state;
    private TextView selectedInfo;
    private ImageView appIcon;
    private Button choose;
    private Button toggle;
    private Button install;
    private AlertDialog takeoverNotice;
    private boolean wasActive = TunnelService.active;
    private boolean picking;
    private boolean importing;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        File filesDir = getFilesDir();
        int gap = dp(16);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackgroundColor(0xfff7f9fc);
        layout.setPadding(dp(24), dp(24), dp(24), dp(24));

        status = new TextView(this);
        status.setText("AnyAPK");
        status.setGravity(Gravity.CENTER);
        status.setTextSize(25);
        status.setTextColor(0xff17263f);
        layout.addView(status);

        state = new TextView(this);
        state.setGravity(Gravity.CENTER);
        state.setTextSize(14);
        state.setTextColor(0xff526482);
        LinearLayout.LayoutParams stateParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        layout.addView(state, stateParams);

        appIcon = new ImageView(this);
        appIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        appIcon.setContentDescription("已选 APK 图标");
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(96), dp(96));
        iconParams.topMargin = gap;
        layout.addView(appIcon, iconParams);

        selectedInfo = new TextView(this);
        selectedInfo.setGravity(Gravity.CENTER);
        selectedInfo.setTextSize(14);
        selectedInfo.setTextColor(0xff334155);
        selectedInfo.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams infoParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        infoParams.topMargin = dp(8);
        layout.addView(selectedInfo, infoParams);

        choose = new Button(this);
        choose.setTextSize(16);
        choose.setOnClickListener(v -> pickApk());
        LinearLayout.LayoutParams chooseParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        chooseParams.topMargin = gap;
        layout.addView(choose, chooseParams);

        toggle = new Button(this);
        toggle.setTextSize(17);
        toggle.setTextColor(0xffffffff);
        toggle.setOnClickListener(v -> toggleVpn());
        LinearLayout.LayoutParams toggleParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        toggleParams.topMargin = dp(8);
        layout.addView(toggle, toggleParams);

        install = new Button(this);
        install.setText("开始安装");
        install.setTextSize(17);
        install.setOnClickListener(v -> startInstall());
        LinearLayout.LayoutParams installParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        installParams.topMargin = dp(8);
        layout.addView(install, installParams);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xfff7f9fc);
        scroll.addView(layout, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        showSelected();
        refresh();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private boolean hasVending() {
        try {
            getPackageManager().getPackageInfo("com.android.vending", 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void pickApk() {
        if (TunnelService.active || picking || importing) return;
        picking = true;
        refresh();
        choose.postOnAnimation(() -> choose.post(this::openPicker));
    }

    private void openPicker() {
        if (isFinishing() || isDestroyed()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQUEST_APK);
        } catch (ActivityNotFoundException | SecurityException e) {
            picking = false;
            refresh();
            toastShort("无法打开文件选择器");
        }
    }

    private void toggleVpn() {
        if (TunnelService.stopping) return;
        if (TunnelService.active) {
            try {
                startService(new Intent(this, TunnelService.class)
                        .setAction(TunnelService.ACTION_DISCONNECT));
            } catch (RuntimeException e) {
                toastLong("断开请求失败，请在系统 VPN 设置中断开");
            }
            return;
        }
        if (importing) return;
        if (!hasSelection()) {
            toastShort("请先选择要安装的 APK");
            return;
        }
        connect(false);
    }

    private void connect(boolean authorized) {
        if (TunnelService.active || TunnelService.stopping) return;
        try {
            if (TunnelService.hasVpn(this)) {
                toastLong(TunnelService.VPN_CONFLICT);
                return;
            }
            Intent consent = authorized ? null : VpnService.prepare(this);
            if (consent != null) startActivityForResult(consent, REQUEST_VPN);
            else startForegroundService(new Intent(this, TunnelService.class));
        } catch (RuntimeException e) {
            toastLong("无法接管出境易，请检查系统设置");
        }
    }

    private void startInstall() {
        if (!TunnelService.active || !hasSelection()) {
            toastShort("请先选择 APK 并接管出境易");
            return;
        }
        AppMeta meta = AppMeta.load(getFilesDir());
        if (meta == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=" + meta.packageName));
            intent.setClassName("com.android.vending",
                    "org.microg.vending.MarketIntentRedirect");
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            toastLong("无法打开出境易，可能原因是没安装");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_VPN) {
            if (result == RESULT_OK) connect(true);
            else toastShort("未获得网络授权");
            return;
        }
        if (request == REQUEST_APK) {
            picking = false;
            if (result == RESULT_OK && data != null && data.getData() != null) {
                importApk(data.getData());
            }
            refresh();
        }
    }

    private boolean hasSelection() {
        File apk = new File(getFilesDir(), "selected.apk");
        return apk.isFile() && AppMeta.load(getFilesDir()) != null;
    }

    private void importApk(Uri uri) {
        if (importing || TunnelService.active) return;
        importing = true;
        final Context appContext = getApplicationContext();
        new Thread(() -> {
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
                AppMeta meta = ApkInfo.describe(appContext, tempApk, tempIcon);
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
            } catch (Exception e) {
                error = e.getMessage();
            } finally {
                deleteQuietly(tempApk);
                deleteQuietly(tempIcon);
                deleteQuietly(tempJson);
            }
            final String message = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                importing = false;
                if (message != null) {
                    toastLong("导入失败：" + (message.isEmpty() ? "无法读取 APK" : message));
                } else {
                    showSelected();
                    toastShort("已选择 APK");
                }
                refresh();
            });
        }, "anyapk-import").start();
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
        TunnelService.onChange = this::refresh;
        refresh();
    }

    @Override protected void onStop() {
        TunnelService.onChange = null;
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (takeoverNotice != null) takeoverNotice.dismiss();
        super.onDestroy();
    }

    private void refresh() {
        boolean active = TunnelService.active;
        boolean busy = picking || importing || TunnelService.stopping;
        choose.setText(picking ? "正在打开文件选择器…" : importing ? "正在导入 APK…" : "选择 APK");
        choose.setEnabled(!active && !busy);
        toggle.setEnabled(!busy);
        state.setText(TunnelService.stopping ? "正在关闭接管" : active ? "正在接管出境易" : "未接管出境易");
        state.setTextColor(active ? 0xff1f7a4d : 0xff526482);
        toggle.setText(TunnelService.stopping ? "正在关闭接管" : active ? "关闭接管" : "接管");
        toggle.setBackgroundTintList(ColorStateList.valueOf(
                active ? 0xff35465e : 0xff2364e2));
        install.setVisibility(hasVending() ? View.VISIBLE : View.GONE);
        install.setEnabled(active && !busy && hasSelection());
        if (active && !wasActive && install.getVisibility() == View.GONE) {
            showTakeoverNotice();
        } else if (!active && takeoverNotice != null) {
            takeoverNotice.dismiss();
        }
        wasActive = active;
    }

    private void showTakeoverNotice() {
        TextView message = new TextView(this);
        message.setText("需要手动打开出境易安装");
        message.setTextSize(19);
        message.setTextColor(0xff17263f);
        message.setLineSpacing(dp(4), 1f);
        message.setPadding(dp(24), dp(20), dp(24), dp(16));
        takeoverNotice = new AlertDialog.Builder(this)
                .setTitle("接管已开启")
                .setView(message)
                .setPositiveButton("知道了", null)
                .setOnDismissListener(dialog -> takeoverNotice = null)
                .show();
    }

    private void showSelected() {
        File dir = getFilesDir();
        File apk = new File(dir, "selected.apk");
        AppMeta meta = AppMeta.load(dir);
        if (meta == null || !apk.isFile()) {
            selectedInfo.setText("尚未选择要安装的 APK");
            appIcon.setImageResource(R.drawable.vpn);
            return;
        }
        selectedInfo.setText(meta.label + "\n" + meta.packageName + "\n版本 "
                + meta.versionName + " (" + meta.versionCode + ") · "
                + formatSize(apk.length()));
        File iconFile = new File(dir, "selected.png");
        Bitmap bitmap = iconFile.isFile()
                ? BitmapFactory.decodeFile(iconFile.getAbsolutePath()) : null;
        if (bitmap == null) appIcon.setImageResource(R.drawable.vpn);
        else appIcon.setImageBitmap(bitmap);
    }

    private static String formatSize(long size) {
        if (size >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", size / (1024.0 * 1024.0));
        }
        if (size >= 1024L) {
            return String.format(Locale.ROOT, "%.1f KB", size / 1024.0);
        }
        return size + " B";
    }

    private void toastShort(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private void toastLong(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
