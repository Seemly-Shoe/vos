package com.vos.iosbar;

import android.graphics.ColorFilter;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * v4.43：原生 CC 头部（VivoSuperQSHeader）的三个 VivoEffectImageView 按钮（mEdit/mSetting/mMoreMenu）
 * 玻璃圆底：GradientDrawable oval 暗玻璃 + 1dp 白边、图标 tint 白、对称 padding 保持居中；
 * 不改位置/可见性/点击监听，不替换 +/⏻ 机制；保存原背景/colorFilter/color/padding/alpha/clickable，
 * 关闭（cc_native_header_glass=false / cc_native_glass=false / enabled=false）完整恢复。
 *
 * <p>VivoEffectImageView 是 AppCompatImageView；原生 setIsCircle(true)+addViewEffectFlag(0x6e)、
 * updateIconBg$1/updateHeaderResources/onDarkChanged 等可能在 apply 后重写颜色/效果，因此 hook 这些方法
 * after 再 post 重涂（100/300/600ms attach + 60/220ms 更新 + 2s watchdog）；还有 Conf.subscribe 热切换。
 * 字段不存在时按资源 id vivo_icon_edit / vivo_icon_setting / vivo_icon_menu 兜底；完全找不到 no-op + 日志一次。</p>
 */
final class CcNativeHeaderGlass {
    private static final String TAG = "iOSBar";
    private static final String CLS_HEADER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoSuperQSHeader";

    // plugin 资源（plugin_res.txt）：vivo_icon_edit=0x770b0a4a, vivo_icon_menu=0x770b0a4c, vivo_icon_setting=0x770b0a4f
    private static final int ID_EDIT = 0x770b0a4a;
    private static final int ID_MENU = 0x770b0a4c;
    private static final int ID_SETTING = 0x770b0a4f;
    private static final String ID_NAME_EDIT = "vivo_icon_edit";
    private static final String ID_NAME_MENU = "vivo_icon_menu";
    private static final String ID_NAME_SETTING = "vivo_icon_setting";

    private static final long WATCHDOG_MS = 2000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<View, Orig> ORIG = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Set<View> APPLIED = Collections.newSetFromMap(
            Collections.synchronizedMap(new WeakHashMap<>()));
    private static final Map<View, Long> PENDING = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<String, Long> LOG_AT = new ConcurrentHashMap<>();
    private static final Map<String, Method> METHOD_CACHE = new ConcurrentHashMap<>();

    private static volatile boolean installed;
    private static volatile boolean subscribed;
    private static volatile boolean lastEnabled;
    private static volatile int lastStyle = -1;
    private static volatile WeakReference<View> sHeader = new WeakReference<>(null);
    private static volatile boolean watchdogScheduled;
    private static String lastApplySig = "";
    private static String lastNoopSig = "";

    private static final class Orig {
        boolean captured;
        Drawable bg;
        ColorFilter colorFilter;
        int color;
        boolean colorCaptured;
        int padL, padT, padR, padB;
        float alpha = 1f;
        boolean clickable;
    }

    private static final class BtnRef {
        View v;
        boolean byId;
    }

    private CcNativeHeaderGlass() {}

