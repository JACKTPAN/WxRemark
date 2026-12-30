package com.pan.wxremark;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.view.View;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 模块设置界面 (2.0 无 root 版): 四个大按钮 + 当前状态。
 * 2.0: 按月份分标签时另建「无日期后缀」分组。
 * 指令: 点按钮直接发广播 com.pan.wxremark.COMMAND 给本空间微信
 * (setPackage com.tencent.mm), 微信进程 Hook 注册的接收器收到执行;
 * 全程不用 su, 不弹 root 授权。执行结果: 微信进程广播回发
 * com.pan.wxremark.RESULT, 本界面动态注册接收器显示最近结果;
 * ContentProvider 保留辅助。分身: 无 root 时广播只能到本空间微信,
 * 分身空间需各装一份模块 App, 在分身里点按钮管分身微信。
 */
public class MainActivity extends Activity {
    private TextView statusView;
    private BroadcastReceiver resultReceiver;
    private final Handler handler = new Handler();
    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refreshStatus();
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("微信好友日期备注 v2.0（无 root）");
        title.setTextSize(22);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("适配微信 8.0.81 · 按官方添加时间 (rcontact.createTime)");
        sub.setTextSize(13);
        sub.setPadding(0, dp(4), 0, dp(16));
        root.addView(sub);

