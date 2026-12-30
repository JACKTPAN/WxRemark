package com.pan.wxremark;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

/**
 * 模块 App 与微信进程之间的辅助通信通道 (1.4 起降为辅助)。
 * 按钮在模块进程写指令到 SharedPreferences: 日期开关 (mode=add/remove +
 * commandId) 与月份标签开关 (labelMode=on/off + labelCommandId) 相互独立;
 * 微信进程内的 Hook 通过 ContentResolver 轮询本 Provider 读取指令并执行,
 * 执行完通过 call("report") 回报处理数量 (辅助)。1.4 主通道是 root
 * 文件触发, 界面状态改读微信 files/wxremark.log 解析, 不依赖本回报:
 * 模块 App 被强停/冻结时本 Provider 不可用, 微信侧会报
 * Unknown authority com.pan.wxremark.provider, 文件通道不受影响。
 * 不需要存储权限/root。仅允许本 App 与微信 (com.tencent.mm*) 调用。
 */
public class CommandProvider extends ContentProvider {
    public static final String AUTHORITY = "com.pan.wxremark.provider";
    public static final String PREFS = "wxremark_state";

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private boolean callerAllowed() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid()) return true;
        try {
            String[] pkgs = getContext().getPackageManager().getPackagesForUid(uid);
            if (pkgs != null) {
                for (String p : pkgs) {
                    if (p != null && p.startsWith("com.tencent.mm")) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        MatrixCursor c = new MatrixCursor(new String[]{
                "mode", "commandId", "commandTime",
                "labelMode", "labelCommandId", "labelCommandTime"});
        if (!callerAllowed()) return c;
        SharedPreferences sp = prefs(getContext());
        c.addRow(new Object[]{
                sp.getString("mode", "add"),
                sp.getLong("commandId", 0L),
                sp.getLong("commandTime", 0L),
                sp.getString("labelMode", "off"),
                sp.getLong("labelCommandId", 0L),
                sp.getLong("labelCommandTime", 0L)});
        return c;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        if (!callerAllowed()) return out;
        SharedPreferences sp = prefs(getContext());
        if ("report".equals(method) && extras != null) {
            String action = extras.getString("action", "");
            SharedPreferences.Editor ed = sp.edit();
            // 日期与月份标签是独立开关, 执行回报分开存, 不互相覆盖
            if (action != null && action.startsWith("label")) {
                ed.putString("lastLabelAction", action)
                        .putInt("lastLabelCount", extras.getInt("count", -1))
                        .putString("lastLabelDetail", extras.getString("detail", ""))
                        .putLong("lastLabelTime", System.currentTimeMillis());
            } else {
                ed.putString("lastAction", action)
                        .putInt("lastCount", extras.getInt("count", -1))
                        .putString("lastDetail", extras.getString("detail", ""))
                        .putLong("lastTime", System.currentTimeMillis());
            }
            ed.apply();
            out.putBoolean("ok", true);
        }
        return out;
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
