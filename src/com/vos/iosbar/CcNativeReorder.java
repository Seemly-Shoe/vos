package com.vos.iosbar;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * v4.42：原生 SuperQS 第一页（rvFirst）重排：把 2x2 滑块（volume_seek_bar/light_seek_bar 自定义滑块）
 * 移到 sound/ringer 组（volume_group）之前/左侧；sound 组放右侧；BT 放右侧第二行。
 *
 * <p>根因：FlowLayoutManager 按 LayoutItem.slot（TileSlot row/column）定位，不只看 displayItems 顺序；
 * 因此同时（1）hook VivoQSContainerAdapter.updateDisplayItems 重排 displayItems（rvFirst，isFirst=true），
 * （2）hook getLayoutItemAtPosition 替换 sound/slider/BT 的 LayoutItem.slot 为目标 slot（swap + BT 右列），
 * 让 FlowLayoutManager/itemProvider 一致；只处理 rvFirst，rvSecond 不动。</p>
 *
 * <p>开关：enabled && cc_native_glass && cc_native_reorder（默认 true）；关闭时 PLAN=null 恢复原 slot，
 * 下次原生 updateDisplayItems 原 list 覆盖；Conf.subscribe 热切换时立即 notify/重排。异常全吞。</p>
 */
final class CcNativeReorder {
    private static final String TAG = "iOSBar";
    private static final String CLS_ADAPTER =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.VivoQSContainerAdapter";
    private static final String CLS_LAYOUT_ITEM =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.LayoutItem";
    private static final String CLS_TILE_SLOT =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.model.TileSlot";
    private static final String CLS_FLEX_ITEM =
            "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.DisplayItem$FlexDisplayItem";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, Long> LOG_AT = new HashMap<>();
    private static volatile boolean installed;
    private static volatile boolean lastOn;
    private static volatile ClassLoader sCl;
    private static volatile Plan sPlan;
    private static volatile WeakReference<Object> sAdapter = new WeakReference<>(null);
    private static volatile WeakReference<View> sRv = new WeakReference<>(null);
    private static String lastLogSig = "";
    private static String lastNoopSig = "";

    private CcNativeReorder() {}

    private static final class ItemInfo {
        Object item;
        int index;
        String spec = "";
        String view = "";
        int row = -1;
        int col = -1;
        int colSpan = 1;
        int rowSpan = 1;
        boolean sound;
        boolean slider;
        boolean bt;
    }

    private static final class Plan {
        WeakReference<Object> adapter;
        String soundSpec = "";
        String sliderSpec = "";
        String btSpec = "";
        int sndIndex = -1;
        int sldIndex = -1;
        int btIndex = -1;
        Map<String, Object> targets = new HashMap<>();
    }

