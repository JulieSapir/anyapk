package local.forwarder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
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

public final class ForwardService extends VpnService {
    static final String ACTION_DISCONNECT = "local.forwarder.DISCONNECT";
    static final String PROXY = "192.168.1.125:1080";
    static boolean active;
    static boolean stopping;
    static Runnable onChange;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ParcelFileDescriptor tun;
    private boolean tproxyStarted;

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
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(
                new NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, notification(active ? "已连接 " + PROXY : "正在连接"));
        if (active || stopping) return START_NOT_STICKY;
        File config = new File(getFilesDir(), "tunnel.yml");
        try {
            String yaml = "tunnel:\n  mtu: 1500\n  ipv4: 10.88.0.2\n  ipv6: 'fd88::2'\n"
                    + "socks5:\n  address: '192.168.1.125'\n  port: 1080\n  udp: 'udp'\n"
                    + "mapdns:\n  address: 10.88.0.1\n  port: 53\n  network: 198.18.0.0\n"
                    + "  netmask: 255.254.0.0\n  cache-size: 8192\n";
            Files.write(config.toPath(), yaml.getBytes(StandardCharsets.UTF_8));
            if (hasVpn(this)) throw new IOException("已有 VPN 正在运行，请先断开");
            tun = new Builder().setSession("Forwarder").setMtu(1500)
                    .addAddress("10.88.0.2", 32).addRoute("0.0.0.0", 0)
                    .addAddress("fd88::2", 128).addRoute("::", 0)
                    .addDnsServer("10.88.0.1").addDisallowedApplication(getPackageName())
                    .establish();
            if (tun == null) throw new IOException("VPN 启动失败");
            if (!TProxyService.TProxyStartService(config.getPath(), tun.getFd())) {
                throw new IOException("VPN 启动失败");
            }
            tproxyStarted = true;
            active = true;
            startForeground(1, notification("已连接 " + PROXY));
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
                .setSmallIcon(R.drawable.ic_vpn).setContentTitle("转发器")
                .setContentText(text).setOngoing(true).build();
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
        if (tun != null) disconnect();
        super.onDestroy();
    }

    private void disconnect() {
        if (stopping) return;
        active = false;
        if (tun == null) {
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
                main.post(this::finishStop);
            }
        }, "forwarder-disconnect").start();
    }

    private void finishStop() {
        tproxyStarted = false;
        tun = null;
        stopping = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        notifyChange();
    }
}
