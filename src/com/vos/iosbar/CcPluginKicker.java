package com.vos.iosbar;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import io.github.libxposed.api.XposedModule;

/**
 * v4.48：SystemUI 主进程加载新模块后，自动结束“比模块 APK 更新时间更早启动”的旧
 * {@code com.vivo.systemuiplugin} 进程，让插件下次（或立即）重启加载新代码。
 *
 * <p>判定（只杀早于模块 APK 更新时间的插件）：</p>
 * <pre>
 * bootWall      = currentTimeMillis - elapsedRealtime
 * pluginStart   = bootWall + starttimeTicks * 1000 / HZ      （/proc/pid/stat 第22字段）
 * apkUpdate     = PackageManager.getPackageInfo("com.vos.iosbar",0).lastUpdateTime
 * stale         = apkUpdate > pluginStart + 1500ms
 * </pre>
 * 正常开机时插件启动晚于 APK 更新时间 → 不杀；只有模块升级后 SystemUI 已重启、插件仍是旧进程时才命中。
 * 拿不到 apkUpdate 时谨慎回退：{@code pluginStartTicks < selfStartTicks - 50}（SystemUI 比插件晚启动 >0.5s）。
 *
 * <p>只扫描 {@code /proc/[0-9]*}：cmdline（NUL→空格）含 com.vivo.systemuiplugin；cmdline 读不到/不匹配时
 * 退 comm 以 com.vivo.system 开头；排除自己 pid 与 com.vos.iosbar。kill 优先 Process.killProcess(pid)
 * （同 UID 才允许），失败 exec kill -9，再失败/400ms 后 /proc/pid 仍在则记 `cckick fail`；绝不 su、
 * 默认不调 forceStopPackage、不杀 SystemUI。开关 Conf.flag("cc_kick_plugin", true)；每进程只尝试一次，
 * 延迟 1200ms 主线程执行；异常全吞。</p>
 */
final class CcPluginKicker {
    private static final String TAG = "iOSBar";
    private static final String MODULE_PKG = "com.vos.iosbar";
    private static final String PLUGIN_PKG = "com.vivo.systemuiplugin";
    private static final long DELAY_MS = 1200L;
    private static final long VERIFY_MS = 400L;
    private static final long STALE_MARGIN_MS = 1500L;
    private static final long FALLBACK_TICKS = 50L;
    private static final long DEFAULT_HZ = 100L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile boolean attempted;
    private static volatile boolean loggedNone;
    private static volatile boolean loggedOff;

    private CcPluginKicker() {}

    /**
     * 仅 SystemUI 进程（PKG_SYSUI）调用；返回 ok / off / fail，供 CcRef 日志 append `kick=...`。
     * 只尝试一次/进程；实际扫描在 1200ms 后主线程执行。
     */
    static String install(XposedModule module) {
        if (attempted) return "ok";
        try {
            if (!Conf.flag("cc_kick_plugin", true)) {
                if (!loggedOff) {
                    loggedOff = true;
                    log("off flag cc_kick_plugin=false");
                }
                return "off";
            }
            attempted = true;
            MAIN.postDelayed(() -> {
                try {
                    runOnce();
                } catch (Throwable t) {
                    logRate("err", "run " + brief(t));
                }
            }, DELAY_MS);
            log("install=ok delay=" + DELAY_MS + " myPid=" + Process.myPid()
                    + " myUid=" + Process.myUid());
            return "ok";
        } catch (Throwable t) {
            if (!attempted) attempted = false;
            logRate("err", "install " + brief(t));
            return "fail";
        }
    }

