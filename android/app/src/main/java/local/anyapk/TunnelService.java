package local.anyapk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import hev.htproxy.TProxyService;

public final class TunnelService extends VpnService {
    static final String ACTION_DISCONNECT = "local.anyapk.DISCONNECT";
    static final String VPN_CONFLICT = "已有 VPN 正在运行，请先手动断开";
    static boolean active;
    static boolean stopping;
    static AppMeta selected;
    static Runnable onChange;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ParcelFileDescriptor tun;
    private StoreProxy proxy;
    private SessionFiles session;
    private boolean tproxyStarted;

    static void select(AppMeta next) {
        if (selected != null) selected.close();
        selected = next;
    }

    static boolean hasVpn(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
        }
        return false;
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && ACTION_DISCONNECT.equals(intent.getAction())) {
            disconnect();
            return START_NOT_STICKY;
        }
        if (active || stopping) return START_NOT_STICKY;
        try {
            NotificationManager notifications = getSystemService(NotificationManager.class);
            notifications.createNotificationChannel(
                    new NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW));
            startForeground(1, notification("正在启动出境易"));
            proxy = new StoreProxy(getAssets(), selected);
            proxy.start();
            String yaml = "tunnel:\n  mtu: 1500\n  ipv4: 10.88.0.2\n  ipv6: 'fd88::2'\n"
                    + "socks5:\n  address: '127.0.0.1'\n  port: " + proxy.getPort()
                    + "\n  udp: 'udp'\n"
                    + "mapdns:\n  address: 10.88.0.1\n  port: 53\n  network: 198.18.0.0\n"
                    + "  netmask: 255.254.0.0\n  cache-size: 8192\n";
            session = new SessionFiles(this);
            File config = new File(session.dir, "tunnel.yml");
            Files.write(config.toPath(), yaml.getBytes(StandardCharsets.UTF_8));
            if (hasVpn(this)) throw new IOException(VPN_CONFLICT);
            tun = new Builder().setSession("AnyAPK").setMtu(1500)
                    .addAddress("10.88.0.2", 32).addRoute("0.0.0.0", 0)
                    .addAddress("fd88::2", 128).addRoute("::", 0)
                    .addDnsServer("10.88.0.1").addDisallowedApplication(getPackageName())
                    .setConfigureIntent(PendingIntent.getActivity(this, 0,
                            new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                    .establish();
            if (tun == null) throw new IOException("VPN 启动失败");
            if (!TProxyService.TProxyStartService(config.getPath(), tun.getFd())) {
                throw new IOException("VPN 启动失败");
            }
            tproxyStarted = true;
            active = true;
            startForeground(1, notification("出境易本地模式"));
            notifyChange();
        } catch (Exception e) {
            disconnect();
            String message = e.getMessage();
            Toast.makeText(this, message == null ? "VPN 启动失败" : message,
                    Toast.LENGTH_LONG).show();
        }
        return START_NOT_STICKY;
    }

    private Notification notification(String text) {
        return new Notification.Builder(this, "vpn")
                .setSmallIcon(R.drawable.ic_notification).setContentTitle("AnyAPK VPN")
                .setContentText(text)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true).build();
    }

    private void notifyChange() {
        Runnable callback = onChange;
        if (callback == null) return;
        try {
            callback.run();
        } catch (RuntimeException ignored) {
        }
    }

    @Override public void onRevoke() {
        main.post(this::disconnect);
    }

    @Override public void onDestroy() {
        if (tun != null || proxy != null) disconnect();
        super.onDestroy();
    }

    private void disconnect() {
        if (stopping) return;
        active = false;
        if (tun == null && proxy == null) {
            finishStop();
            return;
        }
        stopping = true;
        notifyChange();
        new Thread(() -> {
            try {
                if (tproxyStarted) TProxyService.TProxyStopService();
            } finally {
                if (tun != null) {
                    try { tun.close(); } catch (IOException ignored) {}
                }
                if (proxy != null) proxy.stop();
                main.post(this::finishStop);
            }
        }, "anyapk-disconnect").start();
    }

    private void finishStop() {
        tproxyStarted = false;
        tun = null;
        proxy = null;
        if (session != null) session.close();
        session = null;
        select(null);
        stopping = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        notifyChange();
    }
}
