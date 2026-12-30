package com.pan.wxremark;

import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.WeakHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * 微信好友日期备注 (LSPosed / Xposed API 82)
 * 适配目标: 微信 8.0.81 (versionCode 3240, 国内/官网构建)。
 * WCDB 类 com.tencent.wcdb.database.SQLiteDatabase.openDatabase 等方法名
 * 在该版本公开资料中仍成立; rcontact(username/nickname/conRemark/type,
 * 好友 type&2=2)、message(talker/createTime 毫秒) 表结构同上。
 * 运行时仍做 PRAGMA 校验与大小写/列名变体容错, 不写死假设。
 *
 * 规则 (Pan 2026-12-30 确认):
 *  - 存量好友全部处理, 新好友在后续周期扫描中处理。
 *  - conRemark 为空  -> "昵称 YYYY-MM-DD"
 *  - conRemark 非空  -> "原备注 YYYY-MM-DD" (在现有名字后面追加)
 *  - 已带日期后缀    -> 不重复追加; 若算出的日期不同则更新后缀日期 (幂等)。
 * 日期来源 (1.1): 微信 8.0.81 朋友资料页官方显示"添加时间"(年月)与来源,
 *  说明服务端有官方添加时间, 但公开资料未确认本地 EnMicroMsg.db 的字段名
 *  (rcontact 零星有 createTime 提及, 不足以写死)。因此:
 *  1) 首次扫描写诊断日志 files/wxremark_schema.log (只记表/列名与整数列
 *     时间戳统计, 不记昵称/微信号等个人内容);
 *  2) 自动探测候选列: rcontact 及联系人相关表中列名含 add/time/create
 *     (排除 update/modify/last 等) 且值像 2011-2027 时间戳、覆盖多数
 *     正常好友的整数列; 唯一可信候选才用它 (年月精度则备注只写 YYYY-MM,
 *     不编造日), 多个候选或无候选则回退 1.0 近似并在日志标明;
 *  3) 回退近似: message 最早消息 createTime 与 FMessage 好友请求时间
 *     取合理最早值; 都没有则跳过。
 *  1.0 已加的日期后缀会被识别并更新为新数据源日期, 不叠加。
 * 这是本地改 EnMicroMsg.db 的 rcontact.conRemark, 不同步服务器/其他设备。
 *
 * 1.2 (Pan 真机日志确认): 官方添加时间字段就是 rcontact.createTime
 *  (微信 8.0.81, 探测 SELECTED, 901/903 命中, 日精度), 写死优先使用,
 *  探测逻辑保留为兜底。新增"只删除日期后缀"功能: 微信 files 目录放
 *  wxremark_remove_date.txt 触发, 只去掉 conRemark 末尾的日期后缀、
 *  名字原样保留; 执行后自动生成 wxremark_disable.txt 停用添加,
 *  避免周期扫描把日期加回来; 删掉停用文件即恢复添加。
 */
public class MainHook {

    private static final String TAG = "WxRemark";
    // 预留开关: true=已有手动备注也追加日期 (当前规格); false=只改空备注
    static final boolean APPEND_TO_EXISTING_REMARK = true;
    // 首次捕获数据库后延迟扫描 (等微信初始化/解密完成), 之后周期复扫处理新好友
    private static final long FIRST_SCAN_DELAY_MS = 20_000L;
    private static final long RESCAN_INTERVAL_MS = 10 * 60_000L;
    // 合理时间下限: 微信 2011 年发布
    private static final long MIN_TIME_MS = 1293840000000L; // 2011-01-01

    // 兼容 1.0 的 YYYY-MM-DD 与 1.1 年月精度 YYYY-MM 后缀, 更新不叠加
    private static final Pattern DATE_SUFFIX =
            Pattern.compile("^(.*?)\\s+(\\d{4})-(\\d{2})(?:-(\\d{2}))?$");
    // 1.3 月份标签名形如 YYYY-MM (只认这种, 删除/纠错时不碰其他标签)
    private static final Pattern MONTH_LABEL =
            Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");
    // 2.0: 月份标签启用时另建「无日期后缀」标签, 收备注没有
    // YYYY-MM-DD 日期后缀的正常好友; 该名字由本模块管理 (同名已有
    // 标签会被复用并同步成员, 删除月份标签时一并删除)。
    static final String NO_DATE_LABEL = "无日期后缀";
    private static final Pattern FULL_DATE_SUFFIX =
            Pattern.compile("^(.*?)\\s+(\\d{4})-(\\d{2})-(\\d{2})$");

    private static final Set<String> SYSTEM_ACCOUNTS = new HashSet<String>();
    static {
        String[] s = {"weixin", "filehelper", "fmessage", "medianote", "newsapp",
                "qqmail", "floatbottle", "lbsapp", "shakeapp", "masssendapp",
                "feedsapp", "voipapp", "officialaccounts", "helper_entry",
                "voicevoipapp", "voiceinputapp", "linkedinplugin", "notifymessage",
                "appbrandcustomerservicemsg", "opencustomerservicemsg",
                "brandsessionholder", "brandservicesessionholder",
                "customerservicemsg", "notification_messages", "mphelper",
                "downloaderapp", "blogapp", "facebookapp", "qqfriend",
                "tmessage", "qmessage", "qqsync", "webwx", "instagramapp"};
        for (String x : s) SYSTEM_ACCOUNTS.add(x);
    }

    private final AtomicBoolean scanScheduled = new AtomicBoolean(false);
    private boolean schemaDumped = false; // 1.1 诊断日志每进程首次扫描写一次
    private volatile WeakReference<Object> dbRef;
    // 1.2 按钮指令: providerMode 由模块界面按钮决定 (add/remove), 默认 add
    private volatile String providerMode = "add";
    private volatile long lastCommandId = Long.MIN_VALUE; // 未从文件加载
    private volatile int lastScanUpdated = -1;
    private volatile int lastRemovedCount = -1;
    // 1.3 月份标签开关 (与日期开关独立): providerLabelMode 由界面按钮决定,
    // 微信 files/wxremark_label_enabled.txt 为本地持久标记 (Provider 不可达时兜底)
    private volatile String providerLabelMode = null; // null=还没从 Provider 读到
    private volatile long lastLabelCommandId = Long.MIN_VALUE;
    private volatile int lastLabelCount = -1;
    private volatile String lastLabelDetail = "";
    private volatile String dbPath;
    private volatile File filesDir;
    // 1.4: Provider 降为辅助通道。模块 App 被强停/冻结时微信侧会报
    // Unknown authority com.pan.wxremark.provider, 这不影响 root 文件触发
    // 主通道; 同类错误只记一次, 不再每次执行都刷 report err。
    private volatile boolean providerQueryErrLogged = false;
    private volatile boolean providerReportErrLogged = false;
    // 1.5 标签守护: Pan 真机日志确认微信服务器标签同步会反复删掉本地
    // 月份标签 (existingLabels 169->32, 重建后又被删), 标签页看不到像
    // 没触发。守护: 月份标签启用时每 60 秒轻量检查月份标签是否齐全,
    // 缺失立即按好友 contactLabelIds 里残留的旧 ID 重建; 另保守拦截
    // 只针对月份/无日期后缀标签行的 ContactLabel 删除 (原有标签删除绝不拦)。
    private static final long LABEL_WATCHDOG_INTERVAL_MS = 60_000L;
    private volatile boolean labelEnabledCache = false; // 拦截热路径用, 避免查文件
    private volatile boolean selfLabelWrite = false;    // 本模块自己删/建标签时放行
    private volatile Set<String> expectedMonths = null; // 好友年月集合 (tag 时更新)
    // 本模块管理的标签 ID (月份标签 + 2.0「无日期后缀」), 守护拦截用
    private final Set<Long> knownManagedLabelIds =
            Collections.newSetFromMap(new ConcurrentHashMap<Long, Boolean>());
    private volatile long knownNoDateLabelId = -1L;
    private volatile long lastBlockedLogAt = 0L;
    private volatile int blockedSinceLog = 0;
    // 1.6 日期守护: Pan 反馈点「删除日期」后有些好友备注日期还在、有些
    // 已删。日志显示 remove-date removed=901 执行过, 但之后扫描仍有少量
    // updated, 说明服务器同步会把部分 conRemark 恢复成带日期版本。
    // 删除模式 (wxremark_disable.txt 在 / providerMode=remove) 时每 60 秒
    // 检查并再删被恢复的后缀; 另保守改写同步写入 rcontact 的 conRemark
    // (只去掉日期后缀, 其他字段照常写, 不整行拦截)。注意: 删除模式下
    // Pan 手动改备注若带 YYYY-MM-DD/YYYY-MM 后缀也会被持续清除。
    private volatile boolean dateRemoveModeCache = false; // 拦截热路径用
    private volatile boolean selfDateWrite = false;       // 本模块写备注时放行
    private volatile long lastDateBlockedLogAt = 0L;
    private volatile int dateBlockedSinceLog = 0;
    // 1.7: Pan 01:36 点「删除日期」触发文件已写入, 但微信侧只有添加扫描、
    // 没有 file trigger: remove。旧 pollCommands 先同步查 Provider 再看
    // 触发文件: 模块 App 被冻结/强停时 binder query 可能长时间挂住,
    // poll 线程(连同守护)一起卡死, 删除指令永远轮不到。1.7 冗余:
    // 文件触发最先查、scanOnce 开头也查、Provider query 独立线程+超时、
    // 守护独立线程、poll 心跳日志便于定位卡在哪。
    private volatile long lastPollHeartbeatAt = 0L;
    private volatile boolean providerTimeoutLogged = false;
    // 1.8: 广播指令主通道。Pan 真机日志: 01:46:08 点删除日期, root 写
    // 触发文件 su test -f 验证成功, 但 01:46:11 poll alive 显示
    // triggers=remove=false, 微信进程看不见 root 写的文件 (SELinux
    // 上下文/属主问题, restorecon 后仍不可见), 随后继续添加扫描。
    // 广播不经文件系统, 绕开这个问题; 文件触发保留兜底 (chcon 参照
    // wxremark.log 上下文)。分身: 模块已在主/分身双开启用, 问题只在
    // 指令通道只到主用户, 按钮侧逐用户 am broadcast --user + 逐目录
    // 写触发文件 (见 MainActivity)。
    static final String COMMAND_ACTION = "com.pan.wxremark.COMMAND";
    // 1.9: 执行结果广播回报给模块 App (无 root, 界面不再读日志文件)
    static final String RESULT_ACTION = "com.pan.wxremark.RESULT";
    private final AtomicBoolean receiverRegistered = new AtomicBoolean(false);
    // 2.3: 待执行指令队列 (多条, 落盘; 旧版单槽位会被后到指令覆盖,
    // 微信进程重启即丢失, 日志里 998 三次重启排队的 add 全没了)
    private final List<String> pendingActions =
            Collections.synchronizedList(new ArrayList<String>());
    private final AtomicBoolean pendingLoadedFromFile = new AtomicBoolean(false);
    private volatile String lastBroadcastKey = "";
    private volatile long lastBroadcastAt = 0L;
    // 2.1: 998 分身不生效修复。双入口 (legacy + libxposed API 102)
    // 共用本类逻辑, 静态标志防同一进程重复注入; 早期日志在数据库捕获
    // 前就写 appInfo.dataDir/files/wxremark.log, 有无文件即可区分
    // "模块没注入" 与 "注入了没捕获库"。
    private static final AtomicBoolean ENTERED = new AtomicBoolean(false);
    private static volatile MainHook INSTANCE;
    private static volatile File earlyFilesDir;
    private final AtomicBoolean wcdbHooked = new AtomicBoolean(false);
    private final AtomicBoolean appHooked = new AtomicBoolean(false);
    private volatile HookInstaller installer;

