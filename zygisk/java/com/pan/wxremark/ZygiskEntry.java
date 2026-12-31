package com.pan.wxremark;

import android.app.Application;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import top.canyie.pine.Pine;
import top.canyie.pine.PineConfig;
import top.canyie.pine.callback.MethodHook;

/** Zygisk 注入入口: native 层在 postAppSpecialize 调用 init(processName) */
public class ZygiskEntry {
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);

    private static void elog(File filesDir, String msg) {
        try {
            java.io.FileWriter fw = new java.io.FileWriter(
                    new File(filesDir, "wxremark_zygisk.log"), true);
            fw.write(new java.util.Date() + " " + msg + "\n");
            fw.close();
        } catch (Throwable ignored) {}
    }

    public static void init(final String processName) {
        if (processName != null && processName.contains(":")) return;
        if (!STARTED.compareAndSet(false, true)) return;
        File filesDir0 = null;
        try {
            final int userId = android.os.Process.myUid() / 100000;
            final String dataDir = "/data/user/" + userId + "/com.tencent.mm";
            final File filesDir = new File(dataDir, "files");
            filesDir0 = filesDir;
            elog(filesDir, "entry init process=" + processName + " userId=" + userId);
            //noinspection ResultOfMethodCallIgnored
            filesDir.mkdirs();
            final File so = new File(filesDir, "libpine_wxremark.so");
            StringBuilder sb = new StringBuilder();
            for (String part : PineLib.PARTS) sb.append(part);
            byte[] bytes = Base64.decode(sb.toString(), Base64.DEFAULT);
            if (!so.exists() || so.length() != bytes.length || so.canWrite()) {
                // Android 禁止加载可写文件 (W^X), 写完必须设只读
                //noinspection ResultOfMethodCallIgnored
                so.setWritable(true);
                FileOutputStream fos = new FileOutputStream(so);
                fos.write(bytes);
                fos.close();
                //noinspection ResultOfMethodCallIgnored
                so.setExecutable(true, false);
                //noinspection ResultOfMethodCallIgnored
                so.setReadOnly();
            }
            PineConfig.libLoader = new Pine.LibLoader() {
                @Override public void loadLib() {
                    System.load(so.getAbsolutePath());
                }
            };
            elog(filesDir, "libpine written size=" + so.length());
            Pine.ensureInitialized();
            elog(filesDir, "pine initialized");
            final PineInstaller installer = new PineInstaller();
            // 等 Application.onCreate 拿到微信 ClassLoader 后再初始化主逻辑
            Method onCreate = Application.class.getDeclaredMethod("onCreate");
            Pine.hook(onCreate, new MethodHook() {
                @Override public void beforeCall(Pine.CallFrame frame) {
                    try {
                        Object app = frame.thisObject;
                        final ClassLoader cl = app.getClass().getClassLoader();
                        // 延迟 3 秒初始化, 避开启动期与 XMY 等模块抢 Hook
                        new android.os.Handler(android.os.Looper.getMainLooper())
                                .postDelayed(new Runnable() {
                            @Override public void run() {
                                MainHook.instance().init("com.tencent.mm",
                                        processName, cl, dataDir, installer,
                                        "zygisk");
                            }
                        }, 3000);
                    } catch (Throwable ignored) {}
                }
            });
            elog(filesDir, "Application.onCreate hooked");
        } catch (Throwable t) {
            if (filesDir0 != null) {
                java.io.StringWriter sw = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(sw));
                elog(filesDir0, "entry err: " + sw);
            }
        }
    }
}
