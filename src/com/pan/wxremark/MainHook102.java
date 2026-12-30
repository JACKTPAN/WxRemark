package com.pan.wxremark;

import android.content.pm.ApplicationInfo;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * libxposed API 102 入口 (META-INF/xposed/java_init.list)。
 * 2.2: 三个生命周期回调都尝试 init (onModuleLoaded 只记早期日志,
 * onPackageLoaded 用 defaultClassLoader, onPackageReady 用正式
 * ClassLoader), MainHook.init 防重复但允许后续回调重试 hook。
 * 本类与核心 MainHook 都不引用 legacy de.robv 类。
 */
public class MainHook102 extends XposedModule {

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            String proc = param != null ? param.getProcessName() : null;
            log(android.util.Log.INFO, "WxRemark",
                    "api102 onModuleLoaded process=" + proc
                            + " uid=" + android.os.Process.myUid());
            if (proc != null && proc.startsWith("com.tencent.mm")) {
                // 此时尚无包 ClassLoader/dataDir, 先落早期日志证明注入
                MainHook.instance().init("com.tencent.mm", proc, null, null,
                        new Api102Installer(this), "api102-onModuleLoaded");
            }
        } catch (Throwable t) {
            try { log(android.util.Log.ERROR, "WxRemark", "onModuleLoaded err", t); }
            catch (Throwable ignored) {}
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        try {
            String pkg = param.getPackageName();
            if (pkg == null || !pkg.startsWith("com.tencent.mm")) return;
            ApplicationInfo ai = param.getApplicationInfo();
            MainHook.instance().init(pkg, currentProcessName(),
                    param.getDefaultClassLoader(),
                    ai != null ? ai.dataDir : null,
                    new Api102Installer(this), "api102-onPackageLoaded");
        } catch (Throwable t) {
            try { log(android.util.Log.ERROR, "WxRemark", "onPackageLoaded err", t); }
            catch (Throwable ignored) {}
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        try {
            String pkg = param.getPackageName();
            if (pkg == null || !pkg.startsWith("com.tencent.mm")) return;
            ApplicationInfo ai = param.getApplicationInfo();
            MainHook.instance().init(pkg, currentProcessName(),
                    param.getClassLoader(),
                    ai != null ? ai.dataDir : null,
                    new Api102Installer(this), "api102-onPackageReady");
        } catch (Throwable t) {
            try { log(android.util.Log.ERROR, "WxRemark", "onPackageReady err", t); }
            catch (Throwable ignored) {}
        }
    }

    private static String currentProcessName() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object name = at.getMethod("currentProcessName").invoke(null);
            if (name != null) return String.valueOf(name);
        } catch (Throwable ignored) {}
        try {
            java.io.FileInputStream in =
                    new java.io.FileInputStream("/proc/self/cmdline");
            byte[] buf = new byte[256];
            int n = in.read(buf);
            in.close();
            if (n > 0) return new String(buf, 0, n, "UTF-8").split("\0")[0];
        } catch (Throwable ignored) {}
        return null;
    }

    /** API 102 安装器: 枚举同名声明方法逐个 hook */
    static class Api102Installer implements MainHook.HookInstaller {
        private final XposedInterface xi;
        Api102Installer(XposedInterface xi) { this.xi = xi; }
        @Override public String name() { return "api102"; }
        @Override public int hookAll(Class<?> clazz, String methodName,
                                     final MainHook.HookCallback cb) {
            int n = 0;
            for (Method m : clazz.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)) continue;
                hookOne(m, cb);
                n++;
            }
            return n;
        }
        @Override public int hookConstructors(Class<?> clazz,
                                              final MainHook.HookCallback cb) {
            int n = 0;
            for (Constructor<?> c : clazz.getDeclaredConstructors()) {
                hookOne(c, cb);
                n++;
            }
            return n;
        }
        private void hookOne(Executable exec, final MainHook.HookCallback cb) {
            // 2.9: API102 必须显式 deoptimize, 否则已被 ART 编译/内联的
            // app 方法调用会绕过 Hook (998 日志: 框架类方法能命中,
            // 微信 app 类方法零命中; legacy XposedBridge 会自动处理)
            try { xi.deoptimize(exec); } catch (Throwable ignored) {}
            xi.hook(exec).intercept(new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain)
                        throws Throwable {
                    MainHook.HookParam param = new MainHook.HookParam();
                    param.thisObject = chain.getThisObject();
                    List<Object> args = chain.getArgs();
                    param.args = args == null ? new Object[0]
                            : args.toArray(new Object[args.size()]);
                    boolean blocked = false;
                    try { blocked = cb.before(param); }
                    catch (Throwable ignored) {}
                    if (blocked) return 0;
                    Object result = chain.proceed(param.args);
                    try { cb.after(param, result); }
                    catch (Throwable ignored) {}
                    return result;
                }
            });
        }
    }
}