    /** Hook 安装抽象: legacy 走 XposedBridge, API 102 走 XposedInterface.hook */
    interface HookInstaller {
        int hookAll(Class<?> clazz, String methodName, HookCallback cb);
        int hookConstructors(Class<?> clazz, HookCallback cb);
        String name();
    }
    // 2.3: 已 Hook 过的 ClassLoader (按 identity 去重)。旧版只用一个
    // wcdbHooked 布尔: API102 在 onPackageLoaded 先用 defaultClassLoader
    // Hook 成功后, onPackageReady / Application.onCreate 带来的正式
    // ClassLoader 就被跳过; 若两者加载的是两份 WCDB 类, Hook 挂在
    // 没人调用的那份上, 日志只见 hooked 不见 captured (998 现象)。
    private final Set<ClassLoader> hookedClassLoaders = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<ClassLoader, Boolean>()));
    // 2.3 诊断: 每种方法首次命中、每个被拒候选库只记一行, 不刷屏
    private final Set<String> loggedHookHits =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Set<Object> checkedDbCandidates = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<Object, Boolean>()));
    private final ThreadLocal<Boolean> captureCheckGuard = new ThreadLocal<Boolean>();
    /** 自有 Hook 参数 (2.2: 不引用 legacy XC_MethodHook, API102 注入时
     *  框架可能不提供 de.robv 类, 引用会导致核心类加载失败且无日志) */
    static class HookParam {
        public Object thisObject;
        public Object[] args;
    }
    interface HookCallback {
        /** 返回 true 表示拦截 (结果置 0), 不执行原方法 */
        boolean before(HookParam param);
        void after(HookParam param, Object result);
    }
    static MainHook instance() {
        MainHook h = INSTANCE;
        if (h == null) { h = new MainHook(); INSTANCE = h; }
        return h;
    }

    /** 双入口统一初始化 (legacy / API102 多回调都可调用, 防重复但允许重试) */
    void init(String packageName, String processName, ClassLoader cl,
              String dataDir, HookInstaller inst, String entry) {
        // 早期日志目录多路径兜底 (2.2): dataDir/files、按 uid 推导的
        // /data/user/<id>/... 与 /storage/emulated/<id>/Android/data/...
        addEarlyLogDirs(dataDir);
        log("entry=" + entry + " package=" + packageName
                + " process=" + processName + " dataDir=" + dataDir
                + " uid=" + android.os.Process.myUid()
                + " userId=" + (android.os.Process.myUid() / 100000)
                + " pid=" + android.os.Process.myPid()
                + " cl=" + cl + " installer=" + (inst == null ? null : inst.name()));
        if (packageName == null || !packageName.startsWith("com.tencent.mm")) {
            log("skip non-wechat package " + packageName);
            return;
        }
        if (processName != null && processName.startsWith(packageName + ":")) {
            log("skip sub-process " + processName);
            return;
        }
        if (inst != null) installer = inst;
        boolean first = ENTERED.compareAndSet(false, true);
        if (!first) {
            // 后续回调 (如 onPackageReady 带更好的 ClassLoader) 允许重试
            log("re-entry via " + entry + ": retry hook if not hooked yet");
            if (cl != null) hookWcdb(cl);
            hookApplication(cl);
            return;
        }
        log("loaded in " + packageName + " process=" + processName
                + " installer=" + (inst == null ? null : inst.name())
                + " (target WeChat 8.0.81)");
        hookApplication(cl);
        watchClassLoaders();
        final ClassLoader fcl = cl;
        if (cl == null || hookWcdb(cl) == 0) {
            Thread retry = new Thread(new Runnable() {
                @Override public void run() {
                    for (int i = 0; i < 24; i++) {
                        try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                        if (wcdbHooked.get()) return;
                        ClassLoader c = fcl;
                        try {
                            Class<?> at = Class.forName("android.app.ActivityThread");
                            Object app = at.getMethod("currentApplication").invoke(null);
                            if (app != null) c = app.getClass().getClassLoader();
                        } catch (Throwable ignored) {}
                        if (c != null && hookWcdb(c) > 0) { log("WCDB hook succeeded on retry " + (i + 1)); return; }
                    }
                    log("WARNING: WCDB hook still failing after retries");
                }
            }, "WxRemark-hook-retry");
            retry.setDaemon(true);
            retry.start();
        }
    }

    private static final Set<File> earlyLogDirs =
            Collections.newSetFromMap(new ConcurrentHashMap<File, Boolean>());
    private void addEarlyLogDirs(String dataDir) {
        try {
            int userId = android.os.Process.myUid() / 100000;
            if (dataDir != null) {
                File d = new File(new File(dataDir), "files");
                earlyLogDirs.add(d);
                earlyFilesDir = d;
                if (filesDir == null) filesDir = d;
            }
            earlyLogDirs.add(new File("/data/user/" + userId + "/com.tencent.mm/files"));
            earlyLogDirs.add(new File("/storage/emulated/" + userId
                    + "/Android/data/com.tencent.mm/files"));
            // Application context 可用时再加其 files/external 目录
            try {
                Context ctx = appContext();
                if (ctx != null) {
                    if (ctx.getFilesDir() != null) earlyLogDirs.add(ctx.getFilesDir());
                    File ext = ctx.getExternalFilesDir(null);
                    if (ext != null) earlyLogDirs.add(ext);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** Application.onCreate 后再试: 注册广播接收器 + 重试 WCDB hook */
    private void hookApplication(final ClassLoader cl) {
        if (!appHooked.compareAndSet(false, true)) return;
        try {
            Class<?> appCls = Class.forName("android.app.Application");
            int n = installer.hookAll(appCls, "onCreate", new HookCallback() {
                @Override public boolean before(HookParam param) {
                    return false;
                }
                @Override public void after(HookParam param, Object result) {
                    try {
                        log("Application.onCreate: retry wcdb hook + register receiver");
                        ClassLoader c = cl;
                        if (param.thisObject != null) {
                            c = param.thisObject.getClass().getClassLoader();
                        }
                        hookWcdbForce(c);
                        registerCommandReceiver();
                        loadPendingFromFile();
                        logDbFiles("onCreate");
                        logOpenDbFds("onCreate");
                        logEnvDiag();
                    } catch (Throwable t) { log("app onCreate hook err: " + t); }
                }
            });
            log("hooked Application.onCreate x" + n);
        } catch (Throwable t) {
            log("hook Application.onCreate fail: " + t);
        }
    }

    // ---------- Hook WCDB 捕获 EnMicroMsg.db ----------

    private static final AtomicBoolean clWatchInstalled = new AtomicBoolean(false);
    private static final ThreadLocal<Boolean> inHookWcdb = new ThreadLocal<Boolean>();

    /** 2.10: 监视其它 ClassLoader 加载 WCDB 类。主空间 api102 能靠
     *  wcdb.database.SQLiteDatabase.<init> 捕获, 998 零命中, 怀疑 998
     *  微信用另一个 loader 的类副本开库; 发现就对那个 loader 再装 Hook。 */
    private void watchClassLoaders() {
        if (!clWatchInstalled.compareAndSet(false, true)) return;
        try {
            int n = installer.hookAll(ClassLoader.class, "loadClass",
                    new HookCallback() {
                @Override public boolean before(HookParam param) {
                    try {
                        if (Boolean.TRUE.equals(inHookWcdb.get())) return false;
                        if (param.args == null || param.args.length == 0
                                || !(param.args[0] instanceof String)) return false;
                        String name = (String) param.args[0];
                        if (!name.equals("com.tencent.wcdb.database.SQLiteDatabase")
                                && !name.equals("com.tencent.wcdb.core.Database")
                                && !name.equals("com.tencent.wcdb.compat.SQLiteDatabase")) {
                            return false;
                        }
                        final ClassLoader loader = (ClassLoader) param.thisObject;
                        if (hookedClassLoaders.contains(loader)) return false;
                        log("wcdb class " + name + " loaded by other loader "
                                + loader + " id=" + System.identityHashCode(loader)
                                + ", installing hooks there");
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                            @Override public void run() { hookWcdb(loader); }
                        });
                    } catch (Throwable ignored) {}
                    return false;
                }
                @Override public void after(HookParam param, Object result) {}
            });
            log("classloader watch installed x" + n);
        } catch (Throwable t) {
            log("classloader watch err: " + t);
        }
    }

    private int hookWcdb(ClassLoader cl) {
        if (Boolean.TRUE.equals(inHookWcdb.get())) return 0;
        inHookWcdb.set(Boolean.TRUE);
        try { return hookWcdbInner(cl); }
        finally { inHookWcdb.remove(); }
    }

    private volatile int wcdbClassIdentity = 0;

    /** 2.12: Application.onCreate 时复查 WCDB 类 identity。998 有 tinker
     *  热补丁 (主空间/999 无), 补丁 dex 可能在我们早期 Hook 之后才插入,
     *  之后定义的 WCDB 类是另一份; identity 变了就重新 Hook。 */
    private void hookWcdbForce(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName(
                    "com.tencent.wcdb.database.SQLiteDatabase", false, cl);
            int id = System.identityHashCode(cls);
            log("hookWcdbForce wcdbClassId=" + id
                    + " firstId=" + wcdbClassIdentity
                    + " loader=" + cls.getClassLoader());
            if (id != wcdbClassIdentity) {
                hookedClassLoaders.remove(cl);
                hookWcdb(cl);
            }
        } catch (Throwable t) {
            log("hookWcdbForce err: " + t);
            hookWcdb(cl);
        }
    }

    private int hookWcdbInner(ClassLoader cl) {
        if (installer == null) return 0;
        try {
            Class<?> cls = Class.forName(
                    "com.tencent.wcdb.database.SQLiteDatabase", false, cl);
            int id = System.identityHashCode(cls);
            if (wcdbClassIdentity == 0) wcdbClassIdentity = id;
            log("hookWcdb wcdbClassId=" + id + " loader=" + cls.getClassLoader());
        } catch (Throwable ignored) {}
        if (cl != null && hookedClassLoaders.contains(cl)) return 1;
        String[] dbClasses = {
                "com.tencent.wcdb.database.SQLiteDatabase",
                "com.tencent.wcdb.database.SQLiteOpenHelper",
                // 2.4: 998 日志 40 个 WCDB 方法零命中, 扩候选类排查
                // 微信是否走了 compat / 系统 SQLite / 其他封装层
                "com.tencent.wcdb.compat.SQLiteDatabase",
                "com.tencent.wcdb.compat.SQLiteOpenHelper",
                "android.database.sqlite.SQLiteDatabase",
                "android.database.sqlite.SQLiteOpenHelper",
                // 2.8: 新版 WCDB 核心 API (998 日志确认微信走这层,
                // 老 compat SQLiteDatabase 零调用)
                "com.tencent.wcdb.core.Database",
                "com.tencent.wcdb.core.Handle",
        };
        String[] methods = {"openDatabase", "openOrCreateDatabase",
                "getWritableDatabase", "getReadableDatabase", "create",
                // 兜底: 若打开时机错过, 任意写库操作也能捕获实例 (thisObject)
                "insertWithOnConflict", "updateWithOnConflict", "execSQL",
                // 1.5: 拦截服务器同步删除本地月份标签 (见 beforeHookedMethod)
                "delete", "deleteWithOnConflict",
                // 1.6: 删除模式下改写同步写入的 conRemark 日期后缀
                "update", "insert", "replace",
                // 2.3: 打开时机错过时的读/事务兜底捕获 (thisObject 即实例)。
                // 旧版只有写操作兜底, 微信若只读不写就永远捕获不到。
                "rawQuery", "query", "compileStatement",
                "beginTransaction", "beginTransactionWithListener",
                // 2.8 core.Database / Handle 捕获入口
                "getHandle", "getDatabase", "isOpened"};
        int hooked = 0;
        for (String cn : dbClasses) {
            Class<?> clazz = null;
            try { clazz = Class.forName(cn, false, cl); } catch (Throwable t) { log("findClass fail " + cn + ": " + t); }
            if (clazz == null) { log("class not found: " + cn); continue; }
            log("db class found: " + cn + " classId="
                    + System.identityHashCode(clazz)
                    + " loader=" + clazz.getClassLoader()
                    + " loaderId=" + System.identityHashCode(clazz.getClassLoader()));
            for (String m : methods) {
                try {
                    final String methodName = m;
                    int n = installer.hookAll(clazz, m, new HookCallback() {
                        @Override public boolean before(HookParam param) {
                            if (loggedHookHits.add("before:" + methodName + ":"
                                    + (param.thisObject == null ? "static"
                                       : param.thisObject.getClass().getName()))) {
                                log("wcdb before hit method=" + methodName
                                        + " this=" + (param.thisObject == null
                                                ? "static"
                                                : param.thisObject.getClass().getName()));
                            }
                            // 1.5 保守拦截: 只拦"目标全部是月份标签"的
                            // ContactLabel 删除; 其余一律放行, 靠守护恢复。
                            try {
                                if (shouldBlockLabelDelete(methodName, param)) return true;
                                rewriteDateSuffixWrite(methodName, param);
                            } catch (Throwable ignored) {}
                            return false;
                        }
                        @Override public void after(HookParam param,
                                                    Object result) {
                            try {
                                Object cand = null;
                                if (result != null && isDbCandidate(result)) {
                                    cand = result;
                                } else if (param.thisObject != null
                                        && isDbCandidate(param.thisObject)) {
                                    cand = param.thisObject;
                                }
                                if (cand != null) onDbOpened(cand, methodName);
                            } catch (Throwable t) { log("onDbOpened err: " + t); }
                        }
                    });
                    if (n > 0) {
                        hooked += n;
                        log("hooked " + cn + "." + m + " x" + n);
                    }
                } catch (Throwable t) {
                    log("hook fail " + cn + "." + m + ": " + t);
                }
            }
        }
        // 2.3: 构造器兜底。openDatabase 等静态入口若被微信内部路径
        // 绕过, 实例构造时仍能拿到 thisObject (路径此时通常已写入)。
        try {
            int n = 0;
            for (String ctorCls : new String[]{
                    "com.tencent.wcdb.database.SQLiteDatabase",
                    "com.tencent.wcdb.core.Database"}) {
            Class<?> dbCls = Class.forName(ctorCls, false, cl);
            n += installer.hookConstructors(dbCls, new HookCallback() {
                @Override public boolean before(HookParam param) { return false; }
                @Override public void after(HookParam param, Object result) {
                    try {
                        if (param.thisObject != null) {
                            onDbOpened(param.thisObject, "<init>");
                        }
                    } catch (Throwable t) { log("onDbOpened <init> err: " + t); }
                }
            });
            }
            if (n > 0) {
                hooked += n;
                log("hooked SQLiteDatabase/core.Database <init> x" + n);
            }
        } catch (Throwable t) {
            log("hook constructors fail: " + t);
        }
        if (hooked > 0) {
            wcdbHooked.set(true);
            if (cl != null) hookedClassLoaders.add(cl);
            log("hookWcdb done cl=" + cl + " clId="
                    + System.identityHashCode(cl) + " hooked=" + hooked);
        }
        if (hooked == 0) {
            log("WARNING: no WCDB method hooked; WeChat version may have changed "
                    + "WCDB class/method names, module will not capture database.");
        }
        return hooked;
    }

    private boolean isDbCandidate(Object o) {
        String n = o.getClass().getName();
        return n.contains("SQLiteDatabase")
                || n.equals("com.tencent.wcdb.core.Database");
    }

    private volatile WeakReference<Object> coreDbRef;

    /** 2.8: core.Database 适配器, 把新版 WCDB 核心 API 包装成
     *  本模块一直用的 rawQuery/execSQL/事务接口。 */
    class CoreDbAdapter {
        final Object coreDb;
        final String path;
        Object txHandle;
        boolean txSuccessful;
        CoreDbAdapter(Object coreDb, String path) {
            this.coreDb = coreDb;
            this.path = path;
        }
        public String getPath() { return path; }
        public boolean isOpen() {
            try {
                Object r = invoke(coreDb, "isOpened");
                return r == null || Boolean.TRUE.equals(r);
            } catch (Throwable t) { return true; }
        }
        private Object newHandle() throws Exception {
            return txHandle != null ? txHandle : invoke(coreDb, "getHandle");
        }
        private void bindArgs(Object stmt, Object[] args) throws Exception {
            if (args == null) return;
            for (int i = 0; i < args.length; i++) {
                Object a = args[i];
                int idx = i + 1;
                if (a == null) invoke(stmt, "bindNull", idx);
                else if (a instanceof byte[]) invoke(stmt, "bindBLOB", a, idx);
                else if (a instanceof Double || a instanceof Float)
                    invoke(stmt, "bindDouble", ((Number) a).doubleValue(), idx);
                else if (a instanceof Number)
                    invoke(stmt, "bindInteger", ((Number) a).longValue(), idx);
                else invoke(stmt, "bindText", String.valueOf(a), idx);
            }
        }
        public Cursor rawQuery(String sql, String[] args) throws Exception {
            Object handle = newHandle();
            Object stmt = null;
            try {
                stmt = invoke(handle, "prepareNewStatement", sql);
                bindArgs(stmt, args);
                int cols = ((Number) invoke(stmt, "getColumnCount")).intValue();
                String[] names = new String[cols];
                for (int i = 0; i < cols; i++) {
                    Object n = invoke(stmt, "getColumnName", i);
                    names[i] = n == null ? ("col" + i) : String.valueOf(n);
                }
                android.database.MatrixCursor cur =
                        new android.database.MatrixCursor(names);
                invoke(stmt, "step");
                while (!Boolean.TRUE.equals(invoke(stmt, "isDone"))) {
                    Object[] row = new Object[cols];
                    for (int i = 0; i < cols; i++) {
                        row[i] = invoke(stmt, "getText", i);
                    }
                    cur.addRow(row);
                    invoke(stmt, "step");
                }
                return cur;
            } finally {
                if (stmt != null) {
                    try { invoke(stmt, "finalizeStatement"); } catch (Throwable ignored) {}
                }
                if (txHandle == null && handle != null) {
                    try { invoke(handle, "close"); } catch (Throwable ignored) {}
                }
            }
        }
        public void execSQL(String sql, Object[] args) throws Exception {
            Object handle = newHandle();
            Object stmt = null;
            try {
                stmt = invoke(handle, "prepareNewStatement", sql);
                bindArgs(stmt, args);
                invoke(stmt, "step");
            } finally {
                if (stmt != null) {
                    try { invoke(stmt, "finalizeStatement"); } catch (Throwable ignored) {}
                }
                if (txHandle == null && handle != null) {
                    try { invoke(handle, "close"); } catch (Throwable ignored) {}
                }
            }
        }
        public void beginTransaction() throws Exception {
            txHandle = invoke(coreDb, "getHandle");
            txSuccessful = false;
            execSQL("BEGIN", null);
        }
        public void setTransactionSuccessful() { txSuccessful = true; }
        public void endTransaction() throws Exception {
            try {
                execSQL(txSuccessful ? "COMMIT" : "ROLLBACK", null);
            } finally {
                Object h = txHandle;
                txHandle = null;
                if (h != null) {
                    try { invoke(h, "close"); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void onDbOpened(Object db, String source) {
        if (db == null) return;
        // 本模块自己查表/写库触发的回调直接放行, 防递归
        if (Boolean.TRUE.equals(captureCheckGuard.get())) return;
        Object cur = dbRef == null ? null : dbRef.get();
        if (cur == db) return; // 已捕获同一实例: 热路径零开销
        if (coreDbRef != null && coreDbRef.get() == db) return;
        if (checkedDbCandidates.contains(db)) return; // 已判定非目标库
        String path = null;
        try {
            Object p = invoke(db, "getPath");
            if (p != null) path = String.valueOf(p);
        } catch (Throwable t) {
            if (loggedHookHits.add("getPathErr:" + t.getClass().getName())) {
                log("db candidate getPath err source=" + source + " err=" + t);
            }
        }
        if (loggedHookHits.add("hit:" + source)) {
            log("wcdb hit method=" + source + " candidate="
                    + db.getClass().getName() + " path=" + path);
        }
        if (path != null && path.toLowerCase(Locale.US).contains("enmicromsg.db")) {
            captureDb(db, path, source);
            return;
        }
        // 路径对不上时只查一次表结构兜底: 有 rcontact 的就是目标库
        // (998 下路径形态/库名与主空间不同也不能漏)。path 为空多半是
        // 构造器早期, 不标记已查, 等后续方法调用再判。
        if (path == null) return;
        // 1.9: 路径明确是其它库 (VoIPDB/UnEncryptNewBiz 等) 直接跳过,
        // 不再查表兜底。兜底查询在每个库构造时同步执行, 会拖慢/卡死
        // 微信启动 (Zygisk/Pine 下尤其明显)。只有路径含 micromsg
        // 但库名不同才查表。
        if (!path.toLowerCase(Locale.US).contains("micromsg")) {
            checkedDbCandidates.add(db);
            return;
        }
        if (!checkedDbCandidates.add(db)) return;
        log("db candidate rejected source=" + source + " path=" + path
                + " (checking rcontact fallback)");
        Object probe = db.getClass().getName()
                .equals("com.tencent.wcdb.core.Database")
                ? new CoreDbAdapter(db, path) : db;
        if (hasRcontactTable(probe)) {
            log("db candidate accepted via rcontact fallback path=" + path);
            captureDb(db, path, source + "/rcontact");
        }
    }

    private boolean hasRcontactTable(Object db) {
        Cursor c = null;
        captureCheckGuard.set(Boolean.TRUE);
        try {
            Object r = invoke(db, "rawQuery",
                    "SELECT name FROM sqlite_master WHERE type='table' AND name='rcontact'",
                    (Object) new String[0]);
            c = (Cursor) r;
            return c != null && c.moveToFirst();
        } catch (Throwable t) {
            log("rcontact fallback check err: " + t);
            return false;
        } finally {
            captureCheckGuard.remove();
            closeQuiet(c);
        }
    }

    private void captureDb(Object db, String path, String source) {
        if (db.getClass().getName().equals("com.tencent.wcdb.core.Database")) {
            coreDbRef = new WeakReference<Object>(db);
            db = new CoreDbAdapter(db, path);
            log("captured via core.Database adapter source=" + source);
        }
        boolean first = (dbRef == null || dbRef.get() != db);
        dbRef = new WeakReference<Object>(db);
        dbPath = path;
        File derived = deriveFilesDir(path);
        if (derived != null) filesDir = derived;
        if (first) log("captured EnMicroMsg.db: " + path
                + " source=" + source + " filesDir=" + filesDir);
        // 进程重启后按本地停用标记恢复删除模式 (守护/拦截热路径缓存)
        if (filesDir != null
                && new File(filesDir, "wxremark_disable.txt").exists()) {
            dateRemoveModeCache = true;
            if (!"remove".equals(providerMode)) providerMode = "remove";
        }
        registerCommandReceiver();
        drainPendingActions(db);
        scheduleScans();
    }

    // ---------- 2.3 待执行指令队列 (落盘, 进程重启不丢) ----------

    private File pendingFile() {
        File dir = filesDir != null ? filesDir : earlyFilesDir;
        return dir == null ? null : new File(dir, "wxremark_pending.txt");
    }

    private void queuePendingAction(String action) {
        pendingActions.add(action);
        try {
            File f = pendingFile();
            if (f != null) {
                if (f.getParentFile() != null) f.getParentFile().mkdirs();
                FileOutputStream out = new FileOutputStream(f, true);
                out.write((action + "\n").getBytes("UTF-8"));
                out.close();
            }
        } catch (Throwable t) { log("save pending err: " + t); }
        log("broadcast queued until db captured: action=" + action
                + " queue=" + pendingActions.size());
    }

    private void loadPendingFromFile() {
        if (!pendingLoadedFromFile.compareAndSet(false, true)) return;
        try {
            File f = pendingFile();
            if (f == null || !f.exists()) return;
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), "UTF-8"));
            String line;
            int n = 0;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty()) { pendingActions.add(line); n++; }
            }
            br.close();
            if (n > 0) log("loaded pending actions from file: n=" + n);
        } catch (Throwable t) { log("load pending err: " + t); }
    }

    private void drainPendingActions(final Object db) {
        loadPendingFromFile();
        final List<String> todo = new ArrayList<String>();
        synchronized (pendingActions) {
            todo.addAll(pendingActions);
            pendingActions.clear();
        }
        // 先清落盘队列再执行: 指令本身幂等, 宁可至多一次也不重复刷
        try {
            File f = pendingFile();
            if (f != null && f.exists()) f.delete();
        } catch (Throwable ignored) {}
        if (todo.isEmpty()) return;
        log("executing queued actions: " + todo);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                for (String act : todo) executeAction(db, act);
            }
        }, "WxRemark-broadcast-pending");
        t.setDaemon(true);
        t.start();
    }

    /** 2.4 诊断: 账号库文件在不在。没有 MicroMsg/<hash>/EnMicroMsg.db
     *  说明 998 微信还没登录进主界面, 数据库根本没打开, Hook 再多也没用。 */
    private void logDbFiles(String why) {
        try {
            int userId = android.os.Process.myUid() / 100000;
            File micro = new File("/data/user/" + userId
                    + "/com.tencent.mm/MicroMsg");
            File[] subs = micro.listFiles();
            if (subs == null) {
                log("dbfiles[" + why + "] MicroMsg dir unreadable/absent: " + micro);
                return;
            }
            int found = 0;
            for (File d : subs) {
                File db = new File(d, "EnMicroMsg.db");
                if (db.exists()) {
                    found++;
                    log("dbfiles[" + why + "] EnMicroMsg.db dir=" + d.getName()
                            + " size=" + db.length()
                            + " mtime=" + new Date(db.lastModified()));
                }
            }
            log("dbfiles[" + why + "] subdirs=" + subs.length
                    + " enMicroMsgFound=" + found);
        } catch (Throwable t) { log("dbfiles err: " + t); }
    }

    /** 2.5 诊断: 本进程有没有打开 EnMicroMsg.db 的 fd。
     *  有 fd 但 Hook 零命中 = 数据库在 native 层打开/操作;
     *  没 fd = 数据库在别的进程里。 */
    /** 2.11 诊断: 微信版本 + shared_prefs/MicroMsg 文件名清单
     *  (只记文件名, 不记内容), 为自己开库找密钥来源做准备。 */
    private void logEnvDiag() {
        try {
            Context ctx = appContext();
            if (ctx == null) return;
            try {
                android.content.pm.PackageInfo pi = ctx.getPackageManager()
                        .getPackageInfo(ctx.getPackageName(), 0);
                log("envdiag wechat version=" + pi.versionName
                        + " code=" + pi.versionCode);
            } catch (Throwable t) { log("envdiag version err " + t); }
            File dataDir = ctx.getFilesDir().getParentFile();
            File prefs = new File(dataDir, "shared_prefs");
            String[] names = prefs.list();
            if (names != null) {
                java.util.Arrays.sort(names);
                StringBuilder sb = new StringBuilder("envdiag shared_prefs:");
                for (String n : names) sb.append(' ').append(n);
                log(sb.toString());
            }
            File micro = new File(dataDir, "MicroMsg");
            File[] subs = micro.listFiles();
            if (subs != null) {
                for (File sub : subs) {
                    if (!sub.isDirectory()) continue;
                    if (!new File(sub, "EnMicroMsg.db").exists()) continue;
                    String[] fn = sub.list();
                    if (fn != null) {
                        java.util.Arrays.sort(fn);
                        StringBuilder sb = new StringBuilder(
                                "envdiag MicroMsg/" + sub.getName() + ":");
                        for (String n : fn) sb.append(' ').append(n);
                        log(sb.toString());
                    }
                }
            }
        } catch (Throwable t) {
            log("envdiag err: " + t);
        }
    }

    private void logOpenDbFds(String why) {
        try {
            File fdDir = new File("/proc/self/fd");
            File[] fds = fdDir.listFiles();
            int n = 0;
            if (fds != null) {
                for (File fd : fds) {
                    try {
                        String target = android.system.Os.readlink(fd.getPath());
                        if (target != null && target.contains("EnMicroMsg")) {
                            n++;
                            log("openfd[" + why + "] " + fd.getName()
                                    + " -> " + target);
                        }
                    } catch (Throwable ignored) {}
                }
            }
            log("openfd[" + why + "] enMicroMsgFds=" + n
                    + " totalFds=" + (fds == null ? -1 : fds.length));
        } catch (Throwable t) { log("openfd err: " + t); }
    }

    /** 2.5 自检: 模块自己用 WCDB 类开一个临时库。
     *  若 wcdb hit 出现 selftest 路径, 说明 API102 Hook 本身正常,
     *  是微信没走这个 Java 类; 若不出现, 是框架 Hook app 类失效。 */
    private void selfTestWcdbHook(final ClassLoader cl) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(15000);
                    scanDexForDbClasses(cl);
                    tryInitCsoLoader(cl);
                    Class<?> cls = Class.forName(
                            "com.tencent.wcdb.database.SQLiteDatabase", false, cl);
                    File dir = filesDir != null ? filesDir : earlyFilesDir;
                    File tmp = new File(dir, "wxremark_selftest.db");
                    log("selftest: opening " + tmp);
                    Method m = null;
                    for (Method mm : cls.getDeclaredMethods()) {
                        if (mm.getName().equals("openOrCreateDatabase")
                                && mm.getParameterTypes().length == 2
                                && mm.getParameterTypes()[0] == String.class) {
                            m = mm; break;
                        }
                    }
                    if (m == null) { log("selftest: no openOrCreateDatabase(String,*)"); return; }
                    m.setAccessible(true);
                    Object db = m.invoke(null, tmp.getPath(), null);
                    log("selftest: opened db=" + db);
                    invoke(db, "execSQL", "CREATE TABLE IF NOT EXISTS t(a INTEGER)");
                    invoke(db, "close");
                    tmp.delete();
                    new File(tmp.getPath() + "-journal").delete();
                    log("selftest: done (look for wcdb hit path=selftest above)");
                } catch (Throwable t) {
                    log("selftest err: " + t);
                }
            }
        }, "WxRemark-selftest");
        t.setDaemon(true);
        t.start();
    }

    /** 2.6 诊断: 枚举 base.apk 里所有 SQLite/wcdb/CsoLoader 类名,
     *  确认微信实际数据库类是不是我们 Hook 的那份。 */
    private void scanDexForDbClasses(ClassLoader cl) {
        try {
            java.lang.reflect.Field f = null;
            Class<?> c = cl.getClass();
            while (c != null && f == null) {
                try { f = c.getDeclaredField("pathList"); }
                catch (NoSuchFieldException e) { c = c.getSuperclass(); }
            }
            if (f == null) { log("dexclass: no pathList field"); return; }
            f.setAccessible(true);
            Object pathList = f.get(cl);
            java.lang.reflect.Field ef = pathList.getClass()
                    .getDeclaredField("dexElements");
            ef.setAccessible(true);
            Object[] elements = (Object[]) ef.get(pathList);
            int shown = 0;
            for (Object el : elements) {
                java.lang.reflect.Field df = el.getClass()
                        .getDeclaredField("dexFile");
                df.setAccessible(true);
                dalvik.system.DexFile dex = (dalvik.system.DexFile) df.get(el);
                if (dex == null) continue;
                java.util.Enumeration<String> en = dex.entries();
                while (en.hasMoreElements()) {
                    String name = en.nextElement();
                    String low = name.toLowerCase(Locale.US);
                    if ((low.contains("wcdb.core") || low.contains("wcdb.database")
                            || low.contains("csoloader")) && shown < 200) {
                        log("dexclass: " + name);
                        shown++;
                    }
                }
            }
            log("dexclass scan done shown=" + shown);
        } catch (Throwable t) { log("dexclass scan err: " + t); }
    }

    private void tryInitCsoLoader(ClassLoader cl) {
        String[] candidates = {
                "com.tencent.cso.CsoLoader",
                "com.tencent.wcdb.core.Database",
                "com.tencent.wcdb.core.Handle",
                "com.tencent.wcdb.core.Statement",
                "com.tencent.wcdb.core.PreparedStatement",
        };
        for (String cn : candidates) {
            try {
                Class<?> c = Class.forName(cn, false, cl);
                log("csoloader found: " + cn);
                for (Method m : c.getDeclaredMethods()) {
                    log("csoloader method: " + m);
                }
            } catch (Throwable ignored) {}
        }
    }

    /** 1.8: 动态注册广播指令接收器 (主通道)。幂等, 失败下轮 poll 重试。 */
    private void registerCommandReceiver() {
        if (receiverRegistered.get()) return;
        Context ctx = appContext();
        if (ctx == null) return;
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    try { onCommandBroadcast(intent); }
                    catch (Throwable t) { log("broadcast err: " + t); }
                }
            };
            IntentFilter filter = new IntentFilter(COMMAND_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                // Android 13+ 动态注册必须声明 exported 标志; 本接收器
                // 接收模块 App (不同 uid) 的广播, 需 RECEIVER_EXPORTED
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(receiver, filter);
            }
            receiverRegistered.set(true);
            log("command broadcast receiver registered: " + COMMAND_ACTION);
        } catch (Throwable t) {
            log("register broadcast receiver err: " + t);
        }
    }

    private void onCommandBroadcast(Intent intent) {
        if (intent == null) return;
        String action = intent.getStringExtra("action");
        if (action == null) action = intent.getStringExtra("command");
        long ts = intent.getLongExtra("ts", 0L);
        if (action == null) { log("button broadcast received: no action extra"); return; }
        // 同一次点击会收到多份 (App 直发 + root am broadcast --user),
        // 同 action+ts 10 秒内只执行一次
        String key = action + "@" + ts;
        long now = System.currentTimeMillis();
        if (key.equals(lastBroadcastKey) && now - lastBroadcastAt < 10_000L) {
            log("button broadcast duplicate ignored: action=" + action + " ts=" + ts);
            return;
        }
        lastBroadcastKey = key;
        lastBroadcastAt = now;
        log("button broadcast received: action=" + action + " ts=" + ts);
        Object db = dbRef == null ? null : dbRef.get();
        if (db == null) {
            queuePendingAction(action);
            logDbFiles("queued");
            logOpenDbFds("queued");
            // 主动用当前 Application 的 ClassLoader 再试一次 Hook
            // (identity 去重, 同一 CL 不重复挂)
            try {
                Context ctx = appContext();
                if (ctx != null) hookWcdb(ctx.getClass().getClassLoader());
            } catch (Throwable ignored) {}
            return;
        }
        final Object dbFinal = db;
        final String act = action;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { executeAction(dbFinal, act); }
        }, "WxRemark-broadcast");
        t.setDaemon(true);
        t.start();
    }

    /** 四个按钮动作统一分发 (广播/文件/Provider 共用) */
    private void executeAction(Object db, String action) {
        if ("remove".equals(action)) executeRemove(db);
        else if ("add".equals(action)) executeAdd(db);
        else if ("label_add".equals(action)) executeLabelAdd(db);
        else if ("label_remove".equals(action)) executeLabelRemove(db);
        else if ("restore".equals(action)) restoreFromBackup(db);
        else log("unknown command action: " + action);
    }

    /** .../com.tencent.mm/MicroMsg/<hash>/EnMicroMsg.db -> .../com.tencent.mm/files */
    private File deriveFilesDir(String path) {
        try {
            File f = new File(path);                    // EnMicroMsg.db
            File appData = f.getParentFile()            // <hash>
                    .getParentFile()                    // MicroMsg
                    .getParentFile();                   // com.tencent.mm
            File files = new File(appData, "files");
            if (!files.exists()) files.mkdirs();
            return files;
        } catch (Throwable t) {
            log("deriveFilesDir err: " + t);
            return null;
        }
    }

    private void scheduleScans() {
        if (!scanScheduled.compareAndSet(false, true)) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(FIRST_SCAN_DELAY_MS); } catch (InterruptedException ignored) {}
                while (true) {
                    try { scanOnce(); }
                    catch (Throwable e) { log("scan err: " + e); }
                    try { Thread.sleep(RESCAN_INTERVAL_MS); }
                    catch (InterruptedException e) { return; }
                }
            }
        }, "WxRemark-scan");
        t.setDaemon(true);
        t.start();
        // 1.2: 指令轮询线程 (按钮指令 + 文件触发, 约5秒响应)
        // 1.7: 心跳每 5 分钟一行; 若心跳停了说明 poll 卡住 (看最后一行
        // 触发文件状态定位)。守护拆到独立线程, poll 卡住不连累守护。
        Thread poll = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastPollHeartbeatAt >= 5 * 60_000L) {
                        lastPollHeartbeatAt = nowMs;
                        log("poll alive: mode=" + providerMode
                                + " labelMode=" + providerLabelMode
                                + " triggers=" + triggerState());
                    }
                    try { registerCommandReceiver(); } catch (Throwable ignored) {}
                    try { pollCommands(); }
                    catch (Throwable e) { log("poll err: " + e); }
                }
            }
        }, "WxRemark-poll");
        poll.setDaemon(true);
        poll.start();
        // 1.5 标签守护 / 1.6 日期守护: 独立线程每 60 秒轻量检查
        // (无变化时不写库不记日志)
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try { Thread.sleep(LABEL_WATCHDOG_INTERVAL_MS); }
                    catch (InterruptedException e) { return; }
                    try { dateWatchdog(); }
                    catch (Throwable e) { log("date-watchdog err: " + e); }
                    try { labelWatchdog(); }
                    catch (Throwable e) { log("label-watchdog err: " + e); }
                }
            }
        }, "WxRemark-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    // ---------- 1.2 按钮指令 (CommandProvider) + 文件触发轮询 ----------

    private Context appContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            return (Context) app;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 触发文件存在状态 (心跳日志用): remove/add/label+/label-/disable/restore */
    private String triggerState() {
        if (filesDir == null) return "no-filesDir";
        return "remove=" + new File(filesDir, "wxremark_remove_date.txt").exists()
                + ",add=" + new File(filesDir, "wxremark_add_date.txt").exists()
                + ",labelAdd=" + new File(filesDir, "wxremark_label_month.txt").exists()
                + ",labelRemove=" + new File(filesDir, "wxremark_remove_label.txt").exists()
                + ",disable=" + new File(filesDir, "wxremark_disable.txt").exists()
                + ",restore=" + new File(filesDir, "wxremark_restore.txt").exists();
    }

    /**
     * 1.7: 检查并执行文件触发 (主通道)。poll 与 scanOnce 开头都调用,
     * 任一线程活着就能执行按钮指令。返回 true=已处理触发, 调用方跳过
     * 本轮其他扫描。优先级: 删除日期 > 添加日期 > 分标签 > 删标签 > 恢复。
     */
    private boolean handleFileTrigger(Object db) {
        if (filesDir == null) return false;
        String fileAction = null;
        if (new File(filesDir, "wxremark_remove_date.txt").exists()) {
            fileAction = "remove";
        } else if (new File(filesDir, "wxremark_add_date.txt").exists()) {
            fileAction = "add";
        } else if (new File(filesDir, "wxremark_label_month.txt").exists()) {
            fileAction = "label_add";
        } else if (new File(filesDir, "wxremark_remove_label.txt").exists()) {
            fileAction = "label_remove";
        } else if (new File(filesDir, "wxremark_restore.txt").exists()) {
            fileAction = "restore";
        }
        if (fileAction == null) return false;
        log("file trigger: " + fileAction);
        if ("remove".equals(fileAction)) executeRemove(db);
        else if ("add".equals(fileAction)) executeAdd(db);
        else if ("label_add".equals(fileAction)) executeLabelAdd(db);
        else if ("label_remove".equals(fileAction)) executeLabelRemove(db);
        else restoreFromBackup(db);
        return true;
    }

    /**
     * 1.7: Provider 指令查询放独立线程 + 2 秒超时。模块 App 被冻结/强停
     * 时 binder query 可能挂住, 绝不能拖死 poll 线程。超时/失败返回 null,
     * 文件触发主通道不受影响。返回 [mode, cmdId, labelMode, labelCmdId]。
     */
    private Object[] queryProviderCommand() {
        final Context ctx = appContext();
        if (ctx == null) return null;
        final Object[] out = new Object[4];
        final boolean[] done = new boolean[1];
        Thread q = new Thread(new Runnable() {
            @Override public void run() {
                Cursor c = null;
                try {
                    c = ctx.getContentResolver().query(
                            Uri.parse("content://com.pan.wxremark.provider/command"),
                            null, null, null, null);
                    if (c != null && c.moveToFirst()) {
                        out[0] = c.getString(0);
                        out[1] = c.getLong(1);
                        int li = c.getColumnIndex("labelMode");
                        int lci = c.getColumnIndex("labelCommandId");
                        if (li >= 0) out[2] = c.getString(li);
                        if (lci >= 0) out[3] = c.getLong(lci);
                    }
                    providerQueryErrLogged = false;
                } catch (Throwable t) {
                    if (!providerQueryErrLogged) {
                        providerQueryErrLogged = true;
                        log("provider unavailable (aux channel only, file trigger "
                                + "unaffected; module app may be force-stopped/frozen): " + t);
                    }
                } finally { closeQuiet(c); done[0] = true; }
            }
        }, "WxRemark-provider-query");
        q.setDaemon(true);
        q.start();
        try { q.join(2000L); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!done[0]) {
            if (!providerTimeoutLogged) {
                providerTimeoutLogged = true;
                log("provider query timeout >2s (aux channel only, "
                        + "file trigger unaffected)");
            }
            return null;
        }
        providerTimeoutLogged = false;
        return out;
    }

    private synchronized void pollCommands() {
        Object db = dbRef == null ? null : dbRef.get();
        if (db == null || filesDir == null) return;
        try {
            Object open = invoke(db, "isOpen");
            if (Boolean.FALSE.equals(open)) return;
        } catch (Throwable ignored) {}
        loadLastCommandId();
        loadLastLabelCommandId();

        // 1.7: 文件触发最先查 (主通道), 不等 Provider。执行后本轮结束;
        // 同一次点击的 Provider 指令若之后到达会重复执行一遍, 但四个
        // 动作都是幂等的 (删日期第二次 removed=0), 不做去重查询以免
        // 又被 Provider 拖住。
        if (handleFileTrigger(db)) return;

        // 辅助通道: Provider 按钮指令 (root 未授权时靠它), 带超时保护
        Object[] cmd = queryProviderCommand();
        if (cmd == null) {
            dateRemoveModeCache = dateRemoveMode();
            labelEnabledCache = labelEnabled();
            return;
        }
        String mode = (String) cmd[0];
        long cmdId = cmd[1] == null ? 0L : (Long) cmd[1];
        String labelMode = (String) cmd[2];
        long labelCmdId = cmd[3] == null ? 0L : (Long) cmd[3];
        if (mode != null) providerMode = mode;
        dateRemoveModeCache = dateRemoveMode();
        if (labelMode != null) providerLabelMode = labelMode;
        labelEnabledCache = labelEnabled();

        if (cmdId > 0 && cmdId != lastCommandId) {
            log("button command received (provider): mode=" + mode + " id=" + cmdId);
            if ("remove".equals(mode)) executeRemove(db);
            else executeAdd(db);
            lastCommandId = cmdId;
            saveLastCommandId();
        }
        if (labelCmdId > 0 && labelCmdId != lastLabelCommandId) {
            log("button command received (provider): labelMode=" + labelMode
                    + " id=" + labelCmdId);
            if ("on".equals(labelMode)) executeLabelAdd(db);
            else executeLabelRemove(db);
            lastLabelCommandId = labelCmdId;
            saveLastLabelCommandId();
        }
    }

    private void executeAdd(Object db) {
        providerMode = "add";
        dateRemoveModeCache = false;
        try { new File(filesDir, "wxremark_disable.txt").delete(); } catch (Throwable ignored) {}
        try { new File(filesDir, "wxremark_add_date.txt").delete(); } catch (Throwable ignored) {}
        try { new File(filesDir, "wxremark_remove_date.txt").delete(); } catch (Throwable ignored) {}
        scanOnce();
        reportToModule("add", lastScanUpdated);
    }

    private void executeRemove(Object db) {
        providerMode = "remove";
        dateRemoveModeCache = true;
        try { new File(filesDir, "wxremark_add_date.txt").delete(); } catch (Throwable ignored) {}
        removeDateSuffixes(db);
        // 2.0: 删掉日期后缀后, 标签启用时立即同步「无日期后缀」成员
        if (labelEnabled()) tagMonthLabels(db, true);
        reportToModule("remove", lastRemovedCount);
    }

    private void executeLabelAdd(Object db) {
        providerLabelMode = "on";
        labelEnabledCache = true;
        try { new File(filesDir, "wxremark_label_month.txt").delete(); } catch (Throwable ignored) {}
        try { new File(filesDir, "wxremark_remove_label.txt").delete(); } catch (Throwable ignored) {}
        try {
            writeText(new File(filesDir, "wxremark_label_enabled.txt"),
                    "WxRemark: month labels enabled. Delete via module UI "
                            + "删除月份标签 button to disable.\n");
        } catch (Throwable t) { log("label enabled marker err: " + t); }
        tagMonthLabels(db);
        reportToModule("label_add", lastLabelCount, lastLabelDetail);
    }

    private void executeLabelRemove(Object db) {
        providerLabelMode = "off";
        labelEnabledCache = false; // 先关守护/拦截, 自己的删除不被拦
        try { new File(filesDir, "wxremark_label_month.txt").delete(); } catch (Throwable ignored) {}
        try { new File(filesDir, "wxremark_label_enabled.txt").delete(); } catch (Throwable ignored) {}
        removeMonthLabels(db);
        try { new File(filesDir, "wxremark_remove_label.txt").delete(); } catch (Throwable ignored) {}
        reportToModule("label_remove", lastLabelCount, lastLabelDetail);
    }

    /** 月份标签功能是否启用: Provider 读到以它为准, 读不到看本地标记文件 */
    private boolean labelEnabled() {
        if (providerLabelMode != null) return "on".equals(providerLabelMode);
        return filesDir != null
                && new File(filesDir, "wxremark_label_enabled.txt").exists();
    }

    private void reportToModule(String action, int count) {
        reportToModule(action, count, "");
    }

    private void reportToModule(String action, int count, String detail) {
        Context ctx = appContext();
        if (ctx == null) return;
        // 1.9: 先广播回报结果给本空间模块 App 显示 (无 root 主回报通道)
        try {
            Intent ri = new Intent(RESULT_ACTION);
            ri.setPackage("com.pan.wxremark");
            ri.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ri.putExtra("action", action);
            ri.putExtra("count", count);
            ri.putExtra("detail", detail == null ? "" : detail);
            ri.putExtra("ts", System.currentTimeMillis());
            ctx.sendBroadcast(ri);
            log("result broadcast sent: action=" + action + " count=" + count);
        } catch (Throwable t) {
            log("result broadcast err: " + t);
        }
        try {
            Bundle extras = new Bundle();
            extras.putString("action", action);
            extras.putInt("count", count);
            extras.putString("detail", detail == null ? "" : detail);
            ctx.getContentResolver().call(
                    Uri.parse("content://com.pan.wxremark.provider"),
                    "report", null, extras);
            providerReportErrLogged = false;
            log("reported to module UI: action=" + action + " count=" + count);
        } catch (Throwable t) {
            // 1.4: 回报失败不影响已执行的结果; 界面改读 wxremark.log 显示,
            // 这里只记一次, 不再每次刷 report err 让 Pan 以为没执行。
            if (!providerReportErrLogged) {
                providerReportErrLogged = true;
                log("provider report unavailable (aux channel only, result "
                        + "already in this log; module app may be "
                        + "force-stopped/frozen): " + t);
            }
        }
    }

    private void loadLastCommandId() {
        if (lastCommandId != Long.MIN_VALUE || filesDir == null) return;
        lastCommandId = 0;
        try {
            File f = new File(filesDir, "wxremark_last_command.txt");
            if (f.exists()) lastCommandId = Long.parseLong(readText(f).trim());
        } catch (Throwable ignored) {}
    }

    private void saveLastCommandId() {
        try {
            if (filesDir != null) {
                writeText(new File(filesDir, "wxremark_last_command.txt"),
                        String.valueOf(lastCommandId));
            }
        } catch (Throwable ignored) {}
    }

    private void loadLastLabelCommandId() {
        if (lastLabelCommandId != Long.MIN_VALUE || filesDir == null) return;
        lastLabelCommandId = 0;
        try {
            File f = new File(filesDir, "wxremark_last_label_command.txt");
            if (f.exists()) lastLabelCommandId = Long.parseLong(readText(f).trim());
        } catch (Throwable ignored) {}
    }

    private void saveLastLabelCommandId() {
        try {
            if (filesDir != null) {
                writeText(new File(filesDir, "wxremark_last_label_command.txt"),
                        String.valueOf(lastLabelCommandId));
            }
        } catch (Throwable ignored) {}
    }

    // ---------- 扫描与改备注 ----------

    private synchronized void scanOnce() {
        Object db = dbRef == null ? null : dbRef.get();
        if (db == null) { log("scan skipped: db not captured yet"); return; }
        try {
            Object open = invoke(db, "isOpen");
            if (Boolean.FALSE.equals(open)) { log("scan skipped: db closed"); return; }
        } catch (Throwable ignored) {}
        // 1.7: scanOnce 开头先查全部触发文件 (与 poll 冗余, 任一线程
        // 活着就能执行按钮指令); 有触发优先执行并跳过本轮添加扫描。
        // 注意 executeAdd 会回调 scanOnce: 触发文件已在 executeAdd 里
        // 删除, 不会递归。
        if (handleFileTrigger(db)) return;
        // 日期与月份标签是独立开关: 一个停用不影响另一个
        boolean dateEnabled = true;
        if (filesDir != null && new File(filesDir, "wxremark_disable.txt").exists()) {
            dateEnabled = false;
        }
        if ("remove".equals(providerMode)) dateEnabled = false;
        dateRemoveModeCache = !dateEnabled;
        boolean labelOn = labelEnabled();
        if (!dateEnabled && !labelOn) {
            log("scan skipped: date adding disabled and month labels off "
                    + "(press 添加日期 / 按月份分标签 in module UI to re-enable)");
            return;
        }
        if (!dateEnabled) {
            // 只分标签, 不加日期 (新好友周期扫描自动分月份标签)
            tagMonthLabels(db);
            return;
        }

        if (!tableExists(db, "rcontact")) { log("rcontact table not found"); return; }
        Set<String> cols = tableColumns(db, "rcontact");
        if (!cols.contains("username") || !cols.contains("conRemark")) {
            log("rcontact missing username/conRemark columns: " + cols);
            return;
        }
        boolean hasNickname = cols.contains("nickname");
        boolean hasAlias = cols.contains("alias");
        boolean hasType = cols.contains("type");
        boolean hasVerify = cols.contains("verifyFlag");
        String self = querySelfUsername(db);

        String sql = "SELECT username"
                + (hasNickname ? ", nickname" : ", '' AS nickname")
                + (hasAlias ? ", alias" : ", '' AS alias")
                + ", conRemark"
                + (hasType ? ", type" : ", 3 AS type")
                + (hasVerify ? ", verifyFlag" : ", 0 AS verifyFlag")
                + " FROM rcontact";

        List<String[]> friends = new ArrayList<String[]>(); // username,nickname,alias,conRemark,type,verify
        Cursor c = null;
        try {
            c = rawQuery(db, sql, null);
            while (c != null && c.moveToNext()) {
                friends.add(new String[]{str(c, 0), str(c, 1), str(c, 2),
                        str(c, 3), str(c, 4), str(c, 5)});
            }
        } catch (Throwable t) {
            log("query rcontact err: " + t); return;
        } finally { closeQuiet(c); }
        log("rcontact rows=" + friends.size() + " self=" + self);

        // 1.1: 正常好友集合 -> 首次扫描诊断日志 + 官方添加时间候选探测
        Set<String> normalUsers = new HashSet<String>();
        for (String[] f : friends) {
            if (isNormalFriend(f[0], f[4], f[5], self)) normalUsers.add(f[0]);
        }
        if (!schemaDumped) {
            dumpSchema(db);
            schemaDumped = true;
        }
        Candidate official = detectOfficialCandidate(db, normalUsers);
        int sourceOfficial = 0, sourceApprox = 0;

        int updated = 0, unchanged = 0, skippedNoDate = 0, skippedFilter = 0, errors = 0;
        List<String[]> changes = new ArrayList<String[]>(); // username,nickname,old,new,date
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);

        for (String[] f : friends) {
            String username = f[0];
            if (!isNormalFriend(username, f[4], f[5], self)) { skippedFilter++; continue; }
            try {
                String date = official == null ? null : official.dateByUser.get(username);
                if (date != null) {
                    sourceOfficial++;
                } else {
                    long when = earliestContactTime(db, username);
                    if (when <= 0) { skippedNoDate++; continue; }
                    date = fmt.format(new Date(when));
                    sourceApprox++;
                }
                String oldRemark = f[3] == null ? "" : f[3].trim();
                String base;
                if (!oldRemark.isEmpty()) {
                    if (!APPEND_TO_EXISTING_REMARK) { unchanged++; continue; }
                    base = stripDateSuffix(oldRemark);
                } else {
                    base = firstNonEmpty(f[1], f[2], username).trim();
                    base = stripDateSuffix(base);
                }
                if (base.isEmpty()) { skippedFilter++; continue; }
                String newRemark = base + " " + date;
                if (newRemark.equals(oldRemark)) { unchanged++; continue; }
                changes.add(new String[]{username,
                        f[1] == null ? "" : f[1], oldRemark, newRemark, date});
            } catch (Throwable t) {
                errors++;
                log("friend err " + username + ": " + t);
            }
        }

        if (!changes.isEmpty()) {
            backupBeforeChange(changes); // 先备份, 再改库
            boolean inTx = false;
            selfDateWrite = true;
            try {
                try { invoke(db, "beginTransaction"); inTx = true; } catch (Throwable ignored) {}
                for (String[] ch : changes) {
                    try {
                        execSQL(db, "UPDATE rcontact SET conRemark=? WHERE username=?",
                                new Object[]{ch[3], ch[0]});
                        updated++;
                    } catch (Throwable t) { errors++; log("update err " + ch[0] + ": " + t); }
                }
                if (inTx) {
                    try { invoke(db, "setTransactionSuccessful"); } catch (Throwable ignored) {}
                }
            } finally {
                selfDateWrite = false;
                if (inTx) {
                    try { invoke(db, "endTransaction"); } catch (Throwable ignored) {}
                }
            }
        }
        lastScanUpdated = updated;
        log("scan done: updated=" + updated + " unchanged=" + unchanged
                + " skippedNoDate=" + skippedNoDate + " skippedFilter=" + skippedFilter
                + " errors=" + errors
                + " sourceOfficial=" + sourceOfficial + " sourceApprox=" + sourceApprox
                + " officialCandidate=" + (official == null ? "none(fallback-approx)"
                        : official.table + "." + official.column
                                + (official.monthPrecision ? "(YYYY-MM)" : "(YYYY-MM-DD)")));
        // 月份标签启用时, 周期扫描顺带给新好友分标签 (与日期开关独立)
        if (labelOn) tagMonthLabels(db);
    }

    private boolean isNormalFriend(String username, String typeS, String verifyS, String self) {
        if (username == null || username.isEmpty()) return false;
        if (username.equals(self)) return false;
        if (username.contains("@")) return false; // @chatroom 群聊/@openim 企业/@im.chatroom 等
        if (username.startsWith("gh_")) return false; // 公众号
        if (SYSTEM_ACCOUNTS.contains(username)) return false;
        int verify = parseInt(verifyS, 0);
        if (verify != 0) return false; // 公众号/服务号/企业认证等
        int type = parseInt(typeS, 0);
        // 正常好友 type&2=2 (常见 3); 排除公众号 33、企业 259 等
        if ((type & 2) == 0) return false;
        if (type == 33 || type == 259) return false;
        return true;
    }

    /** message 最早消息 与 FMessage 好友请求时间, 取合理的最早值; 无则 0 */
    private long earliestContactTime(Object db, String username) {
        long best = 0;
        long now = System.currentTimeMillis();
        // message 表 (8.0.81: talker/createTime 毫秒; 容错 talkerId/大小写变体)
        try {
            String table = actualTable(db, "message");
            if (table != null) {
                Map<String, String> cols = columnMap(db, table);
                String talkerCol = firstCol(cols, "talker", "talkerid");
                String timeCol = firstCol(cols, "createtime");
                if (talkerCol != null && timeCol != null) {
                    long v = queryMinTime(db,
                            "SELECT MIN(\"" + timeCol + "\") FROM \"" + table
                                    + "\" WHERE \"" + talkerCol + "\"=? AND \""
                                    + timeCol + "\">0", username);
                    if (isReasonable(v, now)) best = v;
                }
            }
        } catch (Throwable t) { log("message time err " + username + ": " + t); }
        // FMessage 表 (好友请求/打招呼)
        try {
            String table = actualTable(db, "FMessage");
            if (table != null) {
                Map<String, String> cols = columnMap(db, table);
                String talkerCol = firstCol(cols, "talker", "sayhiuser", "encrypttalker");
                String timeCol = firstCol(cols, "createtime");
                if (talkerCol != null && timeCol != null) {
                    long v = queryMinTime(db,
                            "SELECT MIN(\"" + timeCol + "\") FROM \"" + table
                                    + "\" WHERE \"" + talkerCol + "\"=? AND \""
                                    + timeCol + "\">0", username);
                    if (isReasonable(v, now) && (best == 0 || v < best)) best = v;
                }
            }
        } catch (Throwable t) { log("FMessage time err " + username + ": " + t); }
        return best;
    }

    /** 大小写不敏感地找真实表名, 不存在返回 null (结果缓存) */
    private final Map<String, String> actualTableCache = new LinkedHashMap<String, String>();
    private String actualTable(Object db, String name) {
        String key = name.toLowerCase(Locale.US);
        if (actualTableCache.containsKey(key)) return actualTableCache.get(key);
        String found = null;
        Cursor c = null;
        try {
            c = rawQuery(db, "SELECT name FROM sqlite_master WHERE type='table' "
                    + "AND lower(name)=lower(?)", new String[]{name});
            if (c != null && c.moveToFirst()) found = c.getString(0);
        } catch (Throwable t) {
            log("actualTable err " + name + ": " + t);
        } finally { closeQuiet(c); }
        actualTableCache.put(key, found);
        return found;
    }

    /** 列名小写 -> 真实列名 */
    private Map<String, String> columnMap(Object db, String table) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        for (String col : tableColumns(db, table)) {
            map.put(col.toLowerCase(Locale.US), col);
        }
        return map;
    }

    private String firstCol(Map<String, String> cols, String... lowerNames) {
        for (String n : lowerNames) {
            String v = cols.get(n);
            if (v != null) return v;
        }
        return null;
    }

    private boolean isReasonable(long v, long now) {
        if (v < MIN_TIME_MS) {
            // 有些表存秒级时间戳
            if (v > 1293840000L && v < now / 1000 + 86400) return false; // 由调用方不处理, 保守丢弃
            return false;
        }
        return v <= now + 86400000L;
    }

    private long queryMinTime(Object db, String sql, String arg) {
        Cursor c = null;
        try {
            c = rawQuery(db, sql, new String[]{arg});
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                long v = c.getLong(0);
                if (v > 0 && v < MIN_TIME_MS && v > 1293840000L) v = v * 1000L; // 秒 -> 毫秒
                return v;
            }
        } catch (Throwable t) {
            log("queryMinTime err: " + t);
        } finally { closeQuiet(c); }
        return 0;
    }

    private String querySelfUsername(Object db) {
        try {
            if (!tableExists(db, "userinfo")) return null;
            Set<String> cols = tableColumns(db, "userinfo");
            if (!cols.contains("id") || !cols.contains("value")) return null;
            Cursor c = null;
            try {
                c = rawQuery(db, "SELECT value FROM userinfo WHERE id=2", null);
                if (c != null && c.moveToFirst()) return c.getString(0);
            } finally { closeQuiet(c); }
        } catch (Throwable ignored) {}
        return null;
    }

    // ---------- 1.1 官方添加时间: 诊断 + 候选探测 ----------

    private static class Candidate {
        String table, column;
        boolean monthPrecision;
        Map<String, String> dateByUser = new LinkedHashMap<String, String>();
    }

    /** 联系人相关表: rcontact/bizinfo/img_flag 及名字含 contact/friend 的表 */
    private List<String> contactTables(Object db) {
        List<String> tables = new ArrayList<String>();
        Cursor c = null;
        try {
            c = rawQuery(db, "SELECT name FROM sqlite_master WHERE type='table'", null);
            while (c != null && c.moveToNext()) {
                String n = c.getString(0);
                if (n == null) continue;
                String l = n.toLowerCase(Locale.US);
                if (l.equals("rcontact") || l.equals("bizinfo") || l.equals("img_flag")
                        || l.contains("contact") || l.contains("friend")) {
                    tables.add(n);
                }
            }
        } catch (Throwable t) { log("contactTables err: " + t); }
        finally { closeQuiet(c); }
        return tables;
    }

    /** PRAGMA table_info: 列名 -> 声明类型 (保持顺序) */
    private Map<String, String> tableColumnTypes(Object db, String table) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        Cursor c = null;
        try {
            c = rawQuery(db, "PRAGMA table_info(\"" + table + "\")", null);
            while (c != null && c.moveToNext()) {
                String name = c.getString(1);
                String type = c.getString(2);
                if (name != null) map.put(name, type == null ? "" : type);
            }
        } catch (Throwable t) { log("tableColumnTypes err " + table + ": " + t); }
        finally { closeQuiet(c); }
        return map;
    }

    /**
     * 诊断模式: 把联系人相关表的列名/类型和整数列时间戳统计写进
     * files/wxremark_schema.log。只记列名与命中数量/范围,
     * 不记昵称/微信号/备注等任何个人内容。
     */
    private void dumpSchema(Object db) {
        StringBuilder sb = new StringBuilder();
        sb.append("WxRemark 1.1 schema diagnostic (WeChat 8.0.81 target)\n");
        sb.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date())).append("\n");
        sb.append("note: column names + integer timestamp stats only, no personal content\n");
        long now = System.currentTimeMillis();
        for (String table : contactTables(db)) {
            Map<String, String> cols = tableColumnTypes(db, table);
            sb.append("\nTABLE ").append(table).append(" columns=").append(cols.size()).append("\n");
            for (Map.Entry<String, String> e : cols.entrySet()) {
                sb.append("  ").append(e.getKey()).append(" : ").append(e.getValue()).append("\n");
            }
            for (Map.Entry<String, String> e : cols.entrySet()) {
                String col = e.getKey();
                String type = e.getValue().toUpperCase(Locale.US);
                String l = col.toLowerCase(Locale.US);
                boolean intCol = type.contains("INT")
                        || l.contains("add") || l.contains("time") || l.contains("create");
                if (!intCol) continue;
                long total = 0, nonZero = 0, tsHits = 0, minMs = Long.MAX_VALUE, maxMs = 0;
                Cursor c = null;
                try {
                    c = rawQuery(db, "SELECT \"" + col + "\" FROM \"" + table + "\"", null);
                    while (c != null && c.moveToNext()) {
                        total++;
                        if (c.isNull(0)) continue;
                        long v;
                        try { v = c.getLong(0); } catch (Throwable t) { continue; }
                        if (v == 0) continue;
                        nonZero++;
                        long ms = parseTimeValue(v, now);
                        if (ms > 0) {
                            tsHits++;
                            if (ms < minMs) minMs = ms;
                            if (ms > maxMs) maxMs = ms;
                        }
                    }
                } catch (Throwable t) {
                    sb.append("  STAT ").append(col).append(" err=").append(t).append("\n");
                    continue;
                } finally { closeQuiet(c); }
                SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                sb.append("  STAT ").append(col)
                        .append(" rows=").append(total)
                        .append(" nonZero=").append(nonZero)
                        .append(" timestampHits=").append(tsHits);
                if (tsHits > 0) {
                    sb.append(" range=").append(df.format(new Date(minMs)))
                            .append("..").append(df.format(new Date(maxMs)));
                }
                sb.append("\n");
            }
        }
        try {
            if (filesDir != null) {
                File f = new File(filesDir, "wxremark_schema.log");
                writeText(f, sb.toString());
                log("schema diagnostic written: " + f.getAbsolutePath());
            } else {
                log("schema diagnostic skipped: no filesDir");
            }
        } catch (Throwable t) { log("dumpSchema write err: " + t); }
    }

    /**
     * 把整数值解析成毫秒时间戳; 支持秒/毫秒时间戳、YYYYMM、YYYYMMDD。
     * 不合理返回 0。范围限定 2011-01-01 .. 明天。
     */
    private long parseTimeValue(long v, long now) {
        if (v <= 0) return 0;
        // YYYYMM (如 202604) -> 该月 1 日, 年月精度
        if (v >= 201101 && v <= 202712) {
            long y = v / 100, m = v % 100;
            if (m >= 1 && m <= 12) {
                java.util.Calendar cal = java.util.Calendar.getInstance();
                cal.clear(); cal.set((int) y, (int) m - 1, 1);
                long ms = cal.getTimeInMillis();
                return ms <= now + 86400000L ? ms : 0;
            }
            return 0;
        }
        // YYYYMMDD
        if (v >= 20110101 && v <= 20271231) {
            long y = v / 10000, m = (v / 100) % 100, d = v % 100;
            if (m >= 1 && m <= 12 && d >= 1 && d <= 31) {
                java.util.Calendar cal = java.util.Calendar.getInstance();
                cal.clear(); cal.set((int) y, (int) m - 1, (int) d);
                long ms = cal.getTimeInMillis();
                return ms <= now + 86400000L ? ms : 0;
            }
            return 0;
        }
        long ms = v;
        if (v < MIN_TIME_MS) {
            if (v > 1293840000L) ms = v * 1000L; // 秒 -> 毫秒
            else return 0;
        }
        return (ms >= MIN_TIME_MS && ms <= now + 86400000L) ? ms : 0;
    }

    private boolean isMonthAligned(long ms) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(ms);
        return cal.get(java.util.Calendar.DAY_OF_MONTH) == 1
                && cal.get(java.util.Calendar.HOUR_OF_DAY) == 0
                && cal.get(java.util.Calendar.MINUTE) == 0
                && cal.get(java.util.Calendar.SECOND) == 0;
    }

    /** 1.2: 写死的官方字段 rcontact.createTime; 列不存在/无命中返回 null 走探测兜底 */
    private Candidate officialFromRcontactCreateTime(Object db, Set<String> normalUsers) {
        try {
            String table = actualTable(db, "rcontact");
            if (table == null) return null;
            Map<String, String> cols = columnMap(db, table);
            String userCol = cols.get("username");
            String timeCol = cols.get("createtime");
            if (userCol == null || timeCol == null) {
                log("official rcontact.createTime: column missing, cols=" + cols.keySet());
                return null;
            }
            long now = System.currentTimeMillis();
            Map<String, Long> msByUser = new LinkedHashMap<String, Long>();
            Cursor c = null;
            try {
                c = rawQuery(db, "SELECT \"" + userCol + "\", \"" + timeCol
                        + "\" FROM \"" + table + "\"", null);
                while (c != null && c.moveToNext()) {
                    String u = c.isNull(0) ? null : c.getString(0);
                    if (u == null || !normalUsers.contains(u) || c.isNull(1)) continue;
                    long v;
                    try { v = c.getLong(1); } catch (Throwable t) { continue; }
                    long ms = parseTimeValue(v, now);
                    if (ms > 0) msByUser.put(u, ms);
                }
            } finally { closeQuiet(c); }
            log("official rcontact.createTime hits=" + msByUser.size()
                    + "/" + normalUsers.size());
            if (msByUser.isEmpty()) return null;
            int aligned = 0;
            for (Long ms : msByUser.values()) if (isMonthAligned(ms)) aligned++;
            Candidate cand = new Candidate();
            cand.table = table;
            cand.column = timeCol;
            cand.monthPrecision = (double) aligned / msByUser.size() >= 0.90;
            SimpleDateFormat fmt = new SimpleDateFormat(
                    cand.monthPrecision ? "yyyy-MM" : "yyyy-MM-dd", Locale.US);
            for (Map.Entry<String, Long> e : msByUser.entrySet()) {
                cand.dateByUser.put(e.getKey(), fmt.format(new Date(e.getValue())));
            }
            log("official candidate SELECTED: " + cand.table + "." + cand.column
                    + " (hardcoded, verified on device) monthPrecision="
                    + cand.monthPrecision);
            return cand;
        } catch (Throwable t) {
            log("official rcontact.createTime err: " + t);
            return null;
        }
    }

    /**
     * 探测官方添加时间候选列。强候选: 列名含 add, 或 createTime 类,
     * 且不含 update/modify/last/expire/delete; 值像时间戳且覆盖 >=60%
     * 正常好友。唯一可信候选才返回; 0 个或多个返回 null (回退近似)。
     */
    private Candidate detectOfficialCandidate(Object db, Set<String> normalUsers) {
        if (normalUsers.isEmpty()) return null;
        // 1.2 写死优先: Pan 真机 (微信 8.0.81) 日志确认官方添加时间
        // 就是 rcontact.createTime (探测 SELECTED, 901/903 命中, 日精度)。
        Candidate hardcoded = officialFromRcontactCreateTime(db, normalUsers);
        if (hardcoded != null) return hardcoded;
        log("official rcontact.createTime unavailable, fallback to candidate probe");
        long now = System.currentTimeMillis();
        List<Candidate> credible = new ArrayList<Candidate>();
        List<String> report = new ArrayList<String>();
        for (String table : contactTables(db)) {
            Map<String, String> cols = tableColumnTypes(db, table);
            String userCol = null;
            for (String col : cols.keySet()) {
                if (col.equalsIgnoreCase("username")) { userCol = col; break; }
            }
            if (userCol == null) continue;
            for (String col : cols.keySet()) {
                String l = col.toLowerCase(Locale.US);
                if (!(l.contains("add") || l.contains("time") || l.contains("create"))) continue;
                if (l.contains("update") || l.contains("modify") || l.contains("last")
                        || l.contains("expire") || l.contains("delete")) continue;
                boolean strong = l.contains("add")
                        || l.equals("createtime") || l.equals("create_time")
                        || l.equals("createdtime") || l.equals("created_time")
                        || (l.contains("friend") && l.contains("time"));
                if (!strong) continue;
                Map<String, Long> msByUser = new LinkedHashMap<String, Long>();
                Cursor c = null;
                try {
                    c = rawQuery(db, "SELECT \"" + userCol + "\", \"" + col
                            + "\" FROM \"" + table + "\"", null);
                    while (c != null && c.moveToNext()) {
                        String u = c.isNull(0) ? null : c.getString(0);
                        if (u == null || !normalUsers.contains(u) || c.isNull(1)) continue;
                        long v;
                        try { v = c.getLong(1); } catch (Throwable t) { continue; }
                        long ms = parseTimeValue(v, now);
                        if (ms > 0) msByUser.put(u, ms);
                    }
                } catch (Throwable t) {
                    report.add(table + "." + col + " err=" + t);
                    continue;
                } finally { closeQuiet(c); }
                double coverage = (double) msByUser.size() / normalUsers.size();
                report.add(table + "." + col + " hits=" + msByUser.size()
                        + "/" + normalUsers.size()
                        + " coverage=" + String.format(Locale.US, "%.2f", coverage));
                boolean enough = normalUsers.size() < 3
                        ? msByUser.size() == normalUsers.size()
                        : coverage >= 0.60;
                if (!enough) continue;
                int aligned = 0;
                for (Long ms : msByUser.values()) if (isMonthAligned(ms)) aligned++;
                Candidate cand = new Candidate();
                cand.table = table;
                cand.column = col;
                cand.monthPrecision = msByUser.size() > 0
                        && (double) aligned / msByUser.size() >= 0.90;
                SimpleDateFormat fmt = new SimpleDateFormat(
                        cand.monthPrecision ? "yyyy-MM" : "yyyy-MM-dd", Locale.US);
                for (Map.Entry<String, Long> e : msByUser.entrySet()) {
                    cand.dateByUser.put(e.getKey(), fmt.format(new Date(e.getValue())));
                }
                credible.add(cand);
            }
        }
        log("official candidate probe: " + (report.isEmpty() ? "no candidate columns" : report)
                + " credible=" + credible.size());
        if (credible.size() == 1) {
            Candidate c = credible.get(0);
            log("official candidate SELECTED: " + c.table + "." + c.column
                    + " monthPrecision=" + c.monthPrecision);
            return c;
        }
        log(credible.isEmpty()
                ? "official candidate: none credible, fallback to approx (message/FMessage)"
                : "official candidate: multiple credible, ambiguous, fallback to approx");
        return null;
    }

    // ---------- 备份 / 恢复 ----------

    private File backupFile() {
        return filesDir == null ? null : new File(filesDir, "wxremark_backup.json");
    }

    /**
     * 改库前备份原 conRemark 到微信 files/wxremark_backup.json。
     * 已备份过的 username 不覆盖, 保证保存的是第一次修改前的原值。
     */
    private void backupBeforeChange(List<String[]> changes) {
        File bf = backupFile();
        if (bf == null) { log("WARNING: no filesDir, backup skipped"); return; }
        try {
            Map<String, String> existing = readBackupRaw(bf); // username -> json object text
            long now = System.currentTimeMillis();
            for (String[] ch : changes) {
                if (existing.containsKey(ch[0])) continue;
                String obj = "{\"username\":\"" + jsonEsc(ch[0])
                        + "\",\"nickname\":\"" + jsonEsc(ch[1])
                        + "\",\"oldConRemark\":\"" + jsonEsc(ch[2])
                        + "\",\"newConRemark\":\"" + jsonEsc(ch[3])
                        + "\",\"date\":\"" + jsonEsc(ch[4])
                        + "\",\"backupTime\":" + now + "}";
                existing.put(ch[0], obj);
            }
            StringBuilder sb = new StringBuilder("[\n");
            int i = 0;
            for (String obj : existing.values()) {
                if (i++ > 0) sb.append(",\n");
                sb.append(obj);
            }
            sb.append("\n]\n");
            writeText(bf, sb.toString());
            log("backup written: " + bf.getAbsolutePath() + " entries=" + existing.size());
        } catch (Throwable t) {
            log("backup err: " + t);
        }
    }

    private Map<String, String> readBackupRaw(File bf) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (bf == null || !bf.exists()) return map;
        try {
            String text = readText(bf);
            // 每行一个对象 (本模块写出的格式), 逐行解析 username
            for (String line : text.split("\n")) {
                String s = line.trim();
                if (s.endsWith(",")) s = s.substring(0, s.length() - 1);
                if (!s.startsWith("{")) continue;
                String u = jsonField(s, "username");
                if (u != null) map.put(u, s);
            }
        } catch (Throwable t) { log("readBackup err: " + t); }
        return map;
    }

    private void restoreFromBackup(Object db) {
        File bf = backupFile();
        File flag = new File(filesDir, "wxremark_restore.txt");
        int restored = 0, errors = 0;
        try {
            Map<String, String> map = readBackupRaw(bf);
            log("restore start: entries=" + map.size());
            boolean inTx = false;
            try {
                try { invoke(db, "beginTransaction"); inTx = true; } catch (Throwable ignored) {}
                for (String obj : map.values()) {
                    String u = jsonField(obj, "username");
                    String old = jsonField(obj, "oldConRemark");
                    if (u == null) continue;
                    try {
                        execSQL(db, "UPDATE rcontact SET conRemark=? WHERE username=?",
                                new Object[]{old == null ? "" : old, u});
                        restored++;
                    } catch (Throwable t) { errors++; log("restore err " + u + ": " + t); }
                }
                if (inTx) {
                    try { invoke(db, "setTransactionSuccessful"); } catch (Throwable ignored) {}
                }
            } finally {
                if (inTx) {
                    try { invoke(db, "endTransaction"); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            log("restore err: " + t);
        } finally {
            // 恢复只执行一次: 把标记改名, 避免每次扫描都恢复
            try {
                File done = new File(filesDir,
                        "wxremark_restore.done." + System.currentTimeMillis() + ".txt");
                if (!flag.renameTo(done)) flag.delete();
            } catch (Throwable ignored) {}
            log("restore done: restored=" + restored + " errors=" + errors);
        }
        // 2.0: 恢复备注后同步「无日期后缀」成员
        if (restored > 0 && labelEnabled()) tagMonthLabels(db, true);
    }

    // ---------- 1.2 只删除日期后缀 ----------

    /**
     * 只删除备注末尾的日期后缀, 名字原样保留; 没有后缀的不动,
     * 不恢复备份、不动其他字段。删除前备份当前 conRemark 到
     * wxremark_backup_before_remove.json (已存在则另存带时间戳文件,
     * 不覆盖原始 wxremark_backup.json)。执行后自动生成
     * wxremark_disable.txt 停用添加, 触发文件改名避免重复执行;
     * Pan 删掉 wxremark_disable.txt 即可恢复添加。
     */
    private synchronized void removeDateSuffixes(Object db) {
        dateRemoveModeCache = true;
        File flag = new File(filesDir, "wxremark_remove_date.txt");
        int removed = 0, unchanged = 0, skippedFilter = 0, errors = 0;
        boolean done = false;
        try {
            if (!tableExists(db, "rcontact")) { log("remove-date: rcontact not found"); return; }
            Set<String> cols = tableColumns(db, "rcontact");
            if (!cols.contains("username") || !cols.contains("conRemark")) {
                log("remove-date: rcontact missing username/conRemark: " + cols);
                return;
            }
            boolean hasNickname = cols.contains("nickname");
            boolean hasType = cols.contains("type");
            boolean hasVerify = cols.contains("verifyFlag");
            String self = querySelfUsername(db);
            String sql = "SELECT username"
                    + (hasNickname ? ", nickname" : ", '' AS nickname")
                    + ", conRemark"
                    + (hasType ? ", type" : ", 3 AS type")
                    + (hasVerify ? ", verifyFlag" : ", 0 AS verifyFlag")
                    + " FROM rcontact";
            List<String[]> changes = new ArrayList<String[]>(); // username,nickname,old,new
            Cursor c = null;
            try {
                c = rawQuery(db, sql, null);
                while (c != null && c.moveToNext()) {
                    String username = str(c, 0);
                    if (!isNormalFriend(username, str(c, 3), str(c, 4), self)) {
                        skippedFilter++;
                        continue;
                    }
                    String oldRemark = str(c, 2) == null ? "" : str(c, 2).trim();
                    if (!hasDateSuffix(oldRemark)) { unchanged++; continue; }
                    String newRemark = stripDateSuffix(oldRemark);
                    if (newRemark.equals(oldRemark)) { unchanged++; continue; }
                    changes.add(new String[]{username, str(c, 1), oldRemark, newRemark});
                }
            } finally { closeQuiet(c); }
            log("remove-date start: toRemove=" + changes.size()
                    + " unchanged=" + unchanged + " skippedFilter=" + skippedFilter);

            if (!changes.isEmpty()) {
                // 先备份当前备注, 备份失败则不改库 (安全优先)
                if (!backupBeforeRemove(changes)) {
                    log("remove-date ABORTED: backup failed, remarks untouched");
                    return;
                }
                boolean inTx = false;
                selfDateWrite = true;
                try {
                    try { invoke(db, "beginTransaction"); inTx = true; } catch (Throwable ignored) {}
                    for (String[] ch : changes) {
                        try {
                            execSQL(db, "UPDATE rcontact SET conRemark=? WHERE username=?",
                                    new Object[]{ch[3], ch[0]});
                            removed++;
                        } catch (Throwable t) {
                            errors++;
                            log("remove-date update err " + ch[0] + ": " + t);
                        }
                    }
                    if (inTx) {
                        try { invoke(db, "setTransactionSuccessful"); } catch (Throwable ignored) {}
                    }
                } finally {
                    selfDateWrite = false;
                    if (inTx) {
                        try { invoke(db, "endTransaction"); } catch (Throwable ignored) {}
                    }
                }
            }
            done = true;
        } catch (Throwable t) {
            errors++;
            log("remove-date err: " + t);
        } finally {
            if (done) {
                // 关键: 自动停用添加, 否则下一次周期扫描会把日期加回来
                try {
                    File dis = new File(filesDir, "wxremark_disable.txt");
                    if (!dis.exists()) {
                        writeText(dis, "WxRemark: adding disabled automatically after "
                                + "remove-date at "
                                + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                                        .format(new Date())
                                + ". Delete this file to re-enable adding dates.\n");
                    }
                    log("remove-date: wxremark_disable.txt in place, adding disabled "
                            + "(delete it to re-enable adding)");
                } catch (Throwable t) {
                    log("remove-date WARNING: cannot create wxremark_disable.txt: " + t
                            + " (dates may be re-added on next scan!)");
                }
            }
            // 触发文件只执行一次: 改名留痕 (失败也改名, 避免每10分钟重复尝试;
            // Pan 想重试重新放一个 wxremark_remove_date.txt 即可)
            try {
                File renamed = new File(filesDir, "wxremark_remove_date."
                        + (done ? "done." : "failed.")
                        + System.currentTimeMillis() + ".txt");
                if (!flag.renameTo(renamed)) flag.delete();
            } catch (Throwable ignored) {}
            lastRemovedCount = done ? removed : -1;
            log("remove-date done: removed=" + removed + " unchanged=" + unchanged
                    + " skippedFilter=" + skippedFilter + " errors=" + errors
                    + " success=" + done);
        }
    }

    /** 删除日期前备份当前 conRemark; 成功返回 true。绝不覆盖原始备份文件。 */
    private boolean backupBeforeRemove(List<String[]> changes) {
        if (filesDir == null) { log("remove-date backup: no filesDir"); return false; }
        try {
            File bf = new File(filesDir, "wxremark_backup_before_remove.json");
            if (bf.exists()) {
                bf = new File(filesDir, "wxremark_backup_before_remove."
                        + System.currentTimeMillis() + ".json");
            }
            long now = System.currentTimeMillis();
            StringBuilder sb = new StringBuilder("[\n");
            int i = 0;
            for (String[] ch : changes) {
                if (i++ > 0) sb.append(",\n");
                sb.append("{\"username\":\"").append(jsonEsc(ch[0]))
                        .append("\",\"nickname\":\"").append(jsonEsc(ch[1]))
                        .append("\",\"oldConRemark\":\"").append(jsonEsc(ch[2]))
                        .append("\",\"newConRemark\":\"").append(jsonEsc(ch[3]))
                        .append("\",\"backupTime\":").append(now).append("}");
            }
            sb.append("\n]\n");
            writeText(bf, sb.toString());
            log("remove-date backup written: " + bf.getAbsolutePath()
                    + " entries=" + changes.size());
            return true;
        } catch (Throwable t) {
            log("remove-date backup err: " + t);
            return false;
        }
    }

    // ---------- 1.3 按添加年月分标签组 ----------

    private static class LabelRow {
        long id; String name;
        LabelRow(long id, String name) { this.id = id; this.name = name; }
    }

    private boolean isMonthLabelName(String name) {
        if (name == null) return false;
        String t = name.trim();
        if (!MONTH_LABEL.matcher(t).matches()) return false;
        int y = parseInt(t.substring(0, 4), 0);
        return y >= 2011 && y <= 2027;
    }

    /** 2.0: 本模块管理的标签 (月份标签 + 「无日期后缀」) */
    private boolean isManagedLabelName(String name) {
        return isMonthLabelName(name)
                || (name != null && NO_DATE_LABEL.equals(name.trim()));
    }

    /** 备注末尾是否为 YYYY-MM-DD 日期后缀 (2.0 分组判据, 年月日合理) */
    private boolean hasFullDateSuffix(String remark) {
        if (remark == null) return false;
        Matcher m = FULL_DATE_SUFFIX.matcher(remark.trim());
        if (!m.matches() || m.group(1).trim().isEmpty()) return false;
        int y = parseInt(m.group(2), 0);
        int mo = parseInt(m.group(3), 0);
        int d = parseInt(m.group(4), 0);
        return y >= 2011 && y <= 2027 && mo >= 1 && mo <= 12 && d >= 1 && d <= 31;
    }

    /** 解析 contactLabelIds (逗号分隔) 成 ID 列表, 保序去重, 忽略空段/非数字 */
    private List<Long> parseLabelIds(String s) {
        List<Long> out = new ArrayList<Long>();
        if (s == null) return out;
        for (String part : s.split("[,;]")) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            try {
                long v = Long.parseLong(t);
                if (v > 0 && !out.contains(v)) out.add(v);
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /**
     * 按现有数据格式拼 contactLabelIds: 原串带空格分隔就用 ", ",
     * 以逗号结尾就保留结尾逗号; 原串为空时按全局样本格式 (globalTrailingComma)。
     */
    private String formatLabelIds(List<Long> ids, String original,
                                  boolean globalTrailingComma, boolean globalSpace) {
        if (ids.isEmpty()) return "";
        boolean space = globalSpace;
        boolean trailing = globalTrailingComma;
        if (original != null && !original.trim().isEmpty()) {
            space = original.contains(", ");
            trailing = original.trim().endsWith(",");
        }
        String sep = space ? ", " : ",";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(ids.get(i));
        }
        if (trailing) sb.append(",");
        return sb.toString();
    }

    /** 读 ContactLabel 全表: id->name, name->id, 最大 ID, 时间单位 (秒/毫秒按现有值判断) */
    private Map<Long, String> readLabels(Object db, Map<String, Long> nameToId,
                                         long[] maxIdOut, boolean[] timeIsMsOut)
            throws Exception {
        Map<Long, String> idToName = new LinkedHashMap<Long, String>();
        long maxId = 0;
        long maxTime = 0;
        Cursor c = null;
        try {
            c = rawQuery(db, "SELECT labelID, labelName, createTime, lastUseTime "
                    + "FROM ContactLabel", null);
            while (c != null && c.moveToNext()) {
                if (c.isNull(0)) continue;
                long id = c.getLong(0);
                String name = c.isNull(1) ? "" : c.getString(1);
                idToName.put(id, name);
                if (name != null && !name.trim().isEmpty()
                        && !nameToId.containsKey(name.trim())) {
                    nameToId.put(name.trim(), id);
                }
                if (id > maxId) maxId = id;
                for (int i = 2; i <= 3; i++) {
                    if (!c.isNull(i)) {
                        long v = c.getLong(i);
                        if (v > maxTime) maxTime = v;
                    }
                }
            }
        } finally { closeQuiet(c); }
        maxIdOut[0] = maxId;
        // 现有 createTime/lastUseTime 是毫秒 (>1e12) 还是秒 (~1e9), 新建标签跟随
        timeIsMsOut[0] = maxTime > 100000000000L;
        return idToName;
    }

    /**
     * 操作前备份: ContactLabel 全表 + 相关好友 contactLabelIds,
     * 写微信 files/wxremark_backup_before_label.json (删除时用
     * wxremark_backup_before_remove_label.json), 已存在另存带时间戳。
     * 成功返回 true; 失败返回 false, 调用方中止不改库。
     */
    private boolean backupBeforeLabel(Object db, String fileBase,
                                      List<String[]> friendLabelIds) {
        if (filesDir == null) { log("label backup: no filesDir"); return false; }
        try {
            File bf = new File(filesDir, fileBase + ".json");
            if (bf.exists()) {
                bf = new File(filesDir, fileBase + "."
                        + System.currentTimeMillis() + ".json");
            }
            StringBuilder sb = new StringBuilder();
            sb.append("{\"backupTime\":").append(System.currentTimeMillis())
                    .append(",\"contactLabels\":[\n");
            Cursor c = null;
            int n = 0;
            try {
                c = rawQuery(db, "SELECT labelID, labelName, labelPYFull, "
                        + "labelPYShort, createTime, isTemporary, lastUseTime "
                        + "FROM ContactLabel", null);
                while (c != null && c.moveToNext()) {
                    if (n++ > 0) sb.append(",\n");
                    sb.append("{\"labelID\":").append(c.isNull(0) ? 0 : c.getLong(0))
                            .append(",\"labelName\":\"").append(jsonEsc(str(c, 1)))
                            .append("\",\"labelPYFull\":\"").append(jsonEsc(str(c, 2)))
                            .append("\",\"labelPYShort\":\"").append(jsonEsc(str(c, 3)))
                            .append("\",\"createTime\":").append(c.isNull(4) ? 0 : c.getLong(4))
                            .append(",\"isTemporary\":").append(c.isNull(5) ? 0 : c.getLong(5))
                            .append(",\"lastUseTime\":").append(c.isNull(6) ? 0 : c.getLong(6))
                            .append("}");
                }
            } finally { closeQuiet(c); }
            sb.append("\n],\"friendContactLabelIds\":[\n");
            int i = 0;
            for (String[] f : friendLabelIds) {
                if (i++ > 0) sb.append(",\n");
                sb.append("{\"username\":\"").append(jsonEsc(f[0]))
                        .append("\",\"contactLabelIds\":\"").append(jsonEsc(f[1]))
                        .append("\"}");
            }
            sb.append("\n]}\n");
            writeText(bf, sb.toString());
            log("label backup written: " + bf.getAbsolutePath()
                    + " labels=" + n + " friends=" + friendLabelIds.size());
            return true;
        } catch (Throwable t) {
            log("label backup err: " + t);
            return false;
        }
    }

    /**
     * 1.4: 分/删月份标签后清 ContactLabelCache, 促使微信重建标签缓存、
     * 标签页刷新显示 (1.3 只改 ContactLabel/contactLabelIds, 标签页
     * 可能仍显示旧缓存, Pan 以为没执行)。表不存在容错跳过。
     * 返回清掉的行数, -1=表不存在/失败。
     */
    private int clearLabelCache(Object db) {
        return clearLabelCache(db, false);
    }

    private int clearLabelCache(Object db, boolean quiet) {
        try {
            if (!tableExists(db, "ContactLabelCache")) {
                log("ContactLabelCache not found, skip cache clear");
                return -1;
            }
            long rows = -1;
            Cursor c = null;
            try {
                c = rawQuery(db, "SELECT COUNT(*) FROM ContactLabelCache", null);
                if (c != null && c.moveToFirst() && !c.isNull(0)) rows = c.getLong(0);
            } finally { closeQuiet(c); }
            selfLabelWrite = true;
            try {
                execSQL(db, "DELETE FROM ContactLabelCache", new Object[0]);
            } finally { selfLabelWrite = false; }
            if (!quiet) {
                log("ContactLabelCache cleared: rows=" + rows
                        + " (WeChat will rebuild label cache; force-stop and "
                        + "reopen WeChat if label page still stale)");
            }
            return rows > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) rows;
        } catch (Throwable t) {
            log("ContactLabelCache clear err (ignored): " + t);
            return -1;
        }
    }

    /**
     * 按添加年月分标签: 正常好友按 rcontact.createTime 年月进 YYYY-MM 标签。
     * 已有同名标签复用, 没有新建 (labelID=现有最大+1 递增); 只移除旧的
     * 月份形如标签 (纠错), Pan 原有标签不动; 幂等。本地建标签不同步
     * 服务器, 可能被同步覆盖 / labelID 与服务器分配冲突 (README 已写明)。
     */
    private synchronized void tagMonthLabels(Object db) {
        tagMonthLabels(db, false);
    }

    /**
     * watchdog=true 时为 1.5 守护重建: 不重复写备份 (首次分标签已有备份,
     * 避免同步每删一次就堆一个备份文件), 日志只记一行 label-watchdog。
     */
    private synchronized void tagMonthLabels(Object db, boolean watchdog) {
        int labelsCreated = 0, friendsTagged = 0, unchanged = 0;
        int skippedNoDate = 0, skippedFilter = 0, errors = 0;
        int noDateMembers = 0, noDateAdded = 0, noDateRemoved = 0;
        long noDateLabelId = -1L;
        boolean done = false;
        try {
            if (!tableExists(db, "ContactLabel") || !tableExists(db, "rcontact")) {
                log("label-month: ContactLabel/rcontact table not found");
                return;
            }
            Set<String> lcols = tableColumns(db, "ContactLabel");
            Set<String> rcols = tableColumns(db, "rcontact");
            if (!lcols.contains("labelID") || !lcols.contains("labelName")
                    || !rcols.contains("username") || !rcols.contains("contactLabelIds")
                    || !rcols.contains("createTime")) {
                log("label-month: missing columns labelCols=" + lcols
                        + " rcontactHasContactLabelIds=" + rcols.contains("contactLabelIds")
                        + " rcontactHasCreateTime=" + rcols.contains("createTime"));
                return;
            }
            Map<String, Long> nameToId = new LinkedHashMap<String, Long>();
            long[] maxId = new long[1];
            boolean[] timeIsMs = new boolean[1];
            Map<Long, String> idToName = readLabels(db, nameToId, maxId, timeIsMs);
            if (!watchdog) {
                log("label-month start: existingLabels=" + idToName.size()
                        + " maxLabelID=" + maxId[0] + " timeUnit="
                        + (timeIsMs[0] ? "ms" : "s"));
            }

            boolean hasType = rcols.contains("type");
            boolean hasVerify = rcols.contains("verifyFlag");
            boolean hasRemark = rcols.contains("conRemark");
            String self = querySelfUsername(db);
            String sql = "SELECT username, contactLabelIds, createTime"
                    + (hasType ? ", type" : ", 3 AS type")
                    + (hasVerify ? ", verifyFlag" : ", 0 AS verifyFlag")
                    + (hasRemark ? ", conRemark" : ", '' AS conRemark")
                    + " FROM rcontact";
            long now = System.currentTimeMillis();
            SimpleDateFormat monthFmt = new SimpleDateFormat("yyyy-MM", Locale.US);
            // 先读全部好友并统计现有 contactLabelIds 格式 (结尾逗号/空格分隔)
            List<String[]> rows = new ArrayList<String[]>(); // username,ids,createTime,type,verify,conRemark
            int sampleN = 0, sampleTrailing = 0, sampleSpace = 0;
            Cursor c = null;
            try {
                c = rawQuery(db, sql, null);
                while (c != null && c.moveToNext()) {
                    String ids = str(c, 1);
                    rows.add(new String[]{str(c, 0), ids,
                            c.isNull(2) ? "0" : String.valueOf(c.getLong(2)),
                            str(c, 3), str(c, 4), str(c, 5)});
                    if (ids != null && !ids.trim().isEmpty()) {
                        sampleN++;
                        if (ids.trim().endsWith(",")) sampleTrailing++;
                        if (ids.contains(", ")) sampleSpace++;
                    }
                }
            } finally { closeQuiet(c); }
            boolean globalTrailing = sampleN > 0 && sampleTrailing * 2 > sampleN;
            boolean globalSpace = sampleN > 0 && sampleSpace * 2 > sampleN;
            if (!watchdog) {
                log("label-month contactLabelIds format: samples=" + sampleN
                        + " trailingComma=" + globalTrailing + " spaceSep=" + globalSpace);
            }

            // 1.5: 先算每个好友的年月, 并对"标签行已被同步删掉、但好友
            // contactLabelIds 里还残留旧 ID"的月份投票推断旧 labelID,
            // 重建时优先复用旧 ID, 好友身上的引用不用改、不会错位。
            Map<String, String> friendMonth = new LinkedHashMap<String, String>();
            Map<String, Map<Long, Integer>> danglingVotes =
                    new LinkedHashMap<String, Map<Long, Integer>>();
            Set<String> months = new HashSet<String>();
            for (String[] r : rows) {
                if (!isNormalFriend(r[0], r[3], r[4], self)) continue;
                long ct = 0;
                try { ct = Long.parseLong(r[2]); } catch (Throwable ignored) {}
                long ms = parseTimeValue(ct, now);
                if (ms <= 0) continue;
                String month = monthFmt.format(new Date(ms));
                if (!isMonthLabelName(month)) continue;
                friendMonth.put(r[0], month);
                months.add(month);
                if (nameToId.containsKey(month)) continue; // 标签还在, 不用推断
                for (Long id : parseLabelIds(r[1])) {
                    if (idToName.containsKey(id)) continue; // 还存在的标签, 不是残留
                    Map<Long, Integer> votes = danglingVotes.get(month);
                    if (votes == null) {
                        votes = new LinkedHashMap<Long, Integer>();
                        danglingVotes.put(month, votes);
                    }
                    Integer v = votes.get(id);
                    votes.put(id, v == null ? 1 : v + 1);
                }
            }
            // 2.0: 「无日期后缀」期望成员 = 正常好友中备注没有
            // YYYY-MM-DD 后缀者 (与月份标签同一好友筛选; 没有添加
            // 时间的好友也算, 他们只是没有月份标签)。标签行被同步
            // 删掉时, 同样对期望成员身上的残留 ID 投票推断旧 ID。
            Set<String> noDateUsers = new HashSet<String>();
            for (String[] r : rows) {
                if (!isNormalFriend(r[0], r[3], r[4], self)) continue;
                if (hasRemark && !hasFullDateSuffix(r[5])) noDateUsers.add(r[0]);
            }
            noDateMembers = noDateUsers.size();
            if (!nameToId.containsKey(NO_DATE_LABEL)) {
                Map<Long, Integer> votes = new LinkedHashMap<Long, Integer>();
                for (String[] r : rows) {
                    if (!noDateUsers.contains(r[0])) continue;
                    for (Long id : parseLabelIds(r[1])) {
                        if (idToName.containsKey(id)) continue;
                        Integer v = votes.get(id);
                        votes.put(id, v == null ? 1 : v + 1);
                    }
                }
                if (!votes.isEmpty()) danglingVotes.put(NO_DATE_LABEL, votes);
            }
            expectedMonths = months;
            // 每月取票数最高的残留 ID (并列最高则不推断); 同一 ID 被多个
            // 月份争抢时票高者得, 其余走新分配。
            Map<String, Long> inferredId = new LinkedHashMap<String, Long>();
            Map<Long, Integer> claimedVotes = new LinkedHashMap<Long, Integer>();
            for (Map.Entry<String, Map<Long, Integer>> e : danglingVotes.entrySet()) {
                long bestId = -1; int bestVotes = 0; boolean tie = false;
                for (Map.Entry<Long, Integer> v : e.getValue().entrySet()) {
                    if (v.getValue() > bestVotes) {
                        bestVotes = v.getValue(); bestId = v.getKey(); tie = false;
                    } else if (v.getValue() == bestVotes) {
                        tie = true;
                    }
                }
                if (bestId <= 0 || tie) continue;
                Integer claimed = claimedVotes.get(bestId);
                if (claimed != null && claimed >= bestVotes) continue;
                // 抢下该 ID, 之前占用它的月份改走新分配
                for (Map.Entry<String, Long> prev
                        : new ArrayList<Map.Entry<String, Long>>(inferredId.entrySet())) {
                    if (prev.getValue().longValue() == bestId) {
                        inferredId.remove(prev.getKey());
                    }
                }
                inferredId.put(e.getKey(), bestId);
                claimedVotes.put(bestId, bestVotes);
            }

            List<LabelRow> toCreate = new ArrayList<LabelRow>();
            List<String[]> changes = new ArrayList<String[]>(); // username,oldIds,newIds
            List<String[]> backupFriends = new ArrayList<String[]>();
            long nextId = maxId[0] + 1;
            // 2.0: 「无日期后缀」标签先定 ID (已有复用 / 残留旧 ID
            // 推断 / 新分配), 即使当前没有成员也建出来。
            {
                Long existing = nameToId.get(NO_DATE_LABEL);
                if (existing != null) {
                    noDateLabelId = existing.longValue();
                } else {
                    Long inf = inferredId.get(NO_DATE_LABEL);
                    if (inf != null && !idToName.containsKey(inf)) {
                        noDateLabelId = inf.longValue();
                    } else {
                        while (idToName.containsKey(nextId)) nextId++;
                        noDateLabelId = nextId++;
                    }
                    nameToId.put(NO_DATE_LABEL, noDateLabelId);
                    idToName.put(noDateLabelId, NO_DATE_LABEL);
                    toCreate.add(new LabelRow(noDateLabelId, NO_DATE_LABEL));
                }
            }
            for (String[] r : rows) {
                String username = r[0];
                if (!isNormalFriend(username, r[3], r[4], self)) { skippedFilter++; continue; }
                backupFriends.add(new String[]{username, r[1] == null ? "" : r[1]});
                try {
                    // 月份标签: 按添加年月; 无添加时间只跳过月份标签,
                    // 仍参与「无日期后缀」分组。
                    Long wantId = null;
                    long ct = 0;
                    try { ct = Long.parseLong(r[2]); } catch (Throwable ignored) {}
                    long ms = parseTimeValue(ct, now);
                    String month = ms > 0 ? monthFmt.format(new Date(ms)) : null;
                    if (month == null || !isMonthLabelName(month)) {
                        skippedNoDate++;
                    } else {
                        wantId = nameToId.get(month);
                        if (wantId == null) {
                            Long inf = inferredId.get(month);
                            if (inf != null && !idToName.containsKey(inf)) {
                                wantId = inf; // 复用同步删掉前的旧 ID
                            } else {
                                while (idToName.containsKey(nextId)) nextId++;
                                wantId = nextId++;
                            }
                            nameToId.put(month, wantId);
                            idToName.put(wantId, month);
                            toCreate.add(new LabelRow(wantId, month));
                        }
                    }
                    boolean wantNoDate = noDateUsers.contains(username);
                    List<Long> oldIds = parseLabelIds(r[1]);
                    List<Long> newIds = new ArrayList<Long>();
                    for (Long id : oldIds) {
                        String nm = idToName.get(id);
                        // 只摘旧月份标签 (纠错) 与不该在的「无日期后缀」;
                        // 原有标签 (含未知 ID) 保留
                        if (nm != null && isMonthLabelName(nm) && !id.equals(wantId)) continue;
                        if (id.longValue() == noDateLabelId && !wantNoDate) continue;
                        newIds.add(id);
                    }
                    if (wantId != null && !newIds.contains(wantId)) newIds.add(wantId);
                    if (wantNoDate && !newIds.contains(noDateLabelId)) {
                        newIds.add(noDateLabelId);
                    }
                    boolean hadNoDate = oldIds.contains(noDateLabelId);
                    if (wantNoDate && !hadNoDate) noDateAdded++;
                    if (!wantNoDate && hadNoDate) noDateRemoved++;
                    String newStr = formatLabelIds(newIds, r[1],
                            globalTrailing, globalSpace);
                    String oldStr = r[1] == null ? "" : r[1].trim();
                    if (newStr.equals(oldStr)) { unchanged++; continue; }
                    changes.add(new String[]{username, oldStr, newStr});
                } catch (Throwable t) {
                    errors++;
                    log("label-month friend err " + username + ": " + t);
                }
            }

            if (!toCreate.isEmpty() || !changes.isEmpty()) {
                boolean needBackup = !watchdog || filesDir == null
                        || !new File(filesDir,
                                "wxremark_backup_before_label.json").exists();
                if (needBackup && !backupBeforeLabel(db,
                        "wxremark_backup_before_label", backupFriends)) {
                    log("label-month ABORTED: backup failed, labels untouched");
                    return;
                }
                long nowVal = timeIsMs[0] ? now : now / 1000L;
                boolean inTx = false;
                selfLabelWrite = true;
                try {
                    try { invoke(db, "beginTransaction"); inTx = true; } catch (Throwable ignored) {}
                    for (LabelRow lr : toCreate) {
                        try {
                            execSQL(db, "INSERT INTO ContactLabel (labelID, labelName, "
                                            + "labelPYFull, labelPYShort, createTime, "
                                            + "isTemporary, lastUseTime) "
                                            + "VALUES (?,?,?,?,?,0,?)",
                                    new Object[]{lr.id, lr.name, lr.name, lr.name,
                                            nowVal, nowVal});
                            labelsCreated++;
                        } catch (Throwable t) {
                            errors++;
                            log("label-month create err " + lr.name + ": " + t);
                        }
                    }
                    for (String[] ch : changes) {
                        try {
                            execSQL(db, "UPDATE rcontact SET contactLabelIds=? "
                                            + "WHERE username=?",
                                    new Object[]{ch[2], ch[0]});
                            friendsTagged++;
                        } catch (Throwable t) {
                            errors++;
                            log("label-month update err " + ch[0] + ": " + t);
                        }
                    }
                    if (inTx) {
                        try { invoke(db, "setTransactionSuccessful"); } catch (Throwable ignored) {}
                    }
                } finally {
                    selfLabelWrite = false;
                    if (inTx) {
                        try { invoke(db, "endTransaction"); } catch (Throwable ignored) {}
                    }
                }
            }
            // 更新守护/拦截用的管理标签 ID 集合 (月份 + 无日期后缀)
            knownManagedLabelIds.clear();
            for (Map.Entry<Long, String> e : idToName.entrySet()) {
                if (isManagedLabelName(e.getValue())) knownManagedLabelIds.add(e.getKey());
            }
            knownNoDateLabelId = noDateLabelId;
            done = true;
        } catch (Throwable t) {
            errors++;
            log("label-month err: " + t);
        } finally {
            selfLabelWrite = false;
            int cacheCleared = done ? clearLabelCache(db, watchdog) : -1;
            lastLabelCount = done ? friendsTagged : -1;
            lastLabelDetail = "新建标签 " + labelsCreated + " 个，无日期后缀 "
                    + noDateMembers + " 人";
            int monthLabels = knownManagedLabelIds.size()
                    - (knownNoDateLabelId > 0 ? 1 : 0);
            if (watchdog) {
                // 守护只记一行, 避免每分钟刷屏
                if (labelsCreated > 0 || friendsTagged > 0 || errors > 0) {
                    log("label-watchdog recreated=" + labelsCreated
                            + " retagged=" + friendsTagged
                            + " monthLabels=" + monthLabels
                            + " noDateMembers=" + noDateMembers
                            + " noDateAdded=" + noDateAdded
                            + " noDateRemoved=" + noDateRemoved
                            + " errors=" + errors);
                }
            } else {
                log("label-month done: labelsCreated=" + labelsCreated
                        + " friendsTagged=" + friendsTagged + " unchanged=" + unchanged
                        + " skippedNoDate=" + skippedNoDate
                        + " skippedFilter=" + skippedFilter + " errors=" + errors
                        + " cacheCleared=" + cacheCleared
                        + " monthLabels=" + monthLabels
                        + " noDateLabelId=" + noDateLabelId
                        + " noDateMembers=" + noDateMembers
                        + " noDateAdded=" + noDateAdded
                        + " noDateRemoved=" + noDateRemoved
                        + " success=" + done);
            }
        }
    }

    /**
     * 删除月份标签: 只删名字形如 YYYY-MM 的标签——从所有联系人
     * contactLabelIds 移除并删 ContactLabel 行; Pan 原有标签不碰。
     * 执行后停用自动分标签 (标记文件由 executeLabelRemove 删除)。
     */
    private synchronized void removeMonthLabels(Object db) {
        int labelsRemoved = 0, friendsUntagged = 0, unchanged = 0, errors = 0;
        boolean done = false;
        try {
            if (!tableExists(db, "ContactLabel") || !tableExists(db, "rcontact")) {
                log("remove-label: ContactLabel/rcontact table not found");
                return;
            }
            Map<String, Long> nameToId = new LinkedHashMap<String, Long>();
            long[] maxId = new long[1];
            boolean[] timeIsMs = new boolean[1];
            Map<Long, String> idToName = readLabels(db, nameToId, maxId, timeIsMs);
            // 2.0: 月份标签 + 「无日期后缀」一并删除
            Set<Long> monthIds = new HashSet<Long>();
            int monthCount = 0, noDateCount = 0;
            for (Map.Entry<Long, String> e : idToName.entrySet()) {
                if (isMonthLabelName(e.getValue())) { monthIds.add(e.getKey()); monthCount++; }
                else if (NO_DATE_LABEL.equals(e.getValue() == null ? ""
                        : e.getValue().trim())) { monthIds.add(e.getKey()); noDateCount++; }
            }
            log("remove-label start: monthLabels=" + monthCount
                    + " noDateLabels=" + noDateCount
                    + " existingLabels=" + idToName.size());
            if (monthIds.isEmpty()) {
                expectedMonths = null;
                knownManagedLabelIds.clear();
                knownNoDateLabelId = -1L;
                done = true;
                return;
            }

            // 所有联系人 (不只正常好友) 身上的月份标签都摘掉
            List<String[]> changes = new ArrayList<String[]>();
            List<String[]> backupFriends = new ArrayList<String[]>();
            int sampleN = 0, sampleTrailing = 0, sampleSpace = 0;
            Cursor c = null;
            try {
                c = rawQuery(db, "SELECT username, contactLabelIds FROM rcontact "
                        + "WHERE contactLabelIds IS NOT NULL AND contactLabelIds<>''",
                        null);
                while (c != null && c.moveToNext()) {
                    String username = str(c, 0);
                    String ids = str(c, 1);
                    if (ids != null && !ids.trim().isEmpty()) {
                        sampleN++;
                        if (ids.trim().endsWith(",")) sampleTrailing++;
                        if (ids.contains(", ")) sampleSpace++;
                    }
                    List<Long> oldIds = parseLabelIds(ids);
                    boolean has = false;
                    for (Long id : oldIds) if (monthIds.contains(id)) { has = true; break; }
                    if (!has) { unchanged++; continue; }
                    backupFriends.add(new String[]{username, ids == null ? "" : ids});
                    List<Long> newIds = new ArrayList<Long>();
                    for (Long id : oldIds) {
                        if (!monthIds.contains(id)) newIds.add(id);
                    }
                    boolean globalTrailing = sampleN > 0 && sampleTrailing * 2 > sampleN;
                    boolean globalSpace = sampleN > 0 && sampleSpace * 2 > sampleN;
                    changes.add(new String[]{username,
                            ids == null ? "" : ids.trim(),
                            formatLabelIds(newIds, ids, globalTrailing, globalSpace)});
                }
            } finally { closeQuiet(c); }

            if (!backupBeforeLabel(db, "wxremark_backup_before_remove_label",
                    backupFriends)) {
                log("remove-label ABORTED: backup failed, labels untouched");
                return;
            }
            boolean inTx = false;
            selfLabelWrite = true;
            try {
                try { invoke(db, "beginTransaction"); inTx = true; } catch (Throwable ignored) {}
                for (String[] ch : changes) {
                    try {
                        execSQL(db, "UPDATE rcontact SET contactLabelIds=? "
                                        + "WHERE username=?",
                                new Object[]{ch[2], ch[0]});
                        friendsUntagged++;
                    } catch (Throwable t) {
                        errors++;
                        log("remove-label update err " + ch[0] + ": " + t);
                    }
                }
                for (Long id : monthIds) {
                    try {
                        execSQL(db, "DELETE FROM ContactLabel WHERE labelID=?",
                                new Object[]{id});
                        labelsRemoved++;
                    } catch (Throwable t) {
                        errors++;
                        log("remove-label delete err id=" + id + ": " + t);
                    }
                }
                if (inTx) {
                    try { invoke(db, "setTransactionSuccessful"); } catch (Throwable ignored) {}
                }
            } finally {
                selfLabelWrite = false;
                if (inTx) {
                    try { invoke(db, "endTransaction"); } catch (Throwable ignored) {}
                }
            }
            // 守护状态清掉: 删完不再自动重建 (开关也已关)
            expectedMonths = null;
            knownManagedLabelIds.clear();
            knownNoDateLabelId = -1L;
            done = true;
        } catch (Throwable t) {
            errors++;
            log("remove-label err: " + t);
        } finally {
            selfLabelWrite = false;
            int cacheCleared = done ? clearLabelCache(db) : -1;
            lastLabelCount = done ? friendsUntagged : -1;
            lastLabelDetail = "删除标签 " + labelsRemoved + " 个";
            log("remove-label done: labelsRemoved=" + labelsRemoved
                    + " friendsUntagged=" + friendsUntagged + " unchanged=" + unchanged
                    + " errors=" + errors + " cacheCleared=" + cacheCleared
                    + " success=" + done);
        }
    }



    // ---------- 1.6 日期守护 + 同步写回改写 ----------

    /** 删除日期模式: 本地停用标记在, 或界面按钮模式为 remove */
    private boolean dateRemoveMode() {
        if ("remove".equals(providerMode)) return true;
        return filesDir != null
                && new File(filesDir, "wxremark_disable.txt").exists();
    }

    /**
     * 每 60 秒检查 (仅删除模式): 服务器同步把部分 conRemark 恢复成
     * 带日期版本时, 立即再删后缀 (只删后缀, 名字保留)。只查备注
     * 形如 "... YYYY-MM" / "... YYYY-MM-DD" 的正常好友, 无变化
     * 不写库不记日志; 有变化记一行 date-watchdog removed=N。
     * 守护再删不重复写备份 (点「删除日期」时已有删除前备份)。
     */
    private synchronized void dateWatchdog() {
        dateRemoveModeCache = dateRemoveMode();
        if (!dateRemoveModeCache) return;
        Object db = dbRef == null ? null : dbRef.get();
        if (db == null) return;
        try {
            Object open = invoke(db, "isOpen");
            if (Boolean.FALSE.equals(open)) return;
        } catch (Throwable ignored) {}
        if (!tableExists(db, "rcontact")) return;
        Set<String> cols = tableColumns(db, "rcontact");
        if (!cols.contains("username") || !cols.contains("conRemark")) return;
        boolean hasType = cols.contains("type");
        boolean hasVerify = cols.contains("verifyFlag");
        String self = querySelfUsername(db);
        String sql = "SELECT username, conRemark"
                + (hasType ? ", type" : ", 3 AS type")
                + (hasVerify ? ", verifyFlag" : ", 0 AS verifyFlag")
                + " FROM rcontact WHERE conRemark LIKE '% ____-__'"
                + " OR conRemark LIKE '% ____-__-__'";
        List<String[]> changes = new ArrayList<String[]>();
        Cursor c = null;
        try {
            c = rawQuery(db, sql, null);
            while (c != null && c.moveToNext()) {
                String username = str(c, 0);
                if (!isNormalFriend(username, str(c, 2), str(c, 3), self)) continue;
                String oldRemark = str(c, 1) == null ? "" : str(c, 1).trim();
                if (!hasDateSuffix(oldRemark)) continue;
                String newRemark = stripDateSuffix(oldRemark);
                if (!newRemark.equals(oldRemark)) {
                    changes.add(new String[]{username, newRemark});
                }
            }
        } catch (Throwable t) {
            log("date-watchdog check err: " + t);
            return;
        } finally { closeQuiet(c); }
        if (changes.isEmpty()) return; // 无被恢复的后缀: 不写库不记日志
        int removed = 0, errors = 0;
        boolean inTx = false;
        selfDateWrite = true;
        try {
            try { invoke(db, "beginTransaction"); inTx = true; } catch (Throwable ignored) {}
            for (String[] ch : changes) {
                try {
                    execSQL(db, "UPDATE rcontact SET conRemark=? WHERE username=?",
                            new Object[]{ch[1], ch[0]});
                    removed++;
                } catch (Throwable t) { errors++; }
            }
            if (inTx) {
                try { invoke(db, "setTransactionSuccessful"); } catch (Throwable ignored) {}
            }
        } finally {
            selfDateWrite = false;
            if (inTx) {
                try { invoke(db, "endTransaction"); } catch (Throwable ignored) {}
            }
        }
        if (removed > 0 || errors > 0) {
            log("date-watchdog removed=" + removed + " errors=" + errors
                    + " (sync restored date suffixes, stripped again)");
        }
        // 2.0: 后缀被再删后, 标签启用时同步「无日期后缀」成员
        if (removed > 0 && labelEnabled()) tagMonthLabels(db, true);
    }

    /**
     * 保守改写同步对 rcontact 的写入 (仅删除模式): 若写入的 conRemark
     * 带日期后缀, 只把后缀去掉再放行, 其他字段/整行写入照常, 不整行
     * 拦截 (避免影响联系人其他信息同步)。覆盖:
     *  - update/updateWithOnConflict/insert/insertWithOnConflict/replace
     *    (table, ContentValues, ...) 的 conRemark 值;
     *  - execSQL("UPDATE/INSERT ... rcontact ... conRemark ...", bindArgs)
     *    绑定参数里带后缀的字符串。
     * SQL 字面量里写死备注的解析不准, 放行靠 60 秒守护再删。
     * 本模块自己的写库 (selfDateWrite) 不改。注意: 删除模式下 Pan
     * 手动改备注若带日期后缀, 也会被去掉 (README 已写明)。
     */
    private void rewriteDateSuffixWrite(String method,
                                        HookParam param) {
        if (!dateRemoveModeCache || selfDateWrite) return;
        Object db = dbRef == null ? null : dbRef.get();
        if (db == null || param.thisObject != db) return;
        Object[] args = param.args;
        if (args == null || args.length == 0) return;
        int rewrote = 0;
        if ("execSQL".equals(method)) {
            if (!(args[0] instanceof String)) return;
            String low = ((String) args[0]).toLowerCase(Locale.US);
            if (!low.contains("rcontact") || !low.contains("conremark")) return;
            if (args.length > 1 && args[1] instanceof Object[]) {
                Object[] bind = (Object[]) args[1];
                for (int i = 0; i < bind.length; i++) {
                    if (bind[i] instanceof String) {
                        String v = ((String) bind[i]).trim();
                        if (hasDateSuffix(v)) {
                            bind[i] = stripDateSuffix(v);
                            rewrote++;
                        }
                    }
                }
            }
        } else if ("update".equals(method) || "updateWithOnConflict".equals(method)
                || "insert".equals(method) || "insertWithOnConflict".equals(method)
                || "replace".equals(method)) {
            if (!(args[0] instanceof String)
                    || !"rcontact".equalsIgnoreCase(((String) args[0]).trim())) {
                return;
            }
            // ContentValues 在第 2 个参数 (update/insert/replace 均为此位)
            if (args.length < 2 || !(args[1] instanceof ContentValues)) return;
            ContentValues cv = (ContentValues) args[1];
            String v = null;
            try { v = cv.getAsString("conRemark"); } catch (Throwable ignored) {}
            if (v != null && hasDateSuffix(v.trim())) {
                cv.put("conRemark", stripDateSuffix(v.trim()));
                rewrote++;
            }
        } else {
            return;
        }
        if (rewrote > 0) {
            dateBlockedSinceLog += rewrote;
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastDateBlockedLogAt >= 60_000L) {
                lastDateBlockedLogAt = nowMs;
                log("date-watchdog rewrote sync conRemark writes: n="
                        + dateBlockedSinceLog
                        + " (date suffix stripped, remove mode)");
                dateBlockedSinceLog = 0;
            }
        }
    }

    // ---------- 1.5 标签守护 + 同步删除拦截 ----------

    /**
     * 每 60 秒轻量检查: 月份标签启用且已知期望年月集合时, 只查
     * ContactLabel 里月份标签名字集合; 齐全不写库不记日志, 缺失
     * (被服务器同步删掉) 立即走 tagMonthLabels 守护重建。
     * 期望集合未知 (进程刚启动还没扫过) 时跳过, 等首次扫描建立。
     */
    private synchronized void labelWatchdog() {
        if (!labelEnabled()) { labelEnabledCache = false; return; }
        labelEnabledCache = true;
        Set<String> expected = expectedMonths;
        Object db = dbRef == null ? null : dbRef.get();
        if (db == null) return;
        try {
            Object open = invoke(db, "isOpen");
            if (Boolean.FALSE.equals(open)) return;
        } catch (Throwable ignored) {}
        Set<String> present = new HashSet<String>();
        long presentNoDateId = -1L;
        Cursor c = null;
        try {
            c = rawQuery(db, "SELECT labelID, labelName FROM ContactLabel", null);
            while (c != null && c.moveToNext()) {
                String name = str(c, 1).trim();
                if (isMonthLabelName(name)) {
                    present.add(name);
                    if (!c.isNull(0)) knownManagedLabelIds.add(c.getLong(0));
                } else if (NO_DATE_LABEL.equals(name)) {
                    present.add(name);
                    if (!c.isNull(0)) {
                        presentNoDateId = c.getLong(0);
                        knownManagedLabelIds.add(presentNoDateId);
                        knownNoDateLabelId = presentNoDateId;
                    }
                }
            }
        } catch (Throwable t) {
            log("label-watchdog check err: " + t);
            return;
        } finally { closeQuiet(c); }
        if (expected == null) return; // 等首次扫描建期望集合
        boolean missing = !present.contains(NO_DATE_LABEL);
        for (String m : expected) {
            if (!present.contains(m)) { missing = true; break; }
        }
        if (missing) { tagMonthLabels(db, true); return; }
        // 2.0: 标签齐全时再查「无日期后缀」成员是否与备注一致
        // (手动改备注 / 同步改备注 / 加删日期后成员要同步增减);
        // 一致不写库不记日志, 不一致走 tagMonthLabels 守护同步。
        if (presentNoDateId <= 0) return;
        if (noDateMembershipDrift(db, presentNoDateId)) {
            tagMonthLabels(db, true);
        }
    }

    /**
     * 2.0 轻量检查: 正常好友中备注没有 YYYY-MM-DD 后缀者, 是否都
     * 在「无日期后缀」标签里、带后缀者是否都不在。只读不写。
     */
    private boolean noDateMembershipDrift(Object db, long noDateId) {
        try {
            if (!tableExists(db, "rcontact")) return false;
            Set<String> rcols = tableColumns(db, "rcontact");
            if (!rcols.contains("username") || !rcols.contains("contactLabelIds")
                    || !rcols.contains("conRemark")) return false;
            boolean hasType = rcols.contains("type");
            boolean hasVerify = rcols.contains("verifyFlag");
            String self = querySelfUsername(db);
            String sql = "SELECT username, contactLabelIds, conRemark"
                    + (hasType ? ", type" : ", 3 AS type")
                    + (hasVerify ? ", verifyFlag" : ", 0 AS verifyFlag")
                    + " FROM rcontact";
            Cursor c = null;
            try {
                c = rawQuery(db, sql, null);
                while (c != null && c.moveToNext()) {
                    if (!isNormalFriend(str(c, 0), str(c, 3), str(c, 4), self)) {
                        continue;
                    }
                    boolean want = !hasFullDateSuffix(str(c, 2));
                    boolean has = parseLabelIds(str(c, 1)).contains(noDateId);
                    if (want != has) return true;
                }
            } finally { closeQuiet(c); }
            return false;
        } catch (Throwable t) {
            log("label-watchdog no-date check err: " + t);
            return false;
        }
    }

    /**
     * 保守拦截服务器同步对本地月份标签的删除。只拦"删除目标能明确
     * 解析、且全部是已知月份标签 ID"的 ContactLabel 删除:
     *  - delete/deleteWithOnConflict(table, whereClause, whereArgs)
     *  - execSQL("DELETE FROM ContactLabel WHERE labelID=... [IN (...)]")
     * 整表清空、混合删除、解析不出目标、原有标签删除一律放行,
     * 靠 60 秒守护事后重建, 不影响微信正常删标签。本模块自己的
     * 写库 (selfLabelWrite) 和月份标签未启用时不拦。
     */
    private boolean shouldBlockLabelDelete(String method, HookParam param) {
        if (!labelEnabledCache || selfLabelWrite) return false;
        if (knownManagedLabelIds.isEmpty()) return false;
        Object db = dbRef == null ? null : dbRef.get();
        if (db == null || param.thisObject != db) return false;
        Object[] args = param.args;
        if (args == null || args.length == 0) return false;
        List<Long> targets = null;
        if ("delete".equals(method) || "deleteWithOnConflict".equals(method)) {
            if (!(args[0] instanceof String)
                    || !"ContactLabel".equalsIgnoreCase(((String) args[0]).trim())) {
                return false;
            }
            String where = args.length > 1 && args[1] instanceof String
                    ? (String) args[1] : null;
            if (where == null || where.trim().isEmpty()) return false; // 整表删放行
            if (!where.toLowerCase(Locale.US).contains("labelid")) return false;
            targets = extractLabelIds(where);
            if (args.length > 2 && args[2] instanceof String[]) {
                for (String a : (String[]) args[2]) {
                    try { targets.add(Long.parseLong(a.trim())); }
                    catch (Throwable ignored) { return false; } // 解析不全放行
                }
            }
        } else if ("execSQL".equals(method)) {
            if (!(args[0] instanceof String)) return false;
            String sql = ((String) args[0]).trim();
            String low = sql.toLowerCase(Locale.US);
            if (!low.startsWith("delete") || !low.contains("contactlabel")) return false;
            // 只认 DELETE FROM ContactLabel (排除 ContactLabelCache 等)
            if (!low.matches("(?s)delete\\s+from\\s+\\[?contactlabel\\]?\\b.*")) return false;
            if (!low.contains("where") || !low.contains("labelid")) return false;
            targets = extractLabelIds(sql);
            if (args.length > 1 && args[1] instanceof Object[]) {
                for (Object a : (Object[]) args[1]) {
                    if (a instanceof Number) targets.add(((Number) a).longValue());
                    else if (a instanceof String) {
                        try { targets.add(Long.parseLong(((String) a).trim())); }
                        catch (Throwable ignored) { return false; }
                    } else return false;
                }
            }
        } else {
            return false;
        }
        if (targets == null || targets.isEmpty()) return false;
        for (Long id : targets) {
            if (!knownManagedLabelIds.contains(id)) return false; // 含原有标签, 放行
        }
        // 全部是月份标签: 拦下, 日志节流 (每分钟汇总一行)
        blockedSinceLog += targets.size();
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastBlockedLogAt >= 60_000L) {
            lastBlockedLogAt = nowMs;
            log("label-watchdog blocked sync delete of managed labels: n="
                    + blockedSinceLog + " (watchdog keeps them; "
                    + "use module 删除月份标签 button to remove)");
            blockedSinceLog = 0;
        }
        return true;
    }

    /** 从 where/SQL 里提取 labelID 后的数字 (含 IN 列表), 提取不到返回空 */
    private List<Long> extractLabelIds(String sql) {
        List<Long> out = new ArrayList<Long>();
        String low = sql.toLowerCase(Locale.US);
        int i = low.indexOf("labelid");
        if (i < 0) return out;
        String tail = sql.substring(i + "labelid".length());
        // 只取 labelID 条件段 (到 AND/OR 之前) 里的数字, 避免误抓其他列的值
        String tailLow = tail.toLowerCase(Locale.US);
        int cut = tail.length();
        int andIdx = tailLow.indexOf(" and ");
        if (andIdx >= 0) cut = Math.min(cut, andIdx);
        int orIdx = tailLow.indexOf(" or ");
        if (orIdx >= 0) cut = Math.min(cut, orIdx);
        Matcher m = Pattern.compile("\\d+").matcher(tail.substring(0, cut));
        while (m.find()) {
            try { out.add(Long.parseLong(m.group())); } catch (Throwable ignored) {}
        }
        return out;
    }

    // ---------- 反射调用 WCDB ----------

    private Object invoke(Object target, String method, Object... args) throws Exception {
        Method m = findMethod(target.getClass(), method, args);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    private Method findMethod(Class<?> clazz, String name, Object[] args) throws Exception {
        Class<?> c = clazz;
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != args.length) continue;
                boolean ok = true;
                for (int i = 0; i < pt.length; i++) {
                    if (args[i] == null) continue;
                    if (!wrap(pt[i]).isAssignableFrom(args[i].getClass())) { ok = false; break; }
                }
                if (ok) return m;
            }
            c = c.getSuperclass();
        }
        throw new NoSuchMethodException(clazz.getName() + "." + name);
    }

    private Class<?> wrap(Class<?> c) {
        if (!c.isPrimitive()) return c;
        if (c == int.class) return Integer.class;
        if (c == long.class) return Long.class;
        if (c == boolean.class) return Boolean.class;
        if (c == double.class) return Double.class;
        if (c == float.class) return Float.class;
        if (c == short.class) return Short.class;
        if (c == byte.class) return Byte.class;
        if (c == char.class) return Character.class;
        return c;
    }

    private Cursor rawQuery(Object db, String sql, String[] args) throws Exception {
        Object r = invoke(db, "rawQuery", sql, (Object) args);
        return (Cursor) r;
    }

    private void execSQL(Object db, String sql, Object[] args) throws Exception {
        invoke(db, "execSQL", sql, (Object) args);
    }

    private final Map<String, Boolean> tableExistsCache = new LinkedHashMap<String, Boolean>();
    private final Map<String, Set<String>> tableColsCache = new LinkedHashMap<String, Set<String>>();

    private boolean tableExists(Object db, String table) {
        Boolean cached = tableExistsCache.get(table);
        if (cached != null) return cached;
        Cursor c = null;
        try {
            c = rawQuery(db,
                    "SELECT name FROM sqlite_master WHERE type='table' AND name=?",
                    new String[]{table});
            boolean r = c != null && c.moveToFirst();
            tableExistsCache.put(table, r);
            return r;
        } catch (Throwable t) {
            return false;
        } finally { closeQuiet(c); }
    }

    private Set<String> tableColumns(Object db, String table) {
        Set<String> cachedCols = tableColsCache.get(table);
        if (cachedCols != null) return cachedCols;
        Set<String> cols = new HashSet<String>();
        Cursor c = null;
        try {
            c = rawQuery(db, "PRAGMA table_info(" + table + ")", null);
            while (c != null && c.moveToNext()) {
                // PRAGMA table_info: cid,name,type,notnull,dflt,pk
                String name = c.getString(1);
                if (name != null) cols.add(name);
            }
        } catch (Throwable t) {
            log("tableColumns err " + table + ": " + t);
        } finally { closeQuiet(c); }
        if (!cols.isEmpty()) tableColsCache.put(table, cols);
        return cols;
    }

    // ---------- 工具 ----------

    /** 末尾是否为本模块格式的日期后缀 (YYYY-MM-DD 或 YYYY-MM, 且年月日合理) */
    private boolean hasDateSuffix(String s) {
        if (s == null) return false;
        Matcher m = DATE_SUFFIX.matcher(s.trim());
        if (!m.matches() || m.group(1).trim().isEmpty()) return false;
        int y = parseInt(m.group(2), 0);
        int mo = parseInt(m.group(3), 0);
        int d = m.group(4) == null ? 1 : parseInt(m.group(4), 0);
        return y >= 2011 && y <= 2027 && mo >= 1 && mo <= 12 && d >= 1 && d <= 31;
    }

    private String stripDateSuffix(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (hasDateSuffix(t)) {
            Matcher m = DATE_SUFFIX.matcher(t);
            if (m.matches()) return m.group(1).trim();
        }
        return t;
    }

    private String firstNonEmpty(String... vals) {
        for (String v : vals) if (v != null && !v.trim().isEmpty()) return v;
        return "";
    }

    private int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return def; }
    }

    private String str(Cursor c, int i) {
        try { return c.isNull(i) ? "" : c.getString(i); }
        catch (Throwable t) { return ""; }
    }

    private void closeQuiet(Cursor c) {
        try { if (c != null) c.close(); } catch (Throwable ignored) {}
    }

    private String jsonEsc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    /** 从本模块写出的单行 JSON 对象里取字符串字段 (处理简单转义) */
    private String jsonField(String obj, String field) {
        String key = "\"" + field + "\":\"";
        int i = obj.indexOf(key);
        if (i < 0) return null;
        StringBuilder sb = new StringBuilder();
        for (int j = i + key.length(); j < obj.length(); j++) {
            char ch = obj.charAt(j);
            if (ch == '\\' && j + 1 < obj.length()) {
                char n = obj.charAt(++j);
                if (n == 'n') sb.append('\n');
                else if (n == 'r') sb.append('\r');
                else if (n == 't') sb.append('\t');
                else sb.append(n);
            } else if (ch == '"') {
                return sb.toString();
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private String readText(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), "UTF-8"));
        try {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
        } finally { br.close(); }
        return sb.toString();
    }

    private void writeText(File f, String text) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream fos = new FileOutputStream(f);
        try { fos.write(text.getBytes("UTF-8")); } finally { fos.close(); }
    }

    private void log(String msg) {
        String line = TAG + ": " + msg;
        try { android.util.Log.i(TAG, line); } catch (Throwable ignored) {}
        String ts;
        try {
            ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date());
        } catch (Throwable t) { ts = ""; }
        Set<File> dirs = new HashSet<File>(earlyLogDirs);
        if (filesDir != null) dirs.add(filesDir);
        if (earlyFilesDir != null) dirs.add(earlyFilesDir);
        for (File dir : dirs) {
            try {
                if (!dir.exists()) dir.mkdirs();
                File lf = new File(dir, "wxremark.log");
                boolean append = !(lf.exists() && lf.length() > 512 * 1024);
                FileOutputStream fos = new FileOutputStream(lf, append);
                try { fos.write((ts + " " + line + "\n").getBytes("UTF-8")); }
                finally { fos.close(); }
            } catch (Throwable t) {
                try { android.util.Log.w(TAG, "log write fail " + dir + ": " + t); }
                catch (Throwable ignored) {}
            }
        }
    }
}
