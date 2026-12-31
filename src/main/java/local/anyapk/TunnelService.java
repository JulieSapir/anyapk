package local.anyapk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import hev.htproxy.TProxyService;

public final class TunnelService extends VpnService {
    static boolean active;
    static Runnable onChange;
    private ParcelFileDescriptor tun;
    private StoreProxy proxy;
    private boolean tproxyStarted;

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (active) return START_NOT_STICKY;
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(
                new NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, notification("正在启动出境易"));
        File config = new File(getFilesDir(), "tunnel.yml");
        try {
            AssetStore.install(this);
            proxy = new StoreProxy(new File(getFilesDir(), "store"), getFilesDir());
            proxy.start();
            String yaml = "tunnel:\n  mtu: 1500\n  ipv4: 10.88.0.2\n  ipv6: 'fd88::2'\n"
                    + "socks5:\n  address: '127.0.0.1'\n  port: " + proxy.getPort()
                    + "\n  udp: 'udp'\n"
                    + "mapdns:\n  address: 10.88.0.1\n  port: 53\n  network: 198.18.0.0\n"
                    + "  netmask: 255.254.0.0\n  cache-size: 8192\n";
            Files.write(config.toPath(), yaml.getBytes(StandardCharsets.UTF_8));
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
            if (tproxyStarted) {
                TProxyService.TProxyStopService();
                tproxyStarted = false;
            }
            if (proxy != null) {
                proxy.stop();
                proxy = null;
            }
            if (tun != null) {
                try { tun.close(); } catch (IOException ignored) {}
                tun = null;
            }
            active = false;
            String message = e.getMessage();
            Toast.makeText(this, message == null ? "VPN 启动失败" : message,
                    Toast.LENGTH_LONG).show();
            notifyChange();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification notification(String text) {
        return new Notification.Builder(this, "vpn")
                .setSmallIcon(R.drawable.vpn).setContentTitle("AnyAPK VPN")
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
        stopSelf();
    }

    @Override public void onDestroy() {
        if (tproxyStarted) TProxyService.TProxyStopService();
        tproxyStarted = false;
        if (tun != null) {
            try { tun.close(); } catch (IOException ignored) {}
            tun = null;
        }
        if (proxy != null) {
            proxy.stop();
            proxy = null;
        }
        active = false;
        notifyChange();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
