package local.forwarder;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private static final int REQUEST_VPN = 1;
    private TextView status;
    private Button toggle;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setPadding(dp(24), dp(24), dp(24), dp(24));

        status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(16);
        layout.addView(status);

        toggle = new Button(this);
        toggle.setTextSize(17);
        toggle.setOnClickListener(v -> toggleVpn());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(16);
        layout.addView(toggle, params);
        setContentView(layout);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onStart() {
        super.onStart();
        ForwardService.onChange = this::refresh;
        refresh();
    }

    @Override protected void onStop() {
        ForwardService.onChange = null;
        super.onStop();
    }

    private void refresh() {
        boolean active = ForwardService.active;
        boolean stopping = ForwardService.stopping;
        status.setText(active ? "已连接 " + ForwardService.PROXY
                : stopping ? "正在断开" : "未连接");
        toggle.setText(active ? "断开" : "连接");
        toggle.setEnabled(!stopping);
    }

    private void toggleVpn() {
        if (ForwardService.stopping) return;
        if (ForwardService.active) {
            try {
                startService(new Intent(this, ForwardService.class)
                        .setAction(ForwardService.ACTION_DISCONNECT));
            } catch (RuntimeException e) {
                toast("断开失败，请在系统 VPN 设置中断开");
            }
            return;
        }
        if (ForwardService.hasVpn(this)) {
            toast("已有 VPN 正在运行，请先断开");
            return;
        }
        try {
            Intent consent = VpnService.prepare(this);
            if (consent == null) start();
            else startActivityForResult(consent, REQUEST_VPN);
        } catch (RuntimeException e) {
            toast("无法启动 VPN，请检查系统 VPN 设置");
        }
    }

    private void start() {
        try {
            startForegroundService(new Intent(this, ForwardService.class));
        } catch (RuntimeException e) {
            toast("无法启动 VPN，请检查系统 VPN 设置");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_VPN && result == RESULT_OK) start();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