    private static void runOnce() {
        try {
            final int myPid = Process.myPid();
            final int myUid = Process.myUid();
            final long hz = clockTicks();
            final long nowWall = System.currentTimeMillis();
            final long bootWall = nowWall - SystemClock.elapsedRealtime();
            final long selfStartTicks = readStartTicks("/proc/self/stat");
            final long apkUpdate = readApkUpdate();
            final boolean apkOk = apkUpdate > 0L;
            final String src = apkOk ? "apk" : "selfstat";

            List<ProcInfo> plugins = new ArrayList<>();
            int cmdRead = 0;
            int commRead = 0;
            try {
                File[] files = new File("/proc").listFiles();
                if (files != null) {
                    List<File> dirs = new ArrayList<>();
                    for (File f : files) {
                        if (f == null) continue;
                        String n = f.getName();
                        if (isDigits(n)) dirs.add(f);
                    }
                    Collections.sort(dirs, (a, b) -> a.getName().compareTo(b.getName()));
                    for (File f : dirs) {
                        int pid;
                        try {
                            pid = Integer.parseInt(f.getName());
                        } catch (Throwable t) {
                            continue;
                        }
                        if (pid <= 0 || pid == myPid) continue;
                        try {
                            String rawCmd = readText("/proc/" + pid + "/cmdline", 4096);
                            String cmdLine = rawCmd == null ? "" : rawCmd.replace('\0', ' ').trim();
                            if (cmdLine.length() > 0) cmdRead++;
                            boolean match = cmdLine.contains(PLUGIN_PKG);
                            String how = "cmdline";
                            String comm = "";
                            if (!match) {
                                comm = readText("/proc/" + pid + "/comm", 128);
                                if (comm != null) comm = comm.trim();
                                if (comm != null && comm.startsWith("com.vivo.system")) {
                                    match = true;
                                    how = "comm";
                                    commRead++;
                                }
                            }
                            if (!match) continue;
                            // 排除模块 App 自己的进程（保险；正常 SystemUI/插件 cmdline 不含 com.vos.iosbar）
                            if (cmdLine.contains(MODULE_PKG)) continue;
                            long st = readStartTicks("/proc/" + pid + "/stat");
                            if (st < 0) continue;
                            ProcInfo p = new ProcInfo();
                            p.pid = pid;
                            p.how = how;
                            p.cmd = trunc(cmdLine.length() > 0 ? cmdLine : ("comm=" + comm), 90);
                            p.startTicks = st;
                            p.startWall = bootWall + st * 1000L / hz;
                            p.uid = readUid(pid);
                            plugins.add(p);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable t) {
                logRate("err", "scan " + brief(t));
            }

            if (apkOk) {
                // 正常/全部：只有模块 APK 更新晚于插件启动 1.5s 以上才算旧插件。
                for (ProcInfo p : plugins) {
                    p.stale = apkUpdate > (p.startWall + STALE_MARGIN_MS);
                }
            } else if (selfStartTicks > 0) {
                // APK 更新时间拿不到：谨慎回退，仅当插件明显早于 SystemUI 启动（>50 ticks）才视为旧。
                for (ProcInfo p : plugins) {
                    p.stale = p.startTicks < (selfStartTicks - FALLBACK_TICKS);
                }
            }

            int stale = 0;
            for (ProcInfo p : plugins) if (p.stale) stale++;
            if (plugins.isEmpty() || stale == 0) {
                if (!loggedNone) {
                    loggedNone = true;
                    log("none plugins=" + plugins.size() + " stale=0 cmdRead=" + cmdRead
                            + " commRead=" + commRead + " apkUpdate=" + apkUpdate + " src=" + src
                            + " hz=" + hz + " myUid=" + myUid);
                }
                return;
            }

            for (ProcInfo p : plugins) {
                if (!p.stale) continue;
                killOne(p, apkUpdate, src, apkOk, hz, myUid, selfStartTicks);
            }
        } catch (Throwable t) {
            logRate("err", "runOnce " + brief(t));
        }
    }

    private static void killOne(ProcInfo p, long apkUpdate, String src, boolean apkOk,
                                long hz, int myUid, long selfStartTicks) {
        try {
            final int pid = p.pid;
            Throwable err = null;
            boolean signaled = false;
            try {
                Process.killProcess(pid);
                signaled = true;
            } catch (Throwable t) {
                err = t;
            }
            if (!signaled) {
                try {
                    java.lang.Process kp = Runtime.getRuntime().exec(
                            new String[]{"kill", "-9", String.valueOf(pid)});
                    int code = kp.waitFor();
                    if (code == 0) {
                        signaled = true;
                    } else if (err == null) {
                        err = new IllegalStateException("kill exit=" + code);
                    }
                } catch (Throwable t) {
                    if (err == null) err = t;
                }
            }
            if (!signaled) {
                log("fail pid=" + pid + " myUid=" + myUid + " uid=" + p.uid
                        + " e=" + brief(err) + " startTicks=" + p.startTicks + " hz=" + hz);
            }
            MAIN.postDelayed(() -> {
                try {
                    boolean alive = new File("/proc/" + pid).exists();
                    boolean killed = !alive;
                    log("stale pid=" + pid + " pluginStart=" + p.startWall + " apkUpdate=" + apkUpdate
                            + " killed=" + killed + " uid=" + p.uid + " myUid=" + myUid
                            + " startTicks=" + p.startTicks + " src=" + src
                            + (apkOk ? "" : " selfStartTicks=" + selfStartTicks)
                            + " how=" + p.how + " cmd=" + p.cmd);
                    if (!killed) {
                        log("fail pid=" + pid + " myUid=" + myUid + " uid=" + p.uid
                                + " e=stillAlive after " + VERIFY_MS + "ms");
                    }
                } catch (Throwable t) {
                    logRate("err", "verify " + brief(t));
                }
            }, VERIFY_MS);
        } catch (Throwable t) {
            logRate("err", "kill " + brief(t));
        }
    }

    // ------------------------------------------------------------------ /proc readers

    private static final class ProcInfo {
        int pid;
        String how = "cmdline";
        String cmd = "";
        long startTicks = -1L;
        long startWall;
        int uid = -1;
        boolean stale;
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static String readText(String path, int max) {
        try {
            File f = new File(path);
            if (!f.exists() || !f.canRead()) return "";
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[Math.min(max, 8192)];
                int n = in.read(buf);
                if (n <= 0) return "";
                return new String(buf, 0, n, "UTF-8");
            }
        } catch (Throwable t) {
            return "";
        }
    }

    private static long readStartTicks(String path) {
        try {
            String s = readText(path, 8192);
            if (s == null || s.isEmpty()) return -1L;
            int close = s.lastIndexOf(')');
            if (close < 0) return -1L;
            String rest = s.substring(close + 1).trim();
            String[] f = rest.split("\\s+");
            // 去掉 "(comm)" 后：0=state(第3字段) ... 19=starttime(第22字段)
            if (f.length <= 19) return -1L;
            return Long.parseLong(f[19]);
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static int readUid(int pid) {
        try {
            String s = readText("/proc/" + pid + "/status", 8192);
            if (s == null) return -1;
            for (String line : s.split("\n")) {
                if (line.startsWith("Uid:")) {
                    String[] f = line.substring(4).trim().split("\\s+");
                    if (f.length > 0) return Integer.parseInt(f[0]);
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static long clockTicks() {
        long def = DEFAULT_HZ;
        try {
            Class<?> oc = Class.forName("android.system.OsConstants");
            Object nv = oc.getField("_SC_CLK_TCK").get(null);
            if (!(nv instanceof Number)) return def;
            int name = ((Number) nv).intValue();
            Class<?> os = Class.forName("android.system.Os");
            Method m = null;
            try {
                m = os.getMethod("sysconf", int.class);
            } catch (Throwable ignored) {
                try {
                    m = os.getMethod("sysconf", long.class);
                } catch (Throwable ignored2) {
                }
            }
            if (m == null) return def;
            Object r = (m.getParameterTypes()[0] == long.class)
                    ? m.invoke(null, (long) name) : m.invoke(null, name);
            if (r instanceof Number) {
                long v = ((Number) r).longValue();
                if (v > 0 && v < 10000) return v;
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    // ------------------------------------------------------------------ module APK / context

    private static Context appContext() {
        try {
            Object at = Class.forName("android.app.ActivityThread")
                    .getMethod("currentActivityThread").invoke(null);
            if (at != null) {
                try {
                    Object app = at.getClass().getMethod("getApplication").invoke(at);
                    if (app instanceof Context) return (Context) app;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        try {
            Object app = Class.forName("android.app.AppGlobals")
                    .getMethod("getInitialApplication").invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static long readApkUpdate() {
        try {
            Context c = appContext();
            if (c == null) return 0L;
            PackageInfo pi = c.getPackageManager().getPackageInfo(MODULE_PKG, 0);
            long t = pi.lastUpdateTime;
            return t > 0L ? t : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------ logs

    private static void log(String msg) {
        try {
            Log.i(TAG, "cckick " + msg);
        } catch (Throwable ignored) {
        }
        try {
            IslandGlass.always("cckick " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logRate(String key, String msg) {
        try {
            // 一次性任务，只做简单去重，避免杀进程异常时短时间重复刷屏。
            long now = SystemClock.uptimeMillis();
            if (lastErrAt > 0 && now - lastErrAt < 8000L) return;
            lastErrAt = now;
            log("err " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static volatile long lastErrAt;

    private static String trunc(String s, int max) {
        if (s == null) return "";
        String x = s.replace('\n', ' ').replace('\r', ' ').trim();
        if (x.length() > max) x = x.substring(0, max) + "...";
        return x;
    }

    private static String brief(Throwable t) {
        if (t == null) return "null";
        String m = t.getMessage();
        if (m == null) m = "";
        if (m.length() > 80) m = m.substring(0, 80);
        return t.getClass().getSimpleName() + (m.isEmpty() ? "" : ":" + m);
    }
}