    /** 仅 plugin 进程调用；返回 ok / cached / fail。 */
    static String install(XposedModule module, ClassLoader hostCl) {
        if (installed) return "cached";
        try {
            sCl = hostCl;
            Class<?> c = Class.forName(CLS_ADAPTER, false, hostCl);
            Method upd = declared(c, "updateDisplayItems", 1);
            Method gl = declared(c, "getLayoutItemAtPosition", 1);
            if (upd == null || gl == null) {
                logLine("install=fail methods upd=" + (upd != null) + " gl=" + (gl != null));
                return "fail";
            }
            module.hook(upd).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object[] args = chain.getArgs().toArray();
                try {
                    Object self = chain.getThisObject();
                    if (self != null && isFirst(self)) {
                        sAdapter = new WeakReference<>(self);
                        Object rv = getField(self, "recyclerView");
                        if (rv instanceof View) sRv = new WeakReference<>((View) rv);
                        if (enabled()) {
                            if (args.length > 0 && args[0] instanceof List) {
                                List<?> src = (List<?>) args[0];
                                Plan p = buildPlan(self, src);
                                if (p != null) {
                                    ArrayList<Object> copy = new ArrayList<>(src);
                                    reorder(copy, p);
                                    sPlan = p;
                                    args[0] = copy;
                                    logPlan(src, copy, p);
                                } else {
                                    sPlan = null;
                                    logNoop(src);
                                }
                            }
                        } else {
                            sPlan = null;
                            lastLogSig = "";
                        }
                    }
                } catch (Throwable t) {
                    logRate("err", "err update " + brief(t));
                }
                return chain.proceed(args);
            });
            module.hook(gl).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Plan p = sPlan;
                    if (p == null || r == null) return r;
                    Object self = chain.getThisObject();
                    if (self == null || p.adapter.get() != self) return r;
                    String spec = str(getField(r, "spec"));
                    Object target = p.targets.get(spec);
                    if (target == null) return r;
                    Object cur = getField(r, "slot");
                    if (cur != null && getInt(cur, "row", -1) == getInt(target, "row", -2)
                            && getInt(cur, "column", -1) == getInt(target, "column", -2)) {
                        return r;
                    }
                    return rebuildLayoutItem(r, target);
                } catch (Throwable t) {
                    logRate("err", "err layout " + brief(t));
                }
                return r;
            });
            installed = true;
            lastOn = enabled();
            subscribeConf();
            logLine("install=ok enabled=" + lastOn + " cl=" + hostCl.getClass().getSimpleName());
            return "ok";
        } catch (Throwable t) {
            logLine("install=fail " + brief(t));
            return "fail";
        }
    }

    private static void subscribeConf() {
        try {
            Conf.subscribe(key -> {
                try {
                    MAIN.post(CcNativeReorder::onFlagChanged);
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable t) {
            logRate("err", "conf subscribe err " + brief(t));
        }
    }

    private static boolean enabled() {
        try {
            return Conf.flag("enabled", true)
                    && Conf.flag("cc_native_glass", true)
                    && Conf.flag("cc_native_reorder", true);
        } catch (Throwable t) {
            return true;
        }
    }

    private static void onFlagChanged() {
        try {
            boolean now = enabled();
            if (now == lastOn) return;
            lastOn = now;
            lastLogSig = "";
            lastNoopSig = "";
            if (!now) {
                sPlan = null;
                notifyCaptured();
                logLine("flag off");
                return;
            }
            Object ad = sAdapter.get();
            if (ad != null) {
                Object items = getField(ad, "displayItems");
                if (items instanceof List) {
                    ArrayList<Object> copy = new ArrayList<>((List<?>) items);
                    try {
                        Method m = ad.getClass().getMethod("updateDisplayItems", List.class);
                        m.setAccessible(true);
                        m.invoke(ad, copy);
                    } catch (Throwable t) {
                        logRate("err", "flag on update err " + brief(t));
                    }
                }
            }
            notifyCaptured();
            logLine("flag on");
        } catch (Throwable t) {
            logRate("err", "flag err " + brief(t));
        }
    }

    private static void notifyCaptured() {
        try {
            Object ad = sAdapter.get();
            if (ad != null) {
                try {
                    Method m = ad.getClass().getMethod("notifyDataSetChanged");
                    m.setAccessible(true);
                    m.invoke(ad);
                } catch (Throwable ignored) {
                }
            }
            View rv = sRv.get();
            if (rv != null) {
                try {
                    rv.requestLayout();
                    rv.invalidate();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isFirst(Object adapter) {
        try {
            Object v = getField(adapter, "isFirst");
            return v instanceof Boolean && (Boolean) v;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ plan/reorder

    private static Plan buildPlan(Object adapter, List<?> src) {
        try {
            List<ItemInfo> infos = new ArrayList<>();
            int n = Math.min(src.size(), 64);
            for (int i = 0; i < n; i++) {
                ItemInfo it = infoOf(src.get(i), i);
                if (it != null) infos.add(it);
            }
            ItemInfo snd = null;
            for (ItemInfo it : infos) {
                if (it.sound) {
                    snd = it;
                    break;
                }
            }
            if (snd == null) return null;
            ItemInfo sld = null;
            int best = -1;
            for (ItemInfo it : infos) {
                if (!it.slider || it == snd) continue;
                int score = 0;
                if (it.col > snd.col) score += 40;
                if (it.colSpan >= 2 && it.rowSpan >= 2) score += 20;
                if ("volume_seek_bar".equals(it.spec)) score += 10;
                else if ("light_seek_bar".equals(it.spec)) score += 5;
                if (score > best) {
                    best = score;
                    sld = it;
                }
            }
            if (sld == null || snd.row < 0 || snd.col < 0 || sld.row < 0 || sld.col < 0) return null;
            // 只有滑块当前在 sound/ringer 右侧时才需要交换；已在左侧则 no-op。
            if (sld.col <= snd.col) return null;
            ItemInfo bt = null;
            for (ItemInfo it : infos) {
                if (it.bt && it != snd && it != sld) {
                    bt = it;
                    break;
                }
            }
            Plan p = new Plan();
            p.adapter = new WeakReference<>(adapter);
            p.soundSpec = snd.spec;
            p.sliderSpec = sld.spec;
            p.sndIndex = snd.index;
            p.sldIndex = sld.index;
            p.btIndex = bt == null ? -1 : bt.index;
            p.btSpec = bt == null ? "" : bt.spec;
            // swap sound/slider：slider 到 sound 原位（左），sound 到 slider 原位（右）
            Object sliderTarget = makeSlot(snd.row, snd.col);
            Object soundTarget = makeSlot(sld.row, sld.col);
            if (!p.sliderSpec.isEmpty()) p.targets.put(p.sliderSpec, sliderTarget);
            if (!p.soundSpec.isEmpty()) p.targets.put(p.soundSpec, soundTarget);
            if (bt != null && bt.row >= 0 && !p.btSpec.isEmpty()) {
                // BT 移到右侧列（原 slider 列）的下一行（它自己的 row）。
                Object btTarget = makeSlot(bt.row, sld.col);
                p.targets.put(p.btSpec, btTarget);
            }
            return p;
        } catch (Throwable t) {
            logRate("err", "plan err " + brief(t));
            return null;
        }
    }

    private static void reorder(ArrayList<Object> copy, Plan p) {
        try {
            int anchor = Integer.MAX_VALUE;
            if (p.sndIndex >= 0 && p.sndIndex < copy.size()) anchor = Math.min(anchor, p.sndIndex);
            if (p.btIndex >= 0 && p.btIndex < copy.size()) anchor = Math.min(anchor, p.btIndex);
            if (anchor == Integer.MAX_VALUE || p.sldIndex < 0 || p.sldIndex >= copy.size()) return;
            if (p.sldIndex < anchor) return; // 已在 sound/BT 之前
            Object slider = copy.remove(p.sldIndex);
            if (anchor > copy.size()) anchor = copy.size();
            copy.add(anchor, slider);
        } catch (Throwable t) {
            logRate("err", "reorder err " + brief(t));
        }
    }

    private static ItemInfo infoOf(Object item, int index) {
        try {
            if (item == null || !item.getClass().getName().equals(CLS_FLEX_ITEM)) return null;
            Object record = getField(item, "record");
            if (record == null) return null;
            Object tile = getField(record, "tile");
            if (tile == null) return null;
            String spec = str(invoke(tile, "getTileSpec"));
            Object model = invoke(tile, "getVivoQSModel");
            Object slot = model != null ? getField(model, "slot") : null;
            if (slot == null) slot = getField(item, "slot");
            if (slot == null) return null;
            int row = getInt(slot, "row", -1);
            int col = getInt(slot, "column", -1);
            Object size = model != null ? getField(model, "tileSize") : getField(item, "tileSize");
            int cs = size == null ? 1 : getInt(size, "columnSpan", 1);
            int rs = size == null ? 1 : getInt(size, "rowSpan", 1);
            Object view = getField(record, "tileView");
            String vc = view == null ? "" : view.getClass().getName();
            String simple = vc.substring(vc.lastIndexOf('.') + 1);
            ItemInfo it = new ItemInfo();
            it.item = item;
            it.index = index;
            it.spec = spec == null ? "" : spec;
            it.view = simple;
            it.row = row;
            it.col = col;
            it.colSpan = cs;
            it.rowSpan = rs;
            String sl = it.spec.toLowerCase(Locale.US);
            it.sound = "volume_group".equals(it.spec)
                    || simple.endsWith("VivoSuperQSVolumeGroupTileViewImpl")
                    || (("silent_mode".equals(it.spec) || "vibrate_mode".equals(it.spec)) && (cs > 1 || rs > 1));
            it.slider = "volume_seek_bar".equals(it.spec) || "light_seek_bar".equals(it.spec)
                    || (simple.endsWith("VivoSuperQSTileCustomViewImpl") && sl.contains("seek"));
            it.bt = "bluetooth".equals(it.spec) || "bt".equals(it.spec) || sl.contains("bluetooth");
            return it;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object rebuildLayoutItem(Object old, Object targetSlot) {
        try {
            ClassLoader cl = sCl;
            if (cl == null) cl = old.getClass().getClassLoader();
            Class<?> li = Class.forName(CLS_LAYOUT_ITEM, false, cl);
            Class<?> ts = Class.forName(CLS_TILE_SLOT, false, cl);
            Constructor<?> ctor = li.getDeclaredConstructor(ts, int.class, int.class, String.class,
                    boolean.class, int.class);
            ctor.setAccessible(true);
            int cs = getInt(old, "columnSpan", 1);
            int rs = getInt(old, "rowSpan", 1);
            String spec = str(getField(old, "spec"));
            boolean resizing = Boolean.TRUE.equals(getField(old, "resizing"));
            int origin = getInt(old, "originSpanCount", 0);
            return ctor.newInstance(targetSlot, cs, rs, spec, resizing, origin);
        } catch (Throwable t) {
            logRate("err", "rebuild err " + brief(t));
            return old;
        }
    }

    private static Object makeSlot(int row, int col) throws Exception {
        ClassLoader cl = sCl;
        Class<?> ts = Class.forName(CLS_TILE_SLOT, false, cl);
        Constructor<?> ctor = ts.getDeclaredConstructor(int.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(row, col);
    }

    // ------------------------------------------------------------------ labels/log

    private static void logPlan(List<?> before, List<?> after, Plan p) {
        try {
            String b = labels(before);
            String a = labels(after);
            String sig = p.sliderSpec + "|" + p.soundSpec + "|" + p.btSpec + "|" + b + "->" + a;
            if (sig.equals(lastLogSig)) return;
            lastLogSig = sig;
            lastNoopSig = "";
            logLine("before=[" + b + "] after=[" + a + "]");
        } catch (Throwable ignored) {
        }
    }

    private static void logNoop(List<?> src) {
        try {
            String sig = labels(src);
            if (sig.equals(lastNoopSig)) return;
            lastNoopSig = sig;
            logLine("noop specs=[" + sig + "]");
        } catch (Throwable ignored) {
        }
    }

    private static String labels(List<?> list) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(list == null ? 0 : list.size(), 12);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append(labelOf(list.get(i)));
            if (sb.length() > 360) break;
        }
        if (list != null && list.size() > n) sb.append(",...");
        return sb.toString();
    }

    private static String labelOf(Object item) {
        try {
            if (item == null) return "null";
            String cn = item.getClass().getName();
            if (!cn.equals(CLS_FLEX_ITEM)) {
                String s = item.getClass().getSimpleName();
                return s.length() > 24 ? s.substring(0, 24) : s;
            }
            Object record = getField(item, "record");
            Object tile = record == null ? null : getField(record, "tile");
            String spec = tile == null ? "" : str(invoke(tile, "getTileSpec"));
            Object view = record == null ? null : getField(record, "tileView");
            String v = view == null ? "?" : view.getClass().getSimpleName();
            String s = spec == null || spec.isEmpty() ? v : (v + ":" + spec);
            return s.length() > 46 ? s.substring(0, 46) : s;
        } catch (Throwable t) {
            return "?";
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

    private static int getInt(Object obj, String name, int def) {
        try {
            Object v = getField(obj, name);
            return v instanceof Integer ? (Integer) v : def;
        } catch (Throwable t) {
            return def;
        }
    }

    private static Object invoke(Object target, String name, Object... args) {
        if (target == null) return null;
        try {
            for (Method m : target.getClass().getMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
                m.setAccessible(true);
                return m.invoke(target, args);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static void logLine(String msg) {
        try {
            Log.i(TAG, "ccreorder " + msg);
        } catch (Throwable ignored) {
        }
        try {
            IslandGlass.always("ccreorder " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logRate(String key, String msg) {
        try {
            long now = android.os.SystemClock.uptimeMillis();
            Long at = LOG_AT.get(key);
            if (at != null && now - at < 8000L) return;
            LOG_AT.put(key, now);
            logLine(msg);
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
