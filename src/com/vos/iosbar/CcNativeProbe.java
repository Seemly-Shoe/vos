package com.vos.iosbar;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * v4.40：真实 vivo 原生 SuperQS / Header 结构 one-shot 探测（只读、只写日志、不改外观/行为）。
 *
 * <p>仅 plugin 进程安装；hook 目标类 onAttachedToWindow / Adapter.onAttachedToRecyclerView，
 * proceed 后 post 200ms dump 一次：类字段（关键 View/RecyclerView/adapter/LayoutManager/panel/tile）、
 * View 树 depth≤6、RecyclerView adapter/itemCount/itemViewType/LayoutManager/span、tile 父容器。
 * 每次进程每类只 dump 一次，全局总行数/字符预算；所有反射/异常吞掉；默认开，
 * {@code Conf.flag("cc_native_probe", true)} 可关。</p>
 */
final class CcNativeProbe {
    private static final String TAG = "iOSBar";
    private static final String TAG_LOG = "ccprobe ";
    private static final long POST_MS = 200L;
    private static final int MAX_TOTAL_LINES = 280;
    private static final int MAX_TOTAL_CHARS = 36000;
    private static final int MAX_LINE_CHARS = 240;
    private static final int MAX_CHILDREN = 7;
    private static final int MAX_TREE_DEPTH = 6;

    private static final String[][] TARGETS = {
            // tag, class, method, paramCount, filterClassSuffix
            {"qsc", "com.vivo.systemuiplugin.systemui.vivoqscenter.QSCenterWindowView", "onAttachedToWindow", "0", ""},
            {"container", "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.VivoSuperQSContainer", "onAttachedToWindow", "0", ""},
            {"header", "com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoSuperQSHeader", "onAttachedToWindow", "0", ""},
            {"adapter", "com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.view.VivoQSContainerAdapter", "onAttachedToRecyclerView", "1", ""},
            {"volgroup", "com.vivo.systemuiplugin.systemui.qs.tileimpl.os7.VivoSuperQSGroupTileViewImpl", "onAttachedToWindow", "0", "VivoSuperQSVolumeGroupTileViewImpl"},
    };
    private static final int[] LIMIT_LINES = {30, 110, 55, 40, 28};
    private static final int[] LIMIT_CHARS = {3500, 12500, 6000, 4500, 3000};
    private static final int[] LIMIT_DEPTH = {4, 6, 5, 4, 4};

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<String> DUMPED = ConcurrentHashMap.newKeySet();
    private static volatile boolean installed;
    private static volatile Class<?> sRecyclerClass;

    private static String curTag;
    private static StringBuilder curBuf;
    private static int curLines;
    private static int curChars;
    private static int curLimitLines;
    private static int curLimitChars;
    private static int curDepth;
    private static boolean curTruncated;
    private static int totalLines;
    private static int totalChars;

    private CcNativeProbe() {}