        statusView = new TextView(this);
        statusView.setTextSize(16);
        statusView.setPadding(dp(14), dp(14), dp(14), dp(14));
        statusView.setBackgroundColor(Color.rgb(238, 242, 245));
        root.addView(statusView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        Button addBtn = bigButton("添加日期");
        addBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendCommand("add"); }
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(72));
        bp.topMargin = dp(20);
        root.addView(addBtn, bp);

        TextView addNote = note("给全部好友备注加上添加日期后缀（名字 YYYY-MM-DD），"
                + "并开启自动扫描，新好友以后自动补上。");
        root.addView(addNote);

        Button removeBtn = bigButton("删除日期");
        removeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendCommand("remove"); }
        });
        LinearLayout.LayoutParams bp2 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(72));
        bp2.topMargin = dp(12);
        root.addView(removeBtn, bp2);

        TextView removeNote = note("只去掉备注末尾的日期后缀，备注名字原样保留；"
                + "同时停用添加。微信同步可能把部分日期恢复回来，每分钟"
                + "自动检查再删，等一分钟后抽查。注意：删除模式下手动改备注"
                + "若带日期后缀也会被清除。想恢复再点「添加日期」。");
        root.addView(removeNote);

        Button labelBtn = bigButton("按月份分标签");
        labelBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendLabelCommand(true); }
        });
        LinearLayout.LayoutParams bp3 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(72));
        bp3.topMargin = dp(20);
        root.addView(labelBtn, bp3);

        TextView labelNote = note("按添加年月自动建标签（如 2026-04）并把好友分进去，"
                + "精确到月份；另外再建一个「无日期后缀」标签，备注没有"
                + " YYYY-MM-DD 日期后缀的好友单独分进去（加了日期自动移出，"
                + "删了日期自动移入，每分钟守护同步）。原有标签不动，"
                + "新好友以后自动分。微信同步会删掉本地标签，每分钟自动"
                + "检查重建，标签页偶尔短暂消失属正常，等一分钟或重开微信。");
        root.addView(labelNote);

        Button removeLabelBtn = bigButton("删除月份标签");
        removeLabelBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendLabelCommand(false); }
        });
        LinearLayout.LayoutParams bp4 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(72));
        bp4.topMargin = dp(12);
        root.addView(removeLabelBtn, bp4);

        TextView removeLabelNote = note("只删本模块建的月份标签（名字形如 2026-04）"
                + "和「无日期后缀」标签，从好友身上摘掉并删除标签，"
                + "你原有的标签不碰；同时停用自动分标签。");
        root.addView(removeLabelNote);

        TextView help = note("\n使用说明（1.9 无 root）：\n"
                + "· 本版本全程不用 root，不会弹 root 授权。点按钮直接"
                + "广播指令给本空间的微信，微信执行完广播回报结果，"
                + "显示在界面顶部。\n"
                + "· LSPosed 里主空间和分身空间都启用本模块（已双开的"
                + "保持双开即可，作用域不用再改）。\n"
                + "· 分身微信：在分身空间里也装一份本模块 App，打开"
                + "分身里的模块 App 点按钮，管分身微信；主空间点按钮"
                + "只管主微信，两个空间各点各的。\n"
                + "· 点按钮前先打开一次对应空间的微信（让模块捕获"
                + "数据库并注册接收器），点完等5秒，强停微信重开看"
                + "效果（备注在通讯录看，月份标签在通讯录 → 标签看）。\n"
                + "· 「无日期后缀」标签收备注没有 YYYY-MM-DD 后缀的"
                + "好友，与月份标签一起开关；备注改动后每分钟守护"
                + "自动增减成员。\n"
                + "· 这是本地修改微信数据库，不同步服务器/其他设备；"
                + "本地建的月份标签也不同步，可能被服务器标签同步覆盖，"
                + "守护会每分钟自动重建。\n"
                + "· 改之前都会备份，日志在各微信 files/wxremark.log。\n"
                + "· 若点按钮没反应：确认微信已打开、LSPosed 已启用"
                + "本模块并勾选微信、给本 App 开自启动关电池优化、"
                + "别强行停止/冻结本 App 和微信。");
        help.setPadding(0, dp(16), 0, 0);
        root.addView(help);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
        refreshStatus();
    }

    private Button bigButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(20);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private TextView note(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setPadding(0, dp(6), 0, 0);
        return tv;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerResultReceiver();
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresher);
        if (resultReceiver != null) {
            try { unregisterReceiver(resultReceiver); } catch (Throwable ignored) {}
            resultReceiver = null;
        }
    }

    /** 1.9: 接收微信进程执行结果广播并存 prefs 显示 */
    private void registerResultReceiver() {
        if (resultReceiver != null) return;
        resultReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (intent == null) return;
                String action = intent.getStringExtra("action");
                int count = intent.getIntExtra("count", -1);
                String detail = intent.getStringExtra("detail");
                long ts = intent.getLongExtra("ts", System.currentTimeMillis());
                CommandProvider.prefs(MainActivity.this).edit()
                        .putString("resultAction", action == null ? "" : action)
                        .putInt("resultCount", count)
                        .putString("resultDetail", detail == null ? "" : detail)
                        .putLong("resultTime", ts)
                        .apply();
                refreshStatus();
            }
        };
        IntentFilter filter = new IntentFilter("com.pan.wxremark.RESULT");
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(resultReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(resultReceiver, filter);
            }
        } catch (Throwable t) {
            resultReceiver = null;
        }
    }

    private void refreshStatus() {
        if (statusView == null) return;
        SharedPreferences sp = CommandProvider.prefs(this);
        String mode = sp.getString("mode", "add");
        long cmdTime = sp.getLong("commandTime", 0L);
        String labelMode = sp.getString("labelMode", "off");
        long labelCmdTime = sp.getLong("labelCommandTime", 0L);
        StringBuilder sb = new StringBuilder();
        sb.append("日期备注：").append("remove".equals(mode)
                ? "已删除日期 / 已停用添加" : "已启用添加日期");
        sb.append("\n月份标签：").append("on".equals(labelMode)
                ? "已启用按月份分标签 + 无日期后缀分组" : "未启用 / 已删除月份标签");
        long lastCmd = Math.max(cmdTime, labelCmdTime);
        if (lastCmd > 0) sb.append("\n上次点按钮：").append(fmt(lastCmd));
        // 1.9: 最近执行结果来自微信进程 RESULT 广播回报 (prefs)
        String ra = sp.getString("resultAction", "");
        long rt = sp.getLong("resultTime", 0L);
        if (ra != null && !ra.isEmpty() && rt > 0) {
            sb.append("\n最近执行结果：").append(fmt(rt)).append(" ")
                    .append(actionName(ra)).append(" 处理 ")
                    .append(sp.getInt("resultCount", -1)).append(" 个");
            String rd = sp.getString("resultDetail", "");
            if (rd != null && !rd.isEmpty()) sb.append("（").append(rd).append("）");
        } else {
            sb.append("\n最近执行结果：暂无回报。先打开本空间微信，"
                    + "再点按钮等5秒（分身请在分身里打开模块 App 点）");
        }
    }

    private String actionName(String a) {
        if ("add".equals(a)) return "添加日期";
        if ("remove".equals(a)) return "删除日期";
        if ("label_add".equals(a)) return "按月份分标签";
        if ("label_remove".equals(a)) return "删除月份标签";
        return a;
    }

    private String fmt(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ms));
    }

    private void sendCommand(final String mode) {
        long now = System.currentTimeMillis();
        CommandProvider.prefs(this).edit()
                .putString("mode", mode)
                .putLong("commandId", now)
                .putLong("commandTime", now)
                .apply();
        refreshStatus();
        sendBroadcastCommand(mode, now);
        Toast.makeText(this, ("remove".equals(mode) ? "删除日期" : "添加日期")
                        + "指令已发给本空间微信，打开微信等5秒"
                        + "（分身请在分身里点）",
                Toast.LENGTH_LONG).show();
    }

    private void sendLabelCommand(final boolean on) {
        long now = System.currentTimeMillis();
        // 与日期开关独立: 只写 label* 键, 不动 mode/commandId
        CommandProvider.prefs(this).edit()
                .putString("labelMode", on ? "on" : "off")
                .putLong("labelCommandId", now)
                .putLong("labelCommandTime", now)
                .apply();
        refreshStatus();
        final String action = on ? "label_add" : "label_remove";
        sendBroadcastCommand(action, now);
        Toast.makeText(this, (on ? "按月份分标签" : "删除月份标签")
                        + "指令已发给本空间微信，打开微信等5秒"
                        + "（分身请在分身里点）",
                Toast.LENGTH_LONG).show();
    }

    /** 1.9 广播主通道: 直发本空间微信, 无 root; 分身各装 App 各发各的 */
    private void sendBroadcastCommand(String action, long ts) {
        try {
            Intent intent = new Intent("com.pan.wxremark.COMMAND");
            intent.setPackage("com.tencent.mm");
            intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            intent.putExtra("action", action);
            intent.putExtra("ts", ts);
            sendBroadcast(intent);
        } catch (Throwable ignored) {}
    }

}
