package com.endif.marginbridge;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Minimal launcher: show the pairing token and start/stop the loopback bridge. */
public class MainActivity extends Activity {
    private TextView statusView;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (18 * d);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("朗读桥");
        title.setTextSize(24);
        title.setTextColor(Color.parseColor("#2b2620"));
        root.addView(title);

        TextView desc = new TextView(this);
        desc.setText("把 Azure 云端语音或手机自带的离线语音借给 Obsidian 的 Margin Reader。\n\n" +
                "· 声音在本应用里原生播放：锁屏、通知栏、耳机线控都能用。\n" +
                "· 只监听 127.0.0.1，音频不出手机；Azure Key 只在本次朗读的内存里。\n\n" +
                "用法：1) 点「开启桥」；2) 复制下面的 token；3) 在 Obsidian 插件设置 → 听书 → 引擎选「伴随 App」，粘贴 token。\n" +
                "本应用需要保持运行（会有一条常驻通知），重启手机后重新打开一次。");
        desc.setTextSize(15);
        desc.setPadding(0, pad / 2, 0, pad);
        root.addView(desc);

        TextView tokenLabel = new TextView(this);
        tokenLabel.setText("配对 token");
        tokenLabel.setTextSize(14);
        tokenLabel.setPadding(0, pad, 0, 4);
        root.addView(tokenLabel);

        final String token = BridgeService.token(this);
        final TextView tokenView = new TextView(this);
        tokenView.setText(token);
        tokenView.setTextSize(16);
        tokenView.setTextIsSelectable(true);
        tokenView.setPadding(0, 0, 0, pad / 2);
        root.addView(tokenView);

        Button copy = new Button(this);
        copy.setText("复制 token");
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("token", token));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        });
        root.addView(copy);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, pad / 2, 0, pad / 2);

        Button start = new Button(this);
        start.setText("开启桥");
        start.setOnClickListener(v -> {
            Intent i = new Intent(this, BridgeService.class);
            i.setAction(BridgeService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            statusView.setText("桥已开启：127.0.0.1:" + BridgeService.PORT);
        });

        Button stop = new Button(this);
        stop.setText("关闭桥");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, BridgeService.class));
            statusView.setText("桥已关闭");
        });

        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(start, half);
        row.addView(stop, half);
        root.addView(row);

        statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setPadding(0, pad / 2, 0, 0);
        statusView.setText("桥未开启");
        root.addView(statusView);

        TextView note = new TextView(this);
        note.setText("\n提示：Android 13 及以上首次开启时会询问通知权限，必须允许才能在前台运行。");
        note.setTextSize(13);
        note.setPadding(0, pad, 0, 0);
        root.addView(note);

        setContentView(scroll);

        // Opening the app starts the bridge too: no extra tap needed.
        Intent boot = new Intent(this, BridgeService.class);
        boot.setAction(BridgeService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(boot);
        else startService(boot);
        statusView.setText("桥已开启：127.0.0.1:" + BridgeService.PORT);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }
}
