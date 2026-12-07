package com.dsh.gboarddictsaver;

import android.inputmethodservice.InputMethodService;
import android.os.Environment;
import android.os.SystemClock;

import java.lang.reflect.Field;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 在 Gboard 进程里，键盘收起 / 定时触发内部 UserHistory 落盘。
 *
 * 反编译可知：
 *   Delight5Facilitator.v = new <Runnable>("FlushUserHistory")
 *   run() -> gba.E() -> Decoder.flushPersonalizedDataToDisk()
 * 任务名保存在父类 nqf 的 String 字段里，所以要沿继承链找。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "GDictSaver";
    private static final String GBOARD = "com.google.android.inputmethod.latin";
    private static final String FACILITATOR =
            "com.google.android.apps.inputmethod.libs.delight5.Delight5Facilitator";
    private static final String FLUSH_TASK_NAME = "FlushUserHistory";

    private static final long COOLDOWN_MS = 5 * 60 * 1000L;
    private static final long PERIODIC_MS = 5 * 60 * 1000L;

    private static volatile Object sFacilitator;
    private static volatile Runnable sFlushTask;
    private static volatile long sLastFlush;
    private static volatile boolean sPeriodicStarted;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!GBOARD.equals(lpparam.packageName)) {
            return;
        }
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

        hookIme("onStartInput");
        hookIme("onStartInputView");
        hookIme("onFinishInput");
        hookIme("onFinishInputView");
        hookIme("hideWindow");
        hookIme("onWindowHidden");

        startPeriodic();
    }

    private void hookIme(String method) {
        try {
            XposedBridge.hookAllMethods(InputMethodService.class, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    trigger(method);
                }
            });
            log("hooked " + method);
        } catch (Throwable t) {
            log("hook " + method + " failed: " + t);
        }
    }

    private static void startPeriodic() {
        if (sPeriodicStarted) {
            return;
        }
        sPeriodicStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(PERIODIC_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    trigger("periodic");
                }
            }
        }, "GDictSaver-Periodic");
        t.setDaemon(true);
        t.start();
        log("periodic flush every " + (PERIODIC_MS / 60000) + " min");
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
        final long now = SystemClock.elapsedRealtime();
        synchronized (MainHook.class) {
            if (now - sLastFlush < COOLDOWN_MS) {
                return;
            }
            sLastFlush = now;
        }
        final Runnable target = task;
        log("trigger " + reason + ": flushing");
        try {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        target.run();
                        log("flushed (" + reason + ")");
                    } catch (Throwable t) {
                        log("flush failed: " + t);
                    }
                }
            }, "GDictSaver-Flush").start();
        } catch (Throwable t) {
            log("spawn thread failed: " + t);
        }
    }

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
                diag.append(f.getName()).append('=').append(value.getClass().getName())
                        .append('[').append(name).append("] ");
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

    private static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
        fileLog(msg);
    }

    private static void fileLog(String msg) {
        java.io.FileWriter w = null;
        try {
            java.io.File dir = new java.io.File(Environment.getExternalStorageDirectory(),
                    "Android/media/com.google.android.inputmethod.latin");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            w = new java.io.FileWriter(new java.io.File(dir, "gds.log"), true);
            String ts = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            w.write(ts + " " + msg + "\n");
        } catch (Throwable ignored) {
            // ignore
        } finally {
            if (w != null) {
                try { w.close(); } catch (Throwable ignored) {}
            }
        }
    }
}
