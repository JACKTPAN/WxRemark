package com.pan.wxremark;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import top.canyie.pine.Pine;
import top.canyie.pine.callback.MethodHook;

/** Zygisk 注入版 Hook 安装器: 基于 Pine (ART 方法替换) */
class PineInstaller implements MainHook.HookInstaller {
    @Override public String name() { return "zygisk-pine"; }

    private MethodHook wrap(final MainHook.HookCallback cb) {
        return new MethodHook() {
            @Override public void beforeCall(Pine.CallFrame frame) {
                MainHook.HookParam p = new MainHook.HookParam();
                p.thisObject = frame.thisObject;
                p.args = frame.args;
                frame.args = p.args;
                try {
                    if (cb.before(p)) {
                        frame.setResult(null);
                    }
                } catch (Throwable ignored) {}
                // args 数组可能被回调替换/修改, 同步回去
                frame.args = p.args;
            }
            @Override public void afterCall(Pine.CallFrame frame) {
                MainHook.HookParam p = new MainHook.HookParam();
                p.thisObject = frame.thisObject;
                p.args = frame.args;
                try {
                    cb.after(p, frame.getResult());
                } catch (Throwable ignored) {}
            }
        };
    }

    @Override public int hookAll(Class<?> clazz, String methodName,
                                 MainHook.HookCallback cb) {
        int n = 0;
        for (Method m : clazz.getDeclaredMethods()) {
            if (!m.getName().equals(methodName)) continue;
            if (Modifier.isAbstract(m.getModifiers())
                    || Modifier.isNative(m.getModifiers())) continue;
            try {
                m.setAccessible(true);
                Pine.hook(m, wrap(cb));
                n++;
            } catch (Throwable ignored) {}
        }
        return n;
    }

    @Override public int hookConstructors(Class<?> clazz,
                                          MainHook.HookCallback cb) {
        int n = 0;
        for (Constructor<?> c : clazz.getDeclaredConstructors()) {
            try {
                c.setAccessible(true);
                Pine.hook(c, wrap(cb));
                n++;
            } catch (Throwable ignored) {}
        }
        return n;
    }
}