    /** 仅 plugin 进程调用；返回 ok / cached / fail。 */
    static String install(XposedModule module, ClassLoader hostCl) {
        if (installed) return "cached";
        try {
            Class<?> c = Class.forName(CLS_HEADER, false, hostCl);
            String[][] hooks = {
                    {"onAttachedToWindow", "0", "attach"},
                    {"updateIconBg$1", "0", "update"},
                    {"updateHeaderResources", "1", "update"},
                    {"onDarkChanged", "3", "update"},
                    {"onVivoQSCenterThemeChanged", "1", "update"},
                    {"updateResources", "0", "update"},
            };
            int ok = 0;
            for (String[] h : hooks) {
                Method m = declared(c, h[0], Integer.parseInt(h[1]));
                if (m == null) continue;
                final boolean attach = "attach".equals(h[2]);
                module.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof View) onHeaderEvent((View) self, attach);
                    } catch (Throwable ignored) {
                    }
                    return r;
                });
                ok++;
            }
            if (ok == 0) {
                logLine("install=fail hooks=0");
                return "fail";
            }
            installed = true;
            lastEnabled = enabled();
            lastStyle = style();
            subscribeConf();
            scheduleWatchdog();
            logLine("install=ok hooks=" + ok + " enabled=" + lastEnabled + " style=" + lastStyle);
            return "ok";
        } catch (Throwable t) {
            logLine("install=fail " + brief(t));
            return "fail";
        }
    }

    private static void subscribeConf() {
        if (subscribed) return;
        try {
            Conf.subscribe(key -> {
                try {
                    MAIN.post(CcNativeHeaderGlass::onConfChanged);
                } catch (Throwable ignored) {
                }
            });
            subscribed = true;
        } catch (Throwable t) {
            logRate("err", "conf subscribe " + brief(t));
        }
    }

    private static void scheduleWatchdog() {
        if (watchdogScheduled) return;
        watchdogScheduled = true;
        MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    boolean now = enabled();
                    int st = style();
                    if (now != lastEnabled || st != lastStyle) {
                        onConfChanged();
                    } else if (now) {
                        View h = sHeader.get();
                        if (h != null && h.isAttachedToWindow()) applyHeader(h, false);
                    }
                } catch (Throwable ignored) {
                } finally {
                    MAIN.postDelayed(this, WATCHDOG_MS);
                }
            }
        }, WATCHDOG_MS);
    }

    private static boolean enabled() {
        try {
            return Conf.flag("enabled", true)
                    && Conf.flag("cc_native_glass", true)
                    && Conf.flag("cc_native_header_glass", true);
        } catch (Throwable t) {
            return true;
        }
    }

    private static int style() {
        try {
            return Conf.number("cc_glass_style", 0, 0, 2);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void onConfChanged() {
        try {
            boolean now = enabled();
            int st = style();
            if (now == lastEnabled && st == lastStyle) return;
            lastEnabled = now;
            lastStyle = st;
            if (!now) {
                int n = restoreAll();
                lastApplySig = "";
                lastNoopSig = "";
                logLine("flag off -> restore n=" + n);
                return;
            }
            View h = sHeader.get();
            if (h != null && h.isAttachedToWindow()) applyHeader(h, false);
        } catch (Throwable t) {
            logRate("err", "flag err " + brief(t));
        }
    }

    private static void onHeaderEvent(View header, boolean attach) {
        try {
            if (header == null) return;
            sHeader = new WeakReference<>(header);
            if (enabled()) {
                // 立即试一次（若已 attach/有尺寸），避免 updateIconBg 后短暂露出原生圆底；再按延迟重试。
                if (header.isAttachedToWindow()) {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        applyHeader(header, false);
                    } else {
                        MAIN.post(() -> {
                            try {
                                applyHeader(header, false);
                            } catch (Throwable ignored) {
                            }
                        });
                    }
                }
                if (attach) schedule(header, 100L, 300L, 600L);
                else schedule(header, 60L, 220L, 600L);
            } else {
                restoreAll();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void schedule(View header, long... delays) {
        try {
            if (header == null) return;
            final WeakReference<View> ref = new WeakReference<>(header);
            long now = android.os.SystemClock.uptimeMillis();
            Long last = PENDING.get(header);
            if (last != null && now - last < 60L) return;
            PENDING.put(header, now);
            for (long d : delays) {
                MAIN.postDelayed(() -> {
                    try {
                        View h = ref.get();
                        if (h == null || !h.isAttachedToWindow()) return;
                        applyHeader(h, false);
                    } catch (Throwable t) {
                        logRate("err", "apply " + brief(t));
                    }
                }, d);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void applyHeader(View header, boolean forceLog) {
        try {
            if (header == null || !header.isAttachedToWindow()) return;
            sHeader = new WeakReference<>(header);
            if (!enabled()) {
                restoreAll();
                return;
            }
            BtnRef edit = findButton(header, "mEdit", ID_EDIT, ID_NAME_EDIT);
            BtnRef setting = findButton(header, "mSetting", ID_SETTING, ID_NAME_SETTING);
            BtnRef more = findButton(header, "mMoreMenu", ID_MENU, ID_NAME_MENU);
            int n = 0;
            String e = applyOne(edit, n);
            boolean okE = "1".equals(e);
            if (okE) n++;
            String s = applyOne(setting, n);
            boolean okS = "1".equals(s);
            if (okS) n++;
            String m = applyOne(more, n);
            boolean okM = "1".equals(m);
            if (okM) n++;
            String src = "field";
            boolean anyId = (edit != null && edit.byId) || (setting != null && setting.byId)
                    || (more != null && more.byId);
            if (anyId) src = "id";
            if (n == 0) {
                String sig = e + "|" + s + "|" + m + "|" + src;
                if (!sig.equals(lastNoopSig)) {
                    lastNoopSig = sig;
                    logLine("noop edit=" + e + " setting=" + s + " more=" + m + " src=" + src);
                }
                return;
            }
            String sig = n + "|" + e + "|" + s + "|" + m + "|" + style() + "|" + src;
            if (forceLog || !sig.equals(lastApplySig)) {
                lastApplySig = sig;
                lastNoopSig = "";
                logLine("apply n=" + n + " edit=" + e + " setting=" + s + " more=" + m
                        + " style=" + style() + " src=" + src);
            }
        } catch (Throwable t) {
            logRate("err", "applyHeader " + brief(t));
        }
    }

    private static String applyOne(BtnRef ref, int already) {
        try {
            if (ref == null || !(ref.v instanceof ImageView)) return ref == null ? "0" : "skip";
            View b = ref.v;
            if (!b.isAttachedToWindow()) return "skip";
            if (b.getVisibility() != View.VISIBLE) return "skip";
            if (b.getWidth() <= 0 || b.getHeight() <= 0) return "skip";
            if (b.getParent() == null) return "skip";
            if (!applyButton(b)) return "skip";
            APPLIED.add(b);
            return "1";
        } catch (Throwable t) {
            logRate("err", "applyOne " + brief(t));
            return "skip";
        }
    }

    private static boolean applyButton(View b) {
        try {
            Orig o = origFor(b);
            if (!o.captured) captureButton(b, o);
            int st = style();
            int fill;
            int stroke;
            if (st == 1) {
                fill = 0x26000000;
                stroke = 0x99FFFFFF;
            } else if (st == 2) {
                fill = 0x40000000;
                stroke = 0x40FFFFFF;
            } else {
                fill = 0x33000000;
                stroke = 0x66FFFFFF;
            }
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(fill);
            gd.setStroke(Math.max(1, Math.round(dp(b, 1f))), stroke);
            b.setBackground(gd);
            int inset = Math.round(dp(b, 5f));
            int pad = Math.max(inset, Math.max(Math.max(o.padL, o.padT), Math.max(o.padR, o.padB)));
            b.setPadding(pad, pad, pad, pad);
            if (b instanceof ImageView) {
                ImageView iv = (ImageView) b;
                try { iv.setColorFilter(0xFFFFFFFF); } catch (Throwable ignored) {
                }
                setVivoColor(iv, 0xFFFFFFFF);
            }
            // 保持原生 clickable 状态；不设置 onClick/长按，不拦截 notify*Clicked。
            try { b.setClickable(o.clickable); } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable t) {
            logRate("err", "applyButton " + brief(t));
            return false;
        }
    }

    private static Orig origFor(View b) {
        synchronized (ORIG) {
            Orig o = ORIG.get(b);
            if (o == null) {
                o = new Orig();
                ORIG.put(b, o);
            }
            return o;
        }
    }

    private static void captureButton(View b, Orig o) {
        try {
            o.bg = b.getBackground();
            o.padL = b.getPaddingLeft();
            o.padT = b.getPaddingTop();
            o.padR = b.getPaddingRight();
            o.padB = b.getPaddingBottom();
            o.alpha = b.getAlpha();
            o.clickable = b.isClickable();
            if (b instanceof ImageView) {
                ImageView iv = (ImageView) b;
                try { o.colorFilter = iv.getColorFilter(); } catch (Throwable ignored) {
                }
                Integer c = getVivoColor(iv);
                if (c != null) {
                    o.color = c;
                    o.colorCaptured = true;
                }
            }
            o.captured = true;
        } catch (Throwable ignored) {
        }
    }

    private static int restoreAll() {
        int n = 0;
        List<View> list;
        synchronized (APPLIED) {
            list = new ArrayList<>(APPLIED);
        }
        for (View b : list) {
            restoreButton(b);
            n++;
        }
        // 也处理已记录但未在 APPLIED 的（异常中断）
        List<View> orphans;
        synchronized (ORIG) {
            orphans = new ArrayList<>(ORIG.keySet());
        }
        for (View b : orphans) {
            if (b != null && APPLIED.contains(b)) {
                restoreButton(b);
                n++;
            }
        }
        return n;
    }

    private static void restoreButton(View b) {
        try {
            if (b == null) return;
            APPLIED.remove(b);
            Orig o;
            synchronized (ORIG) {
                o = ORIG.remove(b);
            }
            if (o == null || !o.captured) return;
            try { b.setBackground(o.bg); } catch (Throwable ignored) {
            }
            try { b.setPadding(o.padL, o.padT, o.padR, o.padB); } catch (Throwable ignored) {
            }
            try { b.setAlpha(o.alpha); } catch (Throwable ignored) {
            }
            try { b.setClickable(o.clickable); } catch (Throwable ignored) {
            }
            if (b instanceof ImageView) {
                ImageView iv = (ImageView) b;
                if (o.colorCaptured) setVivoColor(iv, o.color);
                try { iv.setColorFilter(o.colorFilter); } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            logRate("err", "restore " + brief(t));
        }
    }

    private static BtnRef findButton(View header, String field, int id, String idName) {
        BtnRef r = new BtnRef();
        try {
            Object v = getField(header, field);
            if (v instanceof View) {
                r.v = (View) v;
                r.byId = false;
                return r;
            }
        } catch (Throwable ignored) {
        }
        try {
            View x = findById(header, id, idName);
            if (x != null) {
                r.v = x;
                r.byId = true;
            }
        } catch (Throwable ignored) {
        }
        return r;
    }

    private static View findById(View header, int literal, String name) {
        try {
            int id = header.getResources().getIdentifier(name, "id",
                    header.getContext().getPackageName());
            if (id != 0) {
                View v = header.findViewById(id);
                if (v != null) return v;
            }
        } catch (Throwable ignored) {
        }
        try {
            return header.findViewById(literal);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ tint helpers

    private static Integer getVivoColor(ImageView iv) {
        try {
            String key = "getColor#" + iv.getClass().getName();
            Method m = METHOD_CACHE.get(key);
            if (m == null) {
                m = iv.getClass().getMethod("getColor");
                m.setAccessible(true);
                METHOD_CACHE.put(key, m);
            }
            Object r = m.invoke(iv);
            return r instanceof Integer ? (Integer) r : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setVivoColor(ImageView iv, int color) {
        try {
            String key = "setColor#" + iv.getClass().getName();
            Method m = METHOD_CACHE.get(key);
            if (m == null) {
                m = iv.getClass().getMethod("setColor", int.class);
                m.setAccessible(true);
                METHOD_CACHE.put(key, m);
            }
            m.invoke(iv, color);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ reflection

    private static Method declared(Class<?> cls, String name, int count) {
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == count) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Object getField(Object obj, String name) {
        if (obj == null) return null;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static float dp(View v, float dp) {
        try {
            return dp * v.getResources().getDisplayMetrics().density;
        } catch (Throwable t) {
            return dp;
        }
    }

    private static void logLine(String msg) {
        try {
            Log.i(TAG, "cchdr " + msg);
        } catch (Throwable ignored) {
        }
        try {
            IslandGlass.always("cchdr " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logRate(String key, String msg) {
        try {
            long now = android.os.SystemClock.uptimeMillis();
            Long at = LOG_AT.get(key);
            if (at != null && now - at < 8000L) return;
            LOG_AT.put(key, now);
            logLine("err " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static String brief(Throwable t) {
        if (t == null) return "null";
        String m = t.getMessage();
        if (m == null) m = "";
        if (m.length() > 80) m = m.substring(0, 80);
        return t.getClass().getSimpleName() + (m.isEmpty() ? "" : ":" + m);
    }
}
