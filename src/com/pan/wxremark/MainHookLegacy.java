package com.pan.wxremark;

import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2.2: legacy 入口独立成类 (assets/xposed_init 指向本类)。
 * 核心逻辑 MainHook 不再引用任何 de.robv 类: API 102 注入 (如 998
 * 工作空间) 时框架可能不提供 legacy 类, 核心类引用它们会导致
 * 类加载/验证失败、入口静默死亡且无日志。legacy 框架下本类被加载,
 * API 102 框架下本类永不被引用, 两边互不影响。
 */
public class MainHookLegacy implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (lp == null || lp.packageName == null) return;
        String dataDir = lp.appInfo != null ? lp.appInfo.dataDir : null;
        MainHook.instance().init(lp.packageName, lp.processName,
                lp.classLoader, dataDir, new LegacyInstaller(), "legacy");
    }

    static class LegacyInstaller implements MainHook.HookInstaller {
        @Override public String name() { return "legacy"; }
        @Override public int hookAll(Class<?> clazz, String methodName,
                                     final MainHook.HookCallback cb) {
            Set<XC_MethodHook.Unhook> r = XposedBridge.hookAllMethods(
                    clazz, methodName, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                MainHook.HookParam p = new MainHook.HookParam();
                                p.thisObject = param.thisObject;
                                p.args = param.args;
                                if (cb.before(p)) param.setResult(0);
                                param.args = p.args;
                            } catch (Throwable ignored) {}
                        }
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                MainHook.HookParam p = new MainHook.HookParam();
                                p.thisObject = param.thisObject;
                                p.args = param.args;
                                cb.after(p, param.getResult());
                            } catch (Throwable ignored) {}
                        }
                    });
            return r == null ? 0 : r.size();
        }
        @Override public int hookConstructors(Class<?> clazz,
                                              final MainHook.HookCallback cb) {
            Set<XC_MethodHook.Unhook> r = XposedBridge.hookAllConstructors(
                    clazz, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                MainHook.HookParam p = new MainHook.HookParam();
                                p.thisObject = param.thisObject;
                                p.args = param.args;
                                cb.after(p, param.getResult());
                            } catch (Throwable ignored) {}
                        }
                    });
            return r == null ? 0 : r.size();
        }
    }
}