    /** 仅 plugin 进程调用；返回 ok / partial / cached / off / fail。 */
    static String install(XposedModule module, ClassLoader hostCl) {
        if (!probeOn()) {
            logLine("install=off flag=0");
            return "off";
        }
        if (installed) return "cached";
        int ok = 0;
        StringBuilder miss = new StringBuilder();
        for (String[] t : TARGETS) {
            try {
                Class<?> c = Class.forName(t[1], false, hostCl);
                int pc = Integer.parseInt(t[3]);
                Method m = declaredMethod(c, t[2], pc);
                if (m == null) {
                    miss.append(t[0]).append(":method ");
                    continue;
                }
                final String tag = t[0];
                final String filter = t[4];
                module.hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self != null && (filter == null || filter.isEmpty()
                                || self.getClass().getName().endsWith(filter))) {
                            schedule(tag, self);
                        }
                    } catch (Throwable ignored) {
                    }
                    return r;
                });
                ok++;
            } catch (Throwable e) {
                miss.append(t[0]).append(":").append(e.getClass().getSimpleName()).append(' ');
            }
        }
        installed = ok > 0;
        String st = ok == TARGETS.length ? "ok" : (ok > 0 ? "partial" : "fail");
        logLine("install=" + st + " hooks=" + ok + "/" + TARGETS.length
                + (miss.length() > 0 ? " miss=" + miss.toString().trim() : ""));
        return st;
    }

    private static boolean probeOn() {
        try {
            return Conf.flag("cc_native_probe", true);
        } catch (Throwable t) {
            return true;
        }
    }

    private static Method declaredMethod(Class<?> cls, String name, int count) {
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == count) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static void schedule(String tag, Object target) {
        try {
            if (!probeOn()) return;
            if (!DUMPED.add(tag)) return;
            final WeakReference<Object> ref = new WeakReference<>(target);
            MAIN.postDelayed(() -> {
                try {
                    if (!probeOn()) return;
                    Object o = ref.get();
                    if (o == null) return;
                    if (o instanceof View) dumpViewTarget(tag, (View) o);
                    else dumpAdapterTarget(tag, o);
                } catch (Throwable t) {
                    synchronized (CcNativeProbe.class) {
                        if (curBuf == null) begin(tag);
                        emit("error=" + brief(t));
                        flush();
                    }
                }
            }, POST_MS);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ dumps

    private static void dumpViewTarget(String tag, View root) {
        int idx = targetIndex(tag);
        begin(tag, idx >= 0 ? LIMIT_LINES[idx] : 35, idx >= 0 ? LIMIT_CHARS[idx] : 4000,
                idx >= 0 ? LIMIT_DEPTH[idx] : 5);
        emit("root cls=" + root.getClass().getName() + " " + viewSummary(root));
        int fieldCap = "qsc".equals(tag) ? 14
                : ("container".equals(tag) ? 40
                : ("header".equals(tag) ? 24 : 14));
        emitFields(root, root.getClass(), "root", fieldCap);
        if ("container".equals(tag)) emitSpecs(root);
        View rv = findRecycler(root, 0);
        if (rv != null) dumpRecycler(tag, rv);
        dumpTree(root, 0);
        flush();
    }

    private static void dumpAdapterTarget(String tag, Object adapter) {
        begin(tag, 40, 4500, 4);
        emit("adapter cls=" + adapter.getClass().getName());
        Object rvObj = getField(adapter, "recyclerView");
        View rv = rvObj instanceof View ? (View) rvObj : null;
        if (rv != null) emit("adapter.recyclerView " + viewSummary(rv));
        emitFields(adapter, adapter.getClass(), "adapter", 18);
        Object items = getField(adapter, "displayItems");
        if (items instanceof List) emit("displayItems=" + listSummary(items, 8));
        if (rv != null) {
            dumpRecycler(tag, rv);
            dumpTree(rv, 0);
        }
        flush();
    }

    private static void emitSpecs(View container) {
        try {
            Object v = invoke(container, "getShowTilesSpecs");
            if (v instanceof List) {
                List<?> l = (List<?>) v;
                emit("showTilesSpecs(" + l.size() + ")=" + listSummary(v, 16));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void dumpRecycler(String tag, View rv) {
        try {
            Object adapter = invoke(rv, "getAdapter");
            Object lm = invoke(rv, "getLayoutManager");
            int count = adapter == null ? -1 : invokeInt(adapter, "getItemCount");
            String types = "";
            if (adapter != null && count > 0) {
                StringBuilder tb = new StringBuilder();
                int n = Math.min(count, 6);
                for (int i = 0; i < n; i++) {
                    if (i > 0) tb.append(',');
                    tb.append(invokeInt(adapter, "getItemViewType", i));
                }
                types = " types=[" + tb + "]";
            }
            emit("recycler cls=" + rv.getClass().getName() + " adapter="
                    + (adapter == null ? "null" : adapter.getClass().getName())
                    + " lm=" + (lm == null ? "null" : lm.getClass().getName())
                    + " itemCount=" + count + types);
            if (adapter != null) {
                emitFields(adapter, adapter.getClass(), "rv.adapter", 14);
                Object items = getField(adapter, "displayItems");
                if (items instanceof List) emit("rv.adapter.displayItems=" + listSummary(items, 8));
            }
            if (lm != null) {
                emit("rv.lm=" + lm.getClass().getName() + layoutExtra(lm));
                emitFields(lm, lm.getClass(), "rv.lm", 10);
            }
        } catch (Throwable t) {
            emit("recyclerErr=" + brief(t));
        }
    }

    private static void emitFields(Object obj, Class<?> cls, String label, int max) {
        if (obj == null || cls == null) return;
        try {
            Field[] fs = cls.getDeclaredFields();
            int n = 0;
            for (Field f : fs) {
                if (curBuf == null || curLines >= curLimitLines) return;
                if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) continue;
                if (n++ >= max) {
                    emit(label + " fields... truncated");
                    return;
                }
                Object v;
                try {
                    f.setAccessible(true);
                    v = f.get(obj);
                } catch (Throwable t) {
                    v = "<?>";
                }
                emit(label + " ." + f.getName() + ":" + typeName(f.getType()) + "=" + summarize(v));
            }
        } catch (Throwable t) {
            emit(label + " fieldsErr=" + brief(t));
        }
    }

    private static void dumpTree(View v, int depth) {
        if (v == null || curBuf == null || curLines >= curLimitLines || curChars >= curLimitChars) return;
        if (depth > curDepth || depth > MAX_TREE_DEPTH) return;
        StringBuilder ind = new StringBuilder();
        for (int i = 0; i < depth; i++) ind.append(' ');
        String line = ind + viewSummary(v);
        if (v instanceof TextView) {
            CharSequence tx = ((TextView) v).getText();
            if (tx != null) line += " text=\"" + oneLine(tx.toString(), 30) + "\"";
        }
        emit("tree " + line);
        if (depth >= curDepth || !(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        int n = g.getChildCount();
        int lim = Math.min(n, MAX_CHILDREN);
        for (int i = 0; i < lim; i++) {
            if (curLines >= curLimitLines || curChars >= curLimitChars) break;
            try {
                dumpTree(g.getChildAt(i), depth + 1);
            } catch (Throwable ignored) {
            }
        }
        if (n > lim) emit("tree " + ind + "... +" + (n - lim) + " children");
    }

    private static View findRecycler(View v, int depth) {
        if (v == null || depth > 6) return null;
        if (isRecycler(v)) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = Math.min(g.getChildCount(), 16);
            for (int i = 0; i < n; i++) {
                View r = findRecycler(g.getChildAt(i), depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static String viewSummary(View v) {
        if (v == null) return "null";
        String cn = v.getClass().getSimpleName();
        String id = idName(v);
        int w = 0, h = 0, x = 0, y = 0, ch = 0;
        String vis = "?";
        try {
            w = v.getWidth();
            h = v.getHeight();
            x = Math.round(v.getX());
            y = Math.round(v.getY());
            int vv = v.getVisibility();
            vis = vv == View.VISIBLE ? "V" : (vv == View.INVISIBLE ? "I" : "G");
            if (v instanceof ViewGroup) ch = ((ViewGroup) v).getChildCount();
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        sb.append(cn).append('#').append(id).append(' ').append(w).append('x').append(h)
                .append(" @").append(x).append(',').append(y).append(" vis=").append(vis)
                .append(" ch=").append(ch);
        if (isRecycler(v)) sb.append(recyclerExtra(v));
        if (isTileClass(v.getClass().getName())) {
            ViewParent p = v.getParent();
            sb.append(" tile parent=").append(p instanceof View ? ((View) p).getClass().getSimpleName()
                    : String.valueOf(p));
        }
        return oneLine(sb.toString(), 200);
    }

    private static String recyclerExtra(View v) {
        try {
            Object adapter = invoke(v, "getAdapter");
            Object lm = invoke(v, "getLayoutManager");
            int count = adapter == null ? -1 : invokeInt(adapter, "getItemCount");
            StringBuilder tb = new StringBuilder();
            if (adapter != null && count > 0) {
                int n = Math.min(count, 5);
                for (int i = 0; i < n; i++) {
                    if (i > 0) tb.append(',');
                    tb.append(invokeInt(adapter, "getItemViewType", i));
                }
            }
            return " rv[adapter=" + (adapter == null ? "null" : adapter.getClass().getSimpleName())
                    + " lm=" + (lm == null ? "null" : lm.getClass().getSimpleName())
                    + " count=" + count + " types=" + tb + (lm == null ? "" : layoutExtra(lm)) + "]";
        } catch (Throwable t) {
            return " rv?";
        }
    }

    private static String layoutExtra(Object lm) {
        if (lm == null) return "";
        try {
            String cn = lm.getClass().getName();
            StringBuilder sb = new StringBuilder();
            if (cn.contains("GridLayoutManager")) {
                Object sc = invoke(lm, "getSpanCount");
                sb.append(" spanCount=").append(sc);
            }
            Object col = getField(lm, "columnCount");
            if (col != null) sb.append(" columnCount=").append(col);
            Object first = getField(lm, "isFirst");
            if (first != null) sb.append(" isFirst=").append(first);
            Object cell = getField(lm, "cellHeight");
            if (cell != null) sb.append(" cellHeight=").append(cell);
            Object edit = getField(lm, "isEditMode");
            if (edit != null) sb.append(" isEditMode=").append(edit);
            Object occ = getField(lm, "gridOccupied");
            if (occ instanceof java.util.Map) sb.append(" gridOccupied=").append(((java.util.Map<?, ?>) occ).size());
            return oneLine(sb.toString(), 100);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String idName(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID || id == 0) return "-";
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            try {
                int id = v.getId();
                return id == 0 ? "-" : "0x" + Integer.toHexString(id);
            } catch (Throwable ignored) {
                return "-";
            }
        }
    }

    private static boolean isRecycler(View v) {
        try {
            Class<?> c = sRecyclerClass;
            if (c == null) {
                ClassLoader cl = v.getClass().getClassLoader();
                c = Class.forName("androidx.recyclerview.widget.RecyclerView", false,
                        cl != null ? cl : CcNativeProbe.class.getClassLoader());
                sRecyclerClass = c;
            }
            return c.isInstance(v);
        } catch (Throwable t) {
            return v.getClass().getName().endsWith("RecyclerView");
        }
    }

    private static boolean isTileClass(String cn) {
        return cn.endsWith("VivoSuperQSPanelTileViewImpl") || cn.endsWith("VivoSuperQSTileViewImpl")
                || cn.endsWith("VivoPanelTileViewImpl") || cn.endsWith("VivoAnimPanelTileViewImpl")
                || cn.endsWith("VivoSuperQSGroupTileViewImpl") || cn.endsWith("VivoSuperQSConnectGroupTileViewImpl")
                || cn.endsWith("VivoSuperQSVolumeGroupTileViewImpl");
    }

    // ------------------------------------------------------------------ summarize

    private static String summarize(Object v) {
        return summarize(v, 0);
    }

    private static String summarize(Object v, int depth) {
        try {
            if (v == null) return "null";
            if (v instanceof View) return viewSummary((View) v);
            if (v instanceof CharSequence) return "\"" + oneLine(v.toString(), 48) + "\"";
            if (v instanceof Number || v instanceof Boolean || v instanceof Character) return String.valueOf(v);
            if (v instanceof List) {
                List<?> l = (List<?>) v;
                StringBuilder sb = new StringBuilder("List(").append(l.size()).append(")");
                if (depth < 1) {
                    sb.append('[');
                    int n = Math.min(l.size(), 3);
                    for (int i = 0; i < n; i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(shortSummary(l.get(i), depth + 1));
                    }
                    if (l.size() > n) sb.append(", ...");
                    sb.append(']');
                }
                return oneLine(sb.toString(), 140);
            }
            if (v instanceof java.util.Map) return v.getClass().getSimpleName() + "(" + ((java.util.Map<?, ?>) v).size() + ")";
            if (v instanceof Set) return v.getClass().getSimpleName() + "(" + ((Set<?>) v).size() + ")";
            String cn = v.getClass().getName();
            if (cn.contains("Adapter")) {
                return v.getClass().getSimpleName() + "(count=" + invokeInt(v, "getItemCount") + ")";
            }
            if (cn.contains("LayoutManager")) return v.getClass().getSimpleName() + layoutExtra(v);
            if (cn.contains("Logger") || cn.contains("LogBuffer")) return v.getClass().getSimpleName();
            return v.getClass().getSimpleName();
        } catch (Throwable t) {
            return "<?>";
        }
    }

    private static String shortSummary(Object v, int depth) {
        if (v == null) return "null";
        if (v instanceof View) return ((View) v).getClass().getSimpleName();
        if (v instanceof CharSequence) return "\"" + oneLine(v.toString(), 36) + "\"";
        return summarize(v, depth);
    }

    private static String listSummary(Object o, int max) {
        if (!(o instanceof List)) return String.valueOf(o);
        List<?> l = (List<?>) o;
        StringBuilder sb = new StringBuilder("List(").append(l.size()).append(")[");
        int n = Math.min(l.size(), max);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(", ");
            sb.append(shortSummary(l.get(i), 1));
        }
        if (l.size() > n) sb.append(", ...");
        return oneLine(sb.append(']').toString(), 220);
    }

    // ------------------------------------------------------------------ reflection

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

    private static Object invoke(Object target, String name, Object... args) {
        if (target == null) return null;
        try {
            for (Method m : target.getClass().getMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
                Class<?>[] pt = m.getParameterTypes();
                boolean ok = true;
                for (int i = 0; i < pt.length; i++) {
                    Object a = args[i];
                    if (a == null) {
                        if (pt[i].isPrimitive()) { ok = false; break; }
                    } else if (pt[i].isPrimitive()) {
                        if (pt[i] == int.class && a instanceof Integer) continue;
                        if (pt[i] == long.class && a instanceof Long) continue;
                        if (pt[i] == boolean.class && a instanceof Boolean) continue;
                        ok = false;
                        break;
                    } else if (!pt[i].isInstance(a)) {
                        ok = false;
                        break;
                    }
                }
                if (!ok) continue;
                m.setAccessible(true);
                return m.invoke(target, args);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int invokeInt(Object target, String name, Object... args) {
        Object v = invoke(target, name, args);
        return v instanceof Integer ? (Integer) v : -1;
    }

    private static String typeName(Class<?> t) {
        if (t == null) return "?";
        try {
            return t.getSimpleName();
        } catch (Throwable e) {
            return "?";
        }
    }

    // ------------------------------------------------------------------ output / budget

    private static int targetIndex(String tag) {
        for (int i = 0; i < TARGETS.length; i++) {
            if (TARGETS[i][0].equals(tag)) return i;
        }
        return -1;
    }

    private static void begin(String tag) {
        int idx = targetIndex(tag);
        begin(tag, idx >= 0 ? LIMIT_LINES[idx] : 35, idx >= 0 ? LIMIT_CHARS[idx] : 4000,
                idx >= 0 ? LIMIT_DEPTH[idx] : 5);
    }

    private static synchronized void begin(String tag, int lines, int chars, int depth) {
        curTag = tag;
        curBuf = new StringBuilder(2048);
        curLines = 0;
        curChars = 0;
        curDepth = depth;
        curTruncated = false;
        curLimitLines = Math.min(lines, Math.max(0, MAX_TOTAL_LINES - totalLines));
        curLimitChars = Math.min(chars, Math.max(0, MAX_TOTAL_CHARS - totalChars));
    }

    private static void emit(String s) {
        if (curBuf == null) return;
        if (curLines >= curLimitLines || curChars >= curLimitChars) {
            curTruncated = true;
            return;
        }
        String line = TAG_LOG + curTag + " " + s;
        line = oneLine(line, MAX_LINE_CHARS);
        curBuf.append(line).append('\n');
        curLines++;
        curChars += line.length() + 1;
        totalLines++;
        totalChars += line.length() + 1;
    }

    private static void flush() {
        StringBuilder b = curBuf;
        String tag = curTag;
        int lines = curLines;
        int chars = curChars;
        boolean trunc = curTruncated;
        curBuf = null;
        if (b == null || lines <= 0) return;
        String all = b.toString();
        try {
            int off = 0;
            while (off < all.length()) {
                int end = Math.min(all.length(), off + 3200);
                if (end < all.length()) {
                    int nl = all.lastIndexOf('\n', end);
                    if (nl > off) end = nl + 1;
                }
                IslandGlass.always(all.substring(off, end));
                off = end;
            }
        } catch (Throwable ignored) {
        }
        try {
            Log.i(TAG, "ccprobe flush tag=" + tag + " lines=" + lines + " chars=" + chars
                    + (trunc ? " truncated" : ""));
        } catch (Throwable ignored) {
        }
    }

    private static void logLine(String msg) {
        try {
            Log.i(TAG, TAG_LOG + msg);
        } catch (Throwable ignored) {
        }
        try {
            IslandGlass.always(TAG_LOG + msg);
        } catch (Throwable ignored) {
        }
    }

    private static String oneLine(String s, int max) {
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
