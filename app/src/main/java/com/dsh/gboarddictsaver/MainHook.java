package com.dsh.gboarddictsaver;

import android.app.AndroidAppHelper;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.lang.reflect.Field;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Gboard 词库保存。
 *
 * 反编译可知 Delight5Facilitator 里有一个名为 FlushUserHistory 的 Runnable，
 * run() 会调用 Decoder.flushPersonalizedDataToDisk()，把内存里的用户词写盘。
 * 任务名存在父类 nqf 的 String 字段里，所以沿继承链找。
 *
 * v1.5：
 *  - flush 成功后自动备份 user_dict_3_3 到 media 目录（与 Gboard 同 uid，不需要 root）
 *  - 日志封顶 100KB，冷却/备份参数从 gds.conf 读取
 *  - 去掉死循环定时器，改成"键盘收起后延迟 30 秒"+"熄屏兜底"
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "GDictSaver";
    private static final String GBOARD = "com.google.android.inputmethod.latin";
    private static final String FACILITATOR =
            "com.google.android.apps.inputmethod.libs.delight5.Delight5Facilitator";
    private static final String FLUSH_TASK_NAME = "FlushUserHistory";

    private static final String MEDIA_SUB = "";
    private static final String LOG_NAME = "gds.log";
    private static final String CONF_NAME = "gds.conf";
    private static final long LOG_MAX_BYTES = 100 * 1024;
    private static final long DELAY_MS = 2_000L;

    private static volatile Object sFacilitator;
    private static volatile Runnable sFlushTask;
    private static volatile long sLastFlush;
    private static volatile long sColdStartMs;

    private static volatile long sCooldownMs = 10_000L;
    private static volatile boolean sBackupEnabled = true;
    private static volatile int sBackupKeep = 20;
    private static volatile long sConfCheckedAt;

    private static Handler sHandler;
    private static Runnable sScheduled;
    private static boolean sReceiverRegistered;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!GBOARD.equals(lpparam.packageName)) {
            return;
        }
        sColdStartMs = SystemClock.elapsedRealtime();
        sAppLoader = lpparam.classLoader;
        log("loaded in " + lpparam.processName);

        Class<?> facilitator = XposedHelpers.findClassIfExists(FACILITATOR, lpparam.classLoader);
        if (facilitator == null) {
            log("Delight5Facilitator not found");
            return;
        }

        try {
            XposedBridge.hookAllConstructors(facilitator, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sFacilitator = param.thisObject;
                    sFlushTask = findFlushTask(param.thisObject);
                    log("facilitator ready, flush task " + (sFlushTask != null ? "found" : "missing"));
                }
            });
        } catch (Throwable t) {
            log("hook constructor failed: " + t);
        }

        hookIme("onFinishInput");
        hookIme("onFinishInputView");
        hookIme("hideWindow");
        hookIme("onWindowHidden");
        hookIme("onUpdateSelection");

        registerScreenOff();
        final ClassLoader cl = lpparam.classLoader;
        try {
            Class<?> ifaceCls = Class.forName(
                    "com.google.android.apps.inputmethod.libs.hmm.HmmEngineInterfaceImpl", false, cl);
            XposedBridge.hookAllConstructors(ifaceCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!sIfaces.contains(param.thisObject)) {
                        sIfaces.add(param.thisObject);
                        log("iface created: " + param.thisObject.getClass().getName()
                                + " total=" + sIfaces.size());
                    }
                }
            });
            log("hooked HmmEngineInterfaceImpl");
        } catch (Throwable t) {
            log("hook iface failed: " + t);
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                setupEngine(cl);
            }
        }, "GDictSaver-Engine").start();
    }

    private void hookIme(String method) {
        try {
            XposedBridge.hookAllMethods(InputMethodService.class, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    // 键盘收起后延迟一会儿再写盘，避免连续切换键盘时的抖动
                    scheduleFlush(method);
                }
            });
            log("hooked " + method);
        } catch (Throwable t) {
            log("hook " + method + " failed: " + t);
        }
    }

    private static void scheduleFlush(String reason) {
        if (sHandler == null) {
            sHandler = new Handler(Looper.getMainLooper());
        }
        if (sScheduled != null) {
            sHandler.removeCallbacks(sScheduled);
        }
        sScheduled = new Runnable() {
            @Override
            public void run() {
                trigger("delayed-" + reason);
            }
        };
        sHandler.postDelayed(sScheduled, DELAY_MS);
    }

    private static void registerScreenOff() {
        if (sReceiverRegistered) {
            return;
        }
        try {
            Context ctx = AndroidAppHelper.currentApplication();
            if (ctx == null) {
                return;
            }
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    trigger("screen-off");
                }
            };
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            try {
                ctx.registerReceiver(receiver, filter, 4 /* RECEIVER_NOT_EXPORTED */);
            } catch (Throwable t) {
                ctx.registerReceiver(receiver, filter);
            }
            sReceiverRegistered = true;
            log("screen-off receiver registered");
        } catch (Throwable t) {
            log("register receiver failed: " + t);
        }
    }

    private static void trigger(String reason) {
        Runnable task = sFlushTask;
        if (task == null) {
            Object facilitator = sFacilitator;
            if (facilitator != null) {
                task = findFlushTask(facilitator);
                sFlushTask = task;
            }
        }
        if (task == null) {
            log("trigger " + reason + ": no task");
            return;
        }
        loadConfIfNeeded();
        final long now = SystemClock.elapsedRealtime();
        synchronized (MainHook.class) {
            if (now - sLastFlush < sCooldownMs) {
                return;
            }
            sLastFlush = now;
        }
        final Runnable target = task;
        log("trigger " + reason + ": flushing");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    target.run();
                    log("flushed (" + reason + ")");
                    forceEngineSave();
                    syncUserDict();
                    if (sBackupEnabled) {
                        backup();
                    }
                } catch (Throwable t) {
                    log("flush failed: " + t);
                }
            }
        }, "GDictSaver-Flush").start();
    }


    /**
     * Gboard 的 HMM 引擎把工作副本写在 files/tmp_hmm_user_history/<name>，
     * 只有在引擎初始化/重置时才由 hlx.b(...) 复制到 files/<name>。
     * 这里直接做同样的复制：tmp 比 files 新才覆盖。
     */
    private static volatile String sLastListing;

    /** 记录 Gboard 私有目录里文件的变化，用来找出真正的词库落盘位置。 */
    private static void logFileChanges(Context ctx) {
        try {
            StringBuilder sb = new StringBuilder();
            File[] dirs = new File[]{
                    ctx.getFilesDir(),
                    new File(ctx.getApplicationInfo().dataDir, "databases"),
                    new File(ctx.getFilesDir(), "tmp_hmm_user_history")
            };
            for (File dir : dirs) {
                sb.append('[').append(dir.getName()).append(']');
                File[] files = dir.listFiles();
                if (files != null) {
                    Arrays.sort(files, new Comparator<File>() {
                        @Override
                        public int compare(File a, File b) {
                            return a.getName().compareTo(b.getName());
                        }
                    });
                    for (File f : files) {
                        sb.append(' ').append(f.getName()).append(':').append(f.length())
                                .append('/').append(f.lastModified());
                    }
                }
                sb.append(' ');
            }
            String listing = sb.toString();
            if (!listing.equals(sLastListing)) {
                sLastListing = listing;
                log("files: " + listing);
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static void syncUserDict() {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            Context ctx = AndroidAppHelper.currentApplication();
            if (ctx == null) {
                return;
            }
            logFileChanges(ctx);
            File tmpDir = new File(ctx.getFilesDir(), "tmp_hmm_user_history");
            File tmp = new File(tmpDir, "user_dict_3_3");
            File dst = new File(ctx.getFilesDir(), "user_dict_3_3");
            log("sync: tmp=" + (tmp.exists() ? tmp.length() + "B/" + tmp.lastModified() : "none")
                    + " dst=" + (dst.exists() ? dst.length() + "B/" + dst.lastModified() : "none"));
            if (!tmp.exists() || tmp.length() == 0) {
                return;
            }
            if (dst.exists() && dst.lastModified() >= tmp.lastModified() && dst.length() == tmp.length()) {
                return;
            }
            in = new FileInputStream(tmp);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            log("sync ok: " + dst.length() + "B");
        } catch (Throwable t) {
            log("sync failed: " + t);
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }


    // ---------------- v2.0 引擎直连 ----------------

    private static volatile ClassLoader sAppLoader;
    private static volatile Class<?> sEngineBase;
    private static final java.util.List<Object> sIfaces = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.List<Object> sEngines = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static volatile Object sEngine;
    private static volatile java.lang.reflect.Method sSaveMethod;
    private static volatile java.lang.reflect.Method sCopier;

    /** 遍历 App 的 dex，拿到全部类名（不加载）。 */
    private static java.util.List<String> allClassNames(ClassLoader cl) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        try {
            Object pathList = XposedHelpers.getObjectField(cl, "pathList");
            Object[] elements = (Object[]) XposedHelpers.getObjectField(pathList, "dexElements");
            for (Object el : elements) {
                Object dexFile = null;
                try {
                    dexFile = XposedHelpers.getObjectField(el, "dexFile");
                } catch (Throwable ignored) {
                }
                if (dexFile == null) {
                    continue;
                }
                try {
                    java.lang.reflect.Method entries = dexFile.getClass().getDeclaredMethod("entries");
                    entries.setAccessible(true);
                    java.util.Enumeration<?> e = (java.util.Enumeration<?>) entries.invoke(dexFile);
                    while (e.hasMoreElements()) {
                        out.add((String) e.nextElement());
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            log("dex scan failed: " + t);
        }
        return out;
    }

    /** 找「至少两个抽象方法返回 String[]，且至少一个抽象 void 方法」的抽象类 → HMM 引擎基类。 */
    private static Class<?> findEngineBase(ClassLoader cl) {
        java.util.List<Class<?>> hits = new java.util.ArrayList<>();
        for (String name : allClassNames(cl)) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                if (!java.lang.reflect.Modifier.isAbstract(c.getModifiers())) {
                    continue;
                }
                int arr = 0, voids = 0;
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (!java.lang.reflect.Modifier.isAbstract(m.getModifiers())) {
                        continue;
                    }
                    if (m.getReturnType() == String[].class) {
                        arr++;
                    } else if (m.getReturnType() == void.class) {
                        voids++;
                    }
                }
                if (arr >= 2 && voids >= 1) {
                    hits.add(c);
                }
            } catch (Throwable ignored) {
            }
        }
        log("engine candidates: " + hits.size());
        for (Class<?> c : hits) {
            log("  " + c.getName());
        }
        for (Class<?> c : hits) {
            if (c.getName().startsWith("com.google.android")) {
                return c;
            }
        }
        return hits.isEmpty() ? null : hits.get(0);
    }

    /** 找静态 void (Context, 引擎基类) 的复制器。 */
    private static java.lang.reflect.Method findCopier(ClassLoader cl, Class<?> engineBase) {
        for (String name : allClassNames(cl)) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                        continue;
                    }
                    if (m.getReturnType() != void.class) {
                        continue;
                    }
                    Class<?>[] ps = m.getParameterTypes();
                    if (ps.length == 2 && ps[0] == Context.class && ps[1] == engineBase) {
                        log("copier: " + c.getName() + "." + m.getName());
                        return m;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void setupEngine(ClassLoader cl) {
        try {
            Class<?> base = null;
            try {
                base = Class.forName("defpackage.hkn", false, cl);
            } catch (Throwable ignored) {
            }
            if (base == null) {
                base = findEngineBase(cl);
            }
            if (base == null) {
                log("engine base not found");
                return;
            }
            sEngineBase = base;
            log("engine base: " + base.getName());
            // 追踪：切换输入法时到底调了哪些方法
            for (String n : new String[]{"A", "r", "gg", "q", "g", "z", "F", "c", "t", "u", "w"}) {
                try {
                    Class<?> cc = base;
                    java.lang.reflect.Method mm = null;
                    while (cc != null && mm == null) {
                        try {
                            mm = cc.getDeclaredMethod(n);
                        } catch (Throwable ignored) {
                            cc = cc.getSuperclass();
                        }
                    }
                    if (mm == null) {
                        continue;
                    }
                    final String nm = n;
                    XposedBridge.hookAllMethods(base, n, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            log("call " + nm + " on " + param.thisObject.getClass().getName());
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            log("trace hooks installed");
            final Class<?> baseRef = base;

            // 抓实例：hook 所有子类的构造函数
            for (String name : allClassNames(cl)) {
                try {
                    Class<?> c = Class.forName(name, false, cl);
                    if (c.getSuperclass() != baseRef || c.isInterface()) {
                        continue;
                    }
                    XposedBridge.hookAllConstructors(c, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            sEngine = param.thisObject;
                            if (!sEngines.contains(param.thisObject)) {
                                sEngines.add(param.thisObject);
                            }
                            log("engine instance: " + sEngine.getClass().getName());
                        }
                    });
                } catch (Throwable ignored) {
                }
            }

            // 复制器
            java.lang.reflect.Method copier = null;
            try {
                Class<?> hlx = Class.forName("defpackage.hlx", false, cl);
                for (java.lang.reflect.Method m : hlx.getDeclaredMethods()) {
                    Class<?>[] ps = m.getParameterTypes();
                    if (java.lang.reflect.Modifier.isStatic(m.getModifiers())
                            && m.getReturnType() == void.class
                            && ps.length == 2 && ps[0] == Context.class && ps[1] == baseRef) {
                        copier = m;
                        log("copier: " + m.getName());
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (copier == null) {
                copier = findCopier(cl, baseRef);
            }
            sCopier = copier;

            // 保存方法：优先 r()，再 g()/close()
            for (String n : new String[]{"r", "g", "close", "q"}) {
                try {
                    java.lang.reflect.Method m = baseRef.getDeclaredMethod(n);
                    if (m.getReturnType() == void.class) {
                        m.setAccessible(true);
                        sSaveMethod = m;
                        log("save method: " + n);
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            log("setupEngine failed: " + t);
        }
    }

    private static void collect(Object root, Class<?> type, java.util.Collection<Object> out, int depth) {
        if (root == null || depth > 3) {
            return;
        }
        for (java.lang.reflect.Field f : root.getClass().getDeclaredFields()) {
            try {
                if (f.getType().isPrimitive() || f.getType() == String.class) {
                    continue;
                }
                f.setAccessible(true);
                Object v = f.get(root);
                if (v == null) {
                    continue;
                }
                if (type.isInstance(v)) {
                    out.add(v);
                    continue;
                }
                if (depth < 3 && v.getClass().getName().startsWith("defpackage")) {
                    collect(v, type, out, depth + 1);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** 找到引擎持有的 HmmEngineInterfaceImpl，调 close() 让 native 把词刷到 tmp。 */
    private static void closeEngineInterfaces(Context ctx) {
        try {
            ClassLoader cl = sAppLoader;
            Class<?> iface = cl != null
                    ? Class.forName("com.google.android.apps.inputmethod.libs.hmm.HmmEngineInterfaceImpl", false, cl)
                    : null;
            if (iface == null) {
                log("HmmEngineInterfaceImpl not loadable");
                return;
            }
            java.util.List<Object> found = new java.util.ArrayList<>(sIfaces);
            for (Object engine : sEngines) {
                for (java.lang.reflect.Field f : engine.getClass().getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(engine);
                        if (v != null && iface.isInstance(v)) {
                            found.add(v);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            for (Object engine2 : sEngines) {
                java.util.Collection<Object> deep = new java.util.ArrayList<>();
                collect(engine2, iface, deep, 0);
                for (Object o : deep) {
                    if (!found.contains(o)) {
                        found.add(o);
                    }
                }
            }
            // 引擎本身也可能是接口实现的持有者，再扫一层
            java.util.List<Object> extra = new java.util.ArrayList<>();
            for (Object o : found) {
                for (java.lang.reflect.Field f : o.getClass().getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(o);
                        if (v != null && iface.isInstance(v)) {
                            extra.add(v);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            found.addAll(extra);
            log("engine interfaces found: " + found.size());
            if (!found.isEmpty()) {
                try {
                    Object last = found.get(found.size() - 1);
                    iface.getMethod("close").invoke(last);
                    log("closed latest iface");
                } catch (Throwable t) {
                    log("close latest failed: " + t);
                }
            }
            for (Object o : found) {
                try {
                    java.lang.reflect.Method close = iface.getMethod("close");
                    close.invoke(o);
                    log("engine interface closed: " + o.getClass().getName());
                } catch (Throwable t) {
                    log("close failed: " + t);
                }
            }
            for (Object engine3 : sEngines) {
                try {
                    java.lang.reflect.Method z = engine3.getClass().getMethod("z");
                    z.invoke(engine3);
                    log("called z on " + engine3.getClass().getName());
                } catch (Throwable ignored) {
                }
            }
            File tmpDir = new File(ctx.getFilesDir(), "tmp_hmm_user_history");
            File tmp = new File(tmpDir, "user_dict_3_3");
            log("tmp after close: " + (tmp.exists() ? tmp.length() + "B" : "none"));
        } catch (Throwable t) {
            log("closeEngineInterfaces failed: " + t);
        }
    }

    /** 主动让引擎把内存词写盘：逐个尝试候选无参方法，文件一变就停。 */
    private static void forceEngineSave() {
        Object engine = sEngine;
        if (engine == null) {
            return;
        }
        Context ctx = AndroidAppHelper.currentApplication();
        if (ctx == null) {
            return;
        }
        File dst = new File(ctx.getFilesDir(), "user_dict_3_3");
        long before = dst.exists() ? dst.length() : -1;
        long beforeMtime = dst.exists() ? dst.lastModified() : 0;

        if (sEngines.isEmpty()) {
            log("no engine captured");
            return;
        }
        closeEngineInterfaces(ctx);
        java.util.List<Object> targets = new java.util.ArrayList<>(sEngines);
        if (targets.isEmpty() && engine != null) {
            targets.add(engine);
        }
        String[] candidates = {"A", "r", "g", "close", "q", "F", "c"};
        outer:
        for (Object target : targets) {
            for (String name : candidates) {
                try {
                    java.lang.reflect.Method m = target.getClass().getMethod(name);
                    if (m.getReturnType() != void.class || m.getParameterCount() != 0) {
                        continue;
                    }
                    m.setAccessible(true);
                    m.invoke(target);
                    long now = dst.exists() ? dst.lastModified() : 0;
                    long len = dst.exists() ? dst.length() : -1;
                    log("try " + target.getClass().getName() + "." + name + " -> " + len
                            + "B/" + now);
                    if (now != beforeMtime || len != before) {
                        log("engine save OK via " + name);
                        break outer;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            java.lang.reflect.Method c = sCopier;
            if (c != null) {
                c.invoke(null, ctx, engine);
                log("copier invoked");
            }
        } catch (Throwable t) {
            log("copier failed: " + t);
        }
        long after = dst.exists() ? dst.length() : -1;
        log("engine save result: " + before + " -> " + after);
    }
    // ---------------- 备份 ----------------

    private static void backup() {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            Context ctx = AndroidAppHelper.currentApplication();
            if (ctx == null) {
                return;
            }
            File src = new File(ctx.getFilesDir(), "user_dict_3_3");
            if (!src.exists() || src.length() == 0) {
                log("backup skipped, no user_dict_3_3");
                return;
            }
            File media = ctx.getExternalMediaDirs() != null && ctx.getExternalMediaDirs().length > 0
                    ? ctx.getExternalMediaDirs()[0] : null;
            if (media == null) {
                log("backup skipped, no media dir");
                return;
            }
            File dir = new File(media, "backup");
            if (!dir.exists() && !dir.mkdirs()) {
                log("backup skipped, mkdir failed");
                return;
            }
            String ts = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
            File dst = new File(dir, "user_dict_3_3-" + ts + ".bin");
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            log("backup ok: " + dst.getName() + " (" + dst.length() + "B) src="
                    + src.length() + "B mtime=" + src.lastModified());
            rotate(dir);
        } catch (Throwable t) {
            log("backup failed: " + t);
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    private static void rotate(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length <= sBackupKeep) {
                return;
            }
            Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return Long.compare(b.lastModified(), a.lastModified());
                }
            });
            for (int i = sBackupKeep; i < files.length; i++) {
                if (files[i].delete()) {
                    log("backup rotated: " + files[i].getName());
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try { c.close(); } catch (Throwable ignored) {}
        }
    }

    // ---------------- 配置 ----------------

    private static void loadConfIfNeeded() {
        long now = SystemClock.elapsedRealtime();
        if (now - sConfCheckedAt < 60_000L) {
            return;
        }
        sConfCheckedAt = now;
        FileInputStream in = null;
        try {
            Context ctx = AndroidAppHelper.currentApplication();
            if (ctx == null) {
                return;
            }
            File media = ctx.getExternalMediaDirs()[0];
            File conf = new File(media, CONF_NAME);
            if (!conf.exists()) {
                return;
            }
            StringBuilder sb = new StringBuilder();
            in = new FileInputStream(conf);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && sb.length() < 8192) {
                sb.append(new String(buf, 0, n, "UTF-8"));
            }
            for (String line : sb.toString().split("\\r?\\n")) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#") || !s.contains("=")) {
                    continue;
                }
                String k = s.substring(0, s.indexOf('=')).trim();
                String v = s.substring(s.indexOf('=') + 1).trim();
                if ("cooldown_seconds".equals(k)) {
                    sCooldownMs = Math.max(5, parseInt(v, 20)) * 1000L;
                } else if ("backup".equals(k)) {
                    sBackupEnabled = !"false".equalsIgnoreCase(v) && !"0".equals(v);
                } else if ("backup_keep".equals(k)) {
                    sBackupKeep = Math.max(1, parseInt(v, 20));
                }
            }
            log("conf loaded: cooldown=" + (sCooldownMs / 1000) + "s backup=" + sBackupEnabled
                    + " keep=" + sBackupKeep);
        } catch (Throwable ignored) {
            // ignore
        } finally {
            closeQuietly(in);
        }
    }

    private static int parseInt(String v, int def) {
        try {
            return Integer.parseInt(v);
        } catch (Throwable t) {
            return def;
        }
    }

    // ---------------- 任务查找 ----------------

    private static Runnable findFlushTask(Object facilitator) {
        StringBuilder diag = new StringBuilder();
        for (Field f : facilitator.getClass().getDeclaredFields()) {
            try {
                if ((f.getModifiers() & java.lang.reflect.Modifier.STATIC) != 0) {
                    continue;
                }
                f.setAccessible(true);
                Object value = f.get(facilitator);
                if (!(value instanceof Runnable)) {
                    continue;
                }
                String name = taskName(value);
                diag.append(f.getName()).append('[').append(name).append("] ");
                if (FLUSH_TASK_NAME.equals(name)) {
                    return (Runnable) value;
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        log("no flush task, candidates: " + diag);
        return null;
    }

    private static String taskName(Object task) {
        for (Class<?> c = task.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    if (f.getType() != String.class) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object v = f.get(task);
                    if (v instanceof String && !((String) v).isEmpty()) {
                        return (String) v;
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
        return "?";
    }

    // ---------------- 日志 ----------------

    private static File mediaDir() {
        try {
            Context ctx = AndroidAppHelper.currentApplication();
            if (ctx != null) {
                File[] dirs = ctx.getExternalMediaDirs();
                if (dirs != null && dirs.length > 0) {
                    return dirs[0];
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    private static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
        fileLog(msg);
    }

    private static void fileLog(String msg) {
        FileWriter w = null;
        try {
            File dir = mediaDir();
            if (dir == null) {
                return;
            }
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File f = new File(dir, LOG_NAME);
            if (f.exists() && f.length() > LOG_MAX_BYTES) {
                // 超过 100KB 就清空重来，避免日志无限增长
                if (f.delete()) {
                    XposedBridge.log(TAG + ": log rotated");
                }
            }
            w = new FileWriter(f, true);
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
            w.write(ts + " " + msg + "\n");
        } catch (Throwable ignored) {
            // ignore
        } finally {
            closeQuietly(w);
        }
    }
}
