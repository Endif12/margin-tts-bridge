package com.endif.marginbridge;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Minimal launcher: pairing token plus start/stop for the loopback bridge. */
public class MainActivity extends Activity {
    private static final int BG = Color.rgb(30, 30, 30);
    private static final int CARD = Color.rgb(38, 38, 38);
    private static final int CARD_DEEP = Color.rgb(27, 27, 27);
    private static final int BORDER = Color.rgb(54, 54, 54);
    private static final int TEXT = Color.rgb(218, 218, 218);
    private static final int MUTED = Color.rgb(154, 154, 154);
    private static final int ACCENT = Color.rgb(139, 92, 246);
    private static final int GREEN = Color.rgb(74, 222, 128);
    private static final int RED = Color.rgb(248, 113, 113);

    private float density;
    private TextView statusView;
    private View dotView;
    private Button grantBtn;
    private TextView saveStateView;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        density = getResources().getDisplayMetrics().density;
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(20), dp(20), dp(24));
        scroll.addView(root);

        TextView title = text("朗读桥", 26, TEXT, true);
        root.addView(title);
        TextView subtitle = text("Obsidian - Margin Reader插件的朗读服务", 13, MUTED, false);
        subtitle.setPadding(0, dp(4), 0, dp(18));
        root.addView(subtitle);

        LinearLayout statusCard = card(root);
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        dotView = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotLp.rightMargin = dp(10);
        dotView.setLayoutParams(dotLp);
        statusRow.addView(dotView);
        statusView = text("", 15, TEXT, true);
        statusRow.addView(statusView);
        statusCard.addView(statusRow);
        TextView addr = text("只监听 127.0.0.1:" + BridgeService.PORT + "，外部网络不可达", 12, MUTED, false);
        addr.setPadding(0, dp(8), 0, 0);
        statusCard.addView(addr);

        LinearLayout saveCard = card(root);
        saveCard.addView(text("位置记录（可选）", 14, TEXT, true));
        TextView saveDesc = text(
                "允许访问存储后，暂停或停止朗读时会把当前句子写进 Obsidian 库的 .obsidian 目录；" +
                "即使 App 被系统杀掉，下次打开书也能跳回这个位置。",
                12, MUTED, false);
        saveDesc.setLineSpacing(dp(2), 1f);
        saveDesc.setPadding(0, dp(8), 0, 0);
        saveCard.addView(saveDesc);
        saveStateView = text("", 12, MUTED, false);
        saveStateView.setPadding(0, dp(8), 0, 0);
        saveCard.addView(saveStateView);
        grantBtn = secondaryButton("授权访问存储");
        grantBtn.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT < 30) {
                Toast.makeText(this, "系统版本过低，无法使用", Toast.LENGTH_SHORT).show();
                return;
            }
            if (Environment.isExternalStorageManager()) {
                Toast.makeText(this, "已授权", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                startActivity(new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception ignored) {
                    Toast.makeText(this, "无法打开权限页面", Toast.LENGTH_SHORT).show();
                }
            }
        });
        LinearLayout.LayoutParams grantLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        grantLp.topMargin = dp(12);
        saveCard.addView(grantBtn, grantLp);
        updateSavePermission();

        LinearLayout tokenCard = card(root);
        tokenCard.addView(text("配对 token", 14, TEXT, true));
        TextView tokenView = text(BridgeService.token(this), 12, TEXT, false);
        tokenView.setTypeface(Typeface.MONOSPACE);
        tokenView.setSingleLine(true);
        tokenView.setTextIsSelectable(true);
        tokenView.setBackground(round(CARD_DEEP, 10));
        tokenView.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams tokenLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tokenLp.topMargin = dp(10);
        tokenView.setLayoutParams(tokenLp);
        tokenCard.addView(tokenView);

        final String token = BridgeService.token(this);
        Button copy = secondaryButton("复制 token");
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copyLp.topMargin = dp(12);
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("token", token));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        });
        tokenCard.addView(copy, copyLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(4);
        rowLp.bottomMargin = dp(14);
        row.setLayoutParams(rowLp);

        Button start = primaryButton("开启桥");
        start.setOnClickListener(v -> {
            Intent i = new Intent(this, BridgeService.class);
            i.setAction(BridgeService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            setStatus("桥已开启", GREEN);
        });

        Button stop = secondaryButton("关闭桥");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, BridgeService.class));
            setStatus("桥已关闭", RED);
        });

        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half.rightMargin = dp(6);
        LinearLayout.LayoutParams halfRight = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        halfRight.leftMargin = dp(6);
        row.addView(start, half);
        row.addView(stop, halfRight);
        root.addView(row);

        LinearLayout help = card(root);
        help.addView(text("使用方法", 14, TEXT, true));
        TextView steps = text(
                "1. 打开本页会自动开启桥，也可以用上面的按钮手动开关。\n" +
                "2. 复制配对 token。\n" +
                "3. 在 Obsidian → 设置 → Margin Reader → 听书，把 token 粘到「App 配对 token」。\n" +
                "4. 点一次「测试」，提示已连接后回到书里点喇叭开始朗读。",
                14, TEXT, false);
        steps.setLineSpacing(dp(3), 1f);
        steps.setPadding(0, dp(10), 0, 0);
        help.addView(steps);

        TextView voices = text(
                "播放语音可选 Azure 云端或手机自带的系统语音。Azure Key 只在本次朗读的内存中传给 App，不写盘。",
                12, MUTED, false);
        voices.setLineSpacing(dp(2), 1f);
        voices.setPadding(0, dp(10), 0, 0);
        help.addView(voices);

        TextView note = text(
                "提示：Android 13 及以上首次开启会询问通知权限，必须允许才能保持前台运行。重启手机后需要重新打开一次本应用。",
                12, MUTED, false);
        note.setLineSpacing(dp(2), 1f);
        note.setPadding(dp(4), dp(14), dp(4), 0);
        root.addView(note);

        TextView footer = text("v1.50", 11, Color.rgb(120, 120, 120), false);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(24), 0, 0);
        root.addView(footer);

        setContentView(scroll);

        // Opening the app starts the bridge too: no extra tap needed.
        Intent boot = new Intent(this, BridgeService.class);
        boot.setAction(BridgeService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(boot);
        else startService(boot);
        setStatus("桥已开启", GREEN);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    private void setStatus(String label, int color) {
        statusView.setText(label + " · 127.0.0.1:" + BridgeService.PORT);
        statusView.setTextColor(TEXT);
        dotView.setBackground(round(color, 5));
    }

    private void updateSavePermission() {
        if (grantBtn == null || saveStateView == null) return;
        boolean ok = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
        saveStateView.setText(ok ? "存储权限：已授权" : "存储权限：未授权（不影响朗读）");
        grantBtn.setText(ok ? "管理存储权限" : "授权访问存储");
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateSavePermission();
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(size);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(CARD, 16, BORDER));
        box.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        parent.addView(box, lp);
        return box;
    }

    private Button primaryButton(String label) {
        Button b = baseButton(label, Color.WHITE);
        b.setBackground(ripple(round(ACCENT, 12)));
        return b;
    }

    private Button secondaryButton(String label) {
        Button b = baseButton(label, TEXT);
        b.setBackground(ripple(round(Color.rgb(51, 51, 51), 12)));
        return b;
    }

    private Button baseButton(String label, int color) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setTextColor(color);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(46));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setStateListAnimator(null);
        return b;
    }

    private GradientDrawable round(int color, int radiusDp) {
        return round(color, radiusDp, 0);
    }

    private GradientDrawable round(int color, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    private RippleDrawable ripple(GradientDrawable content) {
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, null);
    }

    private int dp(int value) {
        return Math.round(value * density);
    }
}
