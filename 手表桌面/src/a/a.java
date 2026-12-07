/*
 * Copyright (C) 2026 lalaki
 *
 * This file is part of LaLauncher.
 * SPDX-License-Identifier: GPL-2.0-only
 *
 * 手表适配版（Archos teemo 240x240 方屏）：
 * 基于 lalakii/LaLauncher 2.2 修改 —— 每行图标数由 3 改为 2，
 * 图标放大（40px -> 66px），一屏恰好 2 行共 4 个，上下滑动浏览；
 * 应用名单行省略，防长名换行撑乱布局；
 * 纯黑背景（OLED 防烧屏+省电），nosensor 锁定方向
 * （本机加速度计轴向与面板不一致，跟随传感器会转错方向）。
 *
 * v31：ANR 根治（排序 Comparator 禁 IPC，label 预缓存）+ 装卸 app 500ms 防抖重建
 *
 * v35：自定义文件夹（用户自选应用、自定名字、持久化）
 *
 * v36：文件夹交互全面修正
 *  - 自定义文件夹格统一放主列表**末尾**（不再夹在核心应用后面）。
 *  - 「系统应用」降级为普通文件夹：首启一次性把系统应用收进名为
 *    「系统应用」的普通文件夹（sys_seeded 标记，只做一次，删了不会再生），
 *    之后与自建文件夹完全同权：可放应用、可移出、可改名、可删除。
 *  - 文件夹内长按应用不再直接移出，改弹菜单：
 *    「放在主屏」/「放入其他文件夹…」（其他文件夹列表 + ＋新建）。
 *  - 主屏长按应用 → 放入文件夹：列表含全部文件夹（含系统应用）。
 */

package a;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class a extends android.app.Activity
        implements View.OnClickListener, View.OnLongClickListener {
    /** 「系统应用」只是 v36 首启种子文件夹的名字，之后就是普通文件夹 */
    private static final String SYS = "\u7cfb\u7edf\u5e94\u7528";   // 系统应用

    Intent t;
    private Handler h;
    private final Runnable rebuild = new Runnable() {
        @Override public void run() { a.this.rebuild(); }
    };
    private String openFolder;         // null=主屏；否则=正打开的文件夹名
    private JSONArray folders;         // [{"n":"名字","a":["pkg/.Act",...]}, ...]
    private SharedPreferences sp;

    @Override
    public void onCreate(android.os.Bundle b) {
        super.onCreate(null);
        if (t == null) {
            h = new Handler();
            sp = getSharedPreferences("lalaki_desk", 0);
            loadFolders();
            IntentFilter f = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
            f.addAction(Intent.ACTION_PACKAGE_REMOVED);
            f.addDataScheme("package");
            registerReceiver(new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    // v31：防抖 500ms，连续装卸只重建一次
                    if (h != null) { h.removeCallbacks(rebuild); h.postDelayed(rebuild, 500); }
                    else a.this.onCreate(null);
                }
            }, f);
        }
        t = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // v36：首启一次性把系统应用收进「系统应用」普通文件夹
        if (sp != null && !sp.getBoolean("sys_seeded", false)) seedSysFolder();
        setTheme(android.R.style.Theme_NoTitleBar);
        buildUi();
    }

    /** v31：重建（防抖后调用） */
    private void rebuild() {
        if (!isFinishing()) buildUi();
    }

    private boolean isSystemApp(String pkg) {
        return pkg.startsWith("com.android.") || pkg.startsWith("com.google.")
                || pkg.contains("cyanogen") || pkg.startsWith("org.cyanogen");
    }

    // ================================================================ 文件夹持久化

    private void loadFolders() {
        JSONArray raw;
        try { raw = new JSONArray(sp.getString("folders", "[]")); }
        catch (Exception e) { raw = new JSONArray(); }
        // v37：同名文件夹合并去重——自愈种子双写竞态产生的重复「系统应用」
        try {
            java.util.LinkedHashMap<String, java.util.LinkedHashSet<String>> m =
                    new java.util.LinkedHashMap<String, java.util.LinkedHashSet<String>>();
            for (int i = 0; i < raw.length(); i++) {
                JSONObject fo = raw.optJSONObject(i);
                if (fo == null) continue;
                String n = fo.optString("n");
                if (n == null || n.length() == 0) continue;
                java.util.LinkedHashSet<String> set = m.get(n);
                if (set == null) { set = new java.util.LinkedHashSet<String>(); m.put(n, set); }
                JSONArray a = fo.optJSONArray("a");
                if (a != null) for (int k = 0; k < a.length(); k++) {
                    String f = a.optString(k);
                    if (f != null && f.length() > 0) set.add(f);
                }
            }
            folders = new JSONArray();
            for (java.util.Map.Entry<String, java.util.LinkedHashSet<String>> e : m.entrySet()) {
                JSONObject fo = new JSONObject();
                fo.put("n", e.getKey());
                JSONArray a = new JSONArray();
                for (String f : e.getValue()) a.put(f);
                fo.put("a", a);
                folders.put(fo);
            }
        } catch (Exception e) { folders = raw; }
    }

    private void saveFolders() {
        sp.edit().putString("folders", folders.toString()).apply();
    }

    /** 按名字找文件夹下标，-1=不存在 */
    private int findFolder(String name) {
        if (name == null) return -1;
        for (int i = 0; i < folders.length(); i++) {
            JSONObject fo = folders.optJSONObject(i);
            if (fo != null && name.equals(fo.optString("n"))) return i;
        }
        return -1;
    }

    /** 应用是否已在某个文件夹里，在则返回文件夹名 */
    private String appInFolder(String flat) {
        for (int i = 0; i < folders.length(); i++) {
            JSONObject fo = folders.optJSONObject(i);
            if (fo == null) continue;
            JSONArray a = fo.optJSONArray("a");
            if (a == null) continue;
            for (int k = 0; k < a.length(); k++)
                if (flat.equals(a.optString(k))) return fo.optString("n");
        }
        return null;
    }

    private void addToFolder(String name, String flat) {
        try {
            int fi = findFolder(name);
            JSONObject fo;
            if (fi < 0) {
                fo = new JSONObject();
                fo.put("n", name);
                fo.put("a", new JSONArray());
                folders.put(fo);
            } else fo = folders.optJSONObject(fi);
            if (fo.optJSONArray("a") == null) fo.put("a", new JSONArray());
            JSONArray a = fo.optJSONArray("a");
            for (int k = 0; k < a.length(); k++)
                if (flat.equals(a.optString(k))) return;   // 已在里面
            a.put(flat);
            saveFolders();
        } catch (Exception ignore) { }
    }

    /** 移出；文件夹空了自动删除 */
    private void removeFromFolder(String name, String flat) {
        try {
            int fi = findFolder(name);
            if (fi < 0) return;
            JSONObject fo = folders.optJSONObject(fi);
            JSONArray a = fo.optJSONArray("a");
            if (a == null) return;
            JSONArray na = new JSONArray();
            for (int k = 0; k < a.length(); k++)
                if (!flat.equals(a.optString(k))) na.put(a.optString(k));
            if (na.length() == 0) folders.remove(fi);
            else fo.put("a", na);
            saveFolders();
        } catch (Exception ignore) { }
    }

    /** 新文件夹默认名：文件夹N（不与已有重名） */
    private String nextDefaultName() {
        return uniqueName("\u6587\u4ef6\u5939" + (folders.length() + 1));   // 文件夹N
    }

    /** 去重：重名时自动加序号 */
    private String uniqueName(String want) {
        if (want == null || want.length() == 0)
            want = "\u6587\u4ef6\u5939";   // 文件夹
        String base = want;
        int k = 2;
        while (findFolder(want) >= 0) want = base + " " + k++;
        return want;
    }

    private static String flatOf(ResolveInfo ri) {
        return new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)
                .flattenToString();
    }

    /**
     * v36：首启一次性种子——把系统应用收进名为「系统应用」的普通文件夹。
     * 只做一次（sys_seeded），用户之后改名/删除/增删它都是普通文件夹操作，不再干预。
     * v37：幂等（已存在同名不再种）+ 数据与标记同一次原子写盘
     *（修复：两次独立 apply 之间进程被杀 → 标记丢失 → 重复种子）。
     */
    private void seedSysFolder() {
        try {
            if (findFolder(SYS) < 0) {   // v37：幂等
                List<ResolveInfo> q = getPackageManager().queryIntentActivities(t, 0);
                final String[] prio = {"com.watch.deepseek", "com.watch.wearcam",
                        "com.watch.clock", "com.watch.toggles", "com.watch.gallery",
                        "com.watch.notify", "com.android.settings"};
                JSONArray a = new JSONArray();
                for (ResolveInfo ri : q) {
                    String pkg = ri.activityInfo.packageName;
                    if ("com.android.gallery3d".equals(pkg)) continue;   // v34：与主屏图库重复，隐藏
                    boolean isPrio = false;
                    for (String p : prio) if (p.equals(pkg)) { isPrio = true; break; }
                    if (!isPrio && isSystemApp(pkg)) a.put(flatOf(ri));
                }
                if (a.length() > 0) {
                    JSONObject fo = new JSONObject();
                    fo.put("n", SYS);
                    fo.put("a", a);
                    folders.put(fo);
                    android.util.Log.d("LaDesk", "seed \u7cfb\u7edf\u5e94\u7528 -> " + a.length() + " apps");
                }
            }
        } catch (Exception ignore) { }
        finally {
            // v37：同一次编辑原子提交，防进程死在两次写盘之间
            sp.edit().putString("folders", folders.toString())
                    .putBoolean("sys_seeded", true).apply();
        }
    }

    // ================================================================ 界面构建

    private void buildUi() {
        int w = getResources().getDisplayMetrics().widthPixels;   // 240
        int ww = 2;                       // 240 方屏：一行 2 个，一屏 2 行共 4 个
        int wm = w / ww;                  // 每格宽 120px
        int ws = (int) (wm * 0.55f);      // 图标 66px（原版 40px，放大更清楚）
        int pd = ws / 4;                  // 图标与文字间距 16px
        int rowPad = w / 14;              // 行顶部留白 17px

        java.util.List<ResolveInfo> q = getPackageManager().queryIntentActivities(t, 0);
        android.util.Log.d("LaDesk", "queryIntentActivities -> " + (q == null ? -1 : q.size()) + " apps, w=" + w);

        // ===== v31：排序前一次性预缓存 label（杜绝 Comparator 里的 n·log n 次 IPC ANR） =====
        final Map<ResolveInfo, String> labels = new HashMap<ResolveInfo, String>();
        for (ResolveInfo ri : q) {
            labels.put(ri, String.valueOf(ri.loadLabel(getPackageManager())));
        }
        // 手表核心 app 排第一屏（一屏仅 4 格，高频 app 必须靠前）
        final String[] prio = {"com.watch.deepseek", "com.watch.wearcam",
                "com.watch.clock", "com.watch.toggles", "com.watch.gallery",
                "com.watch.notify", "com.android.settings"};
        final Map<String, Integer> prioIdx = new HashMap<String, Integer>();
        for (int k = 0; k < prio.length; k++) prioIdx.put(prio[k], k);
        java.util.Collections.sort(q, new java.util.Comparator<ResolveInfo>() {
            @Override public int compare(ResolveInfo a, ResolveInfo b) {
                Integer ia = prioIdx.get(a.activityInfo.packageName);
                Integer ib = prioIdx.get(b.activityInfo.packageName);
                int va = ia == null ? prio.length : ia;
                int vb = ib == null ? prio.length : ib;
                if (va != vb) return va - vb;
                return String.CASE_INSENSITIVE_ORDER.compare(
                        labels.get(a), labels.get(b));   // 纯内存比较，零 IPC
            }
        });

        // ===== 主列表：v34 隐藏重复相册；在文件夹里的应用不出现在主屏 =====
        List<ResolveInfo> main = new ArrayList<ResolveInfo>();
        for (ResolveInfo ri : q) {
            String pkg = ri.activityInfo.packageName;
            if ("com.android.gallery3d".equals(pkg)) continue;   // v34 去重
            if (appInFolder(flatOf(ri)) != null) continue;       // 在文件夹里
            main.add(ri);
        }

        // ===== v36：格序列 = 主列表 + 全部文件夹格（统一放最末尾） =====
        List<Object> cells = new ArrayList<Object>();
        for (ResolveInfo ri : main) cells.add(ri);
        for (int k = 0; k < folders.length(); k++) {
            JSONObject fo = folders.optJSONObject(k);
            String n = fo == null ? null : fo.optString("n");
            if (n != null && n.length() > 0) cells.add(n);
        }

        LinearLayout y = new LinearLayout(this);
        LinearLayout l = null;
        y.setOrientation(LinearLayout.VERTICAL);

        for (int i = 0; i < cells.size(); i++) {
            if (i % ww == 0) {
                l = new LinearLayout(this);
                l.setPadding(0, rowPad, 0, 0);
                y.addView(l);
            }
            Object c = cells.get(i);
            if (c instanceof String) {          // 文件夹格
                TextView v = cellBase((String) c, wm, ws, pd, paintIcon("folder", ws));
                v.setTag(c);
                v.setOnLongClickListener(this);
                l.addView(v);
            } else {                            // 应用格
                ResolveInfo ri = (ResolveInfo) c;
                l.addView(makeCell(ri, wm, ws, pd, labels.get(ri)));
            }
        }
        setContentView(wrap(y));
    }

    /** 文件夹视图（返回键回主屏） */
    private void buildFolderUi() {
        int w = getResources().getDisplayMetrics().widthPixels;
        int ww = 2, wm = w / ww, ws = (int) (wm * 0.55f), pd = ws / 4, rowPad = w / 14;

        int fi = findFolder(openFolder);
        if (fi < 0) { openFolder = null; buildUi(); return; }
        JSONObject fo = folders.optJSONObject(fi);
        JSONArray arr = fo.optJSONArray("a");
        if (arr == null) { folders.remove(fi); saveFolders(); openFolder = null; buildUi(); return; }

        // 已卸载的应用剔除（getActivityInfo 抛 NameNotFoundException）
        List<String> keep = new ArrayList<String>();
        List<Object[]> show = new ArrayList<Object[]>();   // [ComponentName, label]
        for (int i = 0; i < arr.length(); i++) {
            String flat = arr.optString(i);
            ComponentName cn = ComponentName.unflattenFromString(flat);
            if (cn == null) continue;
            String lb = labelOf(cn);
            if (lb == null) continue;   // 已卸载
            keep.add(flat);
            show.add(new Object[]{cn, lb});
        }
        if (keep.isEmpty()) {   // 空文件夹直接删除回主屏
            folders.remove(fi);
            saveFolders();
            openFolder = null;
            buildUi();
            return;
        }
        if (keep.size() != arr.length()) {   // 有剔除，写回
            JSONArray na = new JSONArray();
            for (String s : keep) na.put(s);
            try { fo.put("a", na); } catch (Exception ignore) { }
            saveFolders();
        }

        LinearLayout y = new LinearLayout(this);
        y.setOrientation(LinearLayout.VERTICAL);
        LinearLayout l = null;
        for (int i = 0; i < show.size(); i++) {
            if (i % ww == 0) {
                l = new LinearLayout(this);
                l.setPadding(0, rowPad, 0, 0);
                y.addView(l);
            }
            Object[] o = show.get(i);
            l.addView(makeFolderAppCell((ComponentName) o[0], (String) o[1], wm, ws, pd));
        }
        setContentView(wrap(y));
    }

    /** 应用 label，已卸载返回 null */
    private String labelOf(ComponentName cn) {
        try {
            return String.valueOf(getPackageManager()
                    .getActivityInfo(cn, 0).loadLabel(getPackageManager()));
        } catch (Exception e) { return null; }
    }

    private View wrap(LinearLayout y) {
        ScrollView s = new ScrollView(this);
        // OLED 纯黑背景：黑色像素不发光，省电且大幅减缓烧屏
        s.setBackgroundColor(0xff000000);
        s.addView(y);
        return s;
    }

    /** 应用格公共底座：文字+图标+点击 */
    private TextView cellBase(String label, int wm, int ws, int pd, Drawable d) {
        TextView v = new TextView(this);
        v.setWidth(wm);
        v.setGravity(Gravity.CENTER_HORIZONTAL);
        v.setSingleLine();
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setText(label);
        d.setBounds(0, 0, ws, ws);
        v.setCompoundDrawables(null, d, null, null);
        v.setCompoundDrawablePadding(pd);
        v.setOnClickListener(this);
        return v;
    }

    private TextView makeCell(ResolveInfo ri, int wm, int ws, int pd, String label) {
        TextView v = cellBase(label, wm, ws, pd, paintIconOr(ri, ws));
        v.setTag(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
        v.setOnLongClickListener(this);
        return v;
    }

    /** 文件夹内的应用格（只有 ComponentName，无 ResolveInfo） */
    private TextView makeFolderAppCell(ComponentName cn, String label, int wm, int ws, int pd) {
        Drawable d = paintIcon(cn.getPackageName(), ws);   // 现代图标优先
        if (d == null) {
            try { d = getPackageManager().getActivityIcon(cn); }
            catch (Exception e) { d = paintIcon("folder", ws); }
        }
        TextView v = cellBase(label, wm, ws, pd, d);
        v.setTag(cn);
        v.setOnLongClickListener(this);
        return v;
    }

    /** 现代图标优先，无映射回退应用原图标 */
    private Drawable paintIconOr(ResolveInfo ri, int ws) {
        Drawable d = paintIcon(ri.activityInfo.packageName, ws);
        return d != null ? d : ri.loadIcon(getPackageManager());
    }

    // ================================================================ 点击 / 长按

    @Override
    public void onClick(View v) {
        Object tag = v.getTag();
        if (tag instanceof String) {       // 文件夹格
            openFolder = (String) tag;
            buildFolderUi();
            return;
        }
        // v33 修复：绝不能用 t.setComponent(...) 启动——那会把组件写进查询用的
        // Intent t，之后 queryIntentActivities(t) 只剩最后启动的那一个应用。
        // 启动一律用全新 Intent，t 保持纯净。
        Intent launch = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent((ComponentName) tag)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(launch);
    }

    @Override
    public boolean onLongClick(View v) {
        Object tag = v.getTag();
        if (tag instanceof String) { folderMenu((String) tag); return true; }
        if (tag instanceof ComponentName) {
            ComponentName cn = (ComponentName) tag;
            if (openFolder == null) pickFolder(cn, null);   // 主屏：放入文件夹
            else inFolderAppMenu(cn);                       // 文件夹内：菜单（v36）
            return true;
        }
        return false;
    }

    /** v36：文件夹内长按应用 → 菜单：放在主屏 / 放入其他文件夹 */
    private void inFolderAppMenu(final ComponentName cn) {
        final String label = labelOf(cn);
        new AlertDialog.Builder(this)
                .setTitle(label == null ? "" : label)
                .setItems(new String[]{
                        "\u653e\u5728\u4e3b\u5c4f",                 // 放在主屏
                        "\u653e\u5165\u5176\u4ed6\u6587\u4ef6\u5939\u2026"  // 放入其他文件夹…
                }, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (w == 0) {
                            String was = openFolder;
                            removeFromFolder(was, cn.flattenToString());
                            refreshAfterChange(was);
                        } else {
                            pickFolder(cn, openFolder);
                        }
                    }
                }).show();
    }

    /**
     * 选择放入哪个文件夹。
     * exclude=当前所在文件夹（从文件夹内移动时排除它），null=从主屏放入。
     */
    private void pickFolder(final ComponentName cn, final String exclude) {
        final String flat = cn.flattenToString();
        final List<String> names = new ArrayList<String>();
        for (int i = 0; i < folders.length(); i++) {
            JSONObject fo = folders.optJSONObject(i);
            String n = fo == null ? null : fo.optString("n");
            if (n != null && n.length() > 0 && !n.equals(exclude)) names.add(n);
        }
        String[] items = new String[names.size() + 1];
        names.toArray(items);
        items[names.size()] = "\uff0b \u65b0\u5efa\u6587\u4ef6\u5939";   // ＋ 新建文件夹
        new AlertDialog.Builder(this)
                .setTitle("\u653e\u5165\u6587\u4ef6\u5939")   // 放入文件夹
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (w == names.size()) askNewFolderName(flat, exclude);
                        else {
                            addToFolder(names.get(w), flat);
                            if (exclude != null) removeFromFolder(exclude, flat);
                            refreshAfterChange(exclude);
                        }
                    }
                }).show();
    }

    /**
     * 新建文件夹并放入应用（名字自定，默认「文件夹N」）。
     * from=从哪个文件夹移出（null=主屏直接放入）。
     */
    private void askNewFolderName(final String flat, final String from) {
        final EditText et = new EditText(this);
        et.setText(nextDefaultName());
        new AlertDialog.Builder(this)
                .setTitle("\u6587\u4ef6\u5939\u540d\u5b57")   // 文件夹名字
                .setView(et)
                .setPositiveButton("\u786e\u5b9a", new DialogInterface.OnClickListener() {   // 确定
                    @Override public void onClick(DialogInterface d, int w) {
                        addToFolder(uniqueName(et.getText().toString().trim()), flat);
                        if (from != null) removeFromFolder(from, flat);
                        refreshAfterChange(from);
                    }
                })
                .setNegativeButton("\u53d6\u6d88", null)   // 取消
                .show();
    }

    /** v36：文件夹内容变化后的刷新。wasFolder 变空删除则回主屏，否则留在该文件夹视图 */
    private void refreshAfterChange(String wasFolder) {
        if (wasFolder == null) { rebuild(); return; }
        if (findFolder(wasFolder) < 0) { openFolder = null; buildUi(); }
        else buildFolderUi();
    }

    /** 长按文件夹格：重命名 / 删除 */
    private void folderMenu(final String name) {
        new AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(new String[]{
                        "\u91cd\u547d\u540d",            // 重命名
                        "\u5220\u9664\u6587\u4ef6\u5939" // 删除文件夹
                }, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (w == 0) renameFolder(name);
                        else confirmDelete(name);
                    }
                }).show();
    }

    private void renameFolder(final String old) {
        final int fi = findFolder(old);
        if (fi < 0) return;
        final EditText et = new EditText(this);
        et.setText(old);
        new AlertDialog.Builder(this)
                .setTitle("\u6587\u4ef6\u5939\u540d\u5b57")   // 文件夹名字
                .setView(et)
                .setPositiveButton("\u786e\u5b9a", new DialogInterface.OnClickListener() {   // 确定
                    @Override public void onClick(DialogInterface d, int w) {
                        String n = et.getText().toString().trim();
                        if (n.length() == 0 || n.equals(old)) return;
                        if (findFolder(n) >= 0) return;   // 重名不生效
                        JSONObject fo = folders.optJSONObject(fi);
                        if (fo == null) return;
                        try { fo.put("n", n); } catch (Exception ignore) { return; }
                        saveFolders();
                        rebuild();
                    }
                })
                .setNegativeButton("\u53d6\u6d88", null)   // 取消
                .show();
    }

    private void confirmDelete(final String name) {
        new AlertDialog.Builder(this)
                .setTitle("\u5220\u9664\u6587\u4ef6\u5939\u300c" + name + "\u300d\uff1f")   // 删除文件夹「x」？
                .setMessage("\u91cc\u9762\u7684\u5e94\u7528\u4f1a\u56de\u5230\u4e3b\u5c4f")   // 里面的应用会回到主屏
                .setPositiveButton("\u5220\u9664", new DialogInterface.OnClickListener() {   // 删除
                    @Override public void onClick(DialogInterface d, int w) {
                        int fi = findFolder(name);
                        if (fi >= 0) { folders.remove(fi); saveFolders(); }
                        rebuild();
                    }
                })
                .setNegativeButton("\u53d6\u6d88", null)   // 取消
                .show();
    }

    @Override
    public void onBackPressed() {
        if (openFolder != null) {   // 文件夹内返回主屏，不退出桌面
            openFolder = null;
            buildUi();
        }
        // v32：主屏按返回什么都不做。
        // 原来调 super.onBackPressed() 会把桌面 Activity finish 掉 → 黑屏，
        // 需再按 HOME 才重新拉起桌面（用户实测：单击返回变黑屏、双击回桌面）。
        // launcher 无处可退，返回键就该是空操作。
    }

    // ================================================================ 现代图标
    // Material 风格代码绘制，替换移植包陈旧的系统原生图标。
    // 包名匹配不到时自动回退原图标，纯视觉层零风险。

    private static final int T_GEAR = 0, T_PHONE = 1, T_CLOCK = 2, T_GALLERY = 3,
            T_MMS = 4, T_CAMERA = 5, T_CHAT = 6, T_CONTACTS = 7, T_FILES = 8,
            T_CALC = 9, T_TERM = 10, T_LEAF = 11, T_WIFI = 12, T_BELL = 13, T_SWITCH = 14,
            T_FOLDER = 15;

    private static java.util.Map<String, int[]> sIcons;
    private static java.util.Map<String, int[]> iconMap() {
        if (sIcons == null) {
            sIcons = new java.util.HashMap<String, int[]>();
            sIcons.put("com.android.settings", new int[]{0xFF546E7A, T_GEAR});
            sIcons.put("com.android.dialer", new int[]{0xFF43A047, T_PHONE});
            sIcons.put("com.android.contacts", new int[]{0xFF00897B, T_CONTACTS});
            sIcons.put("com.android.deskclock", new int[]{0xFF3949AB, T_CLOCK});
            sIcons.put("com.android.gallery3d", new int[]{0xFF8E24AA, T_GALLERY});
            sIcons.put("com.android.mms", new int[]{0xFF1E88E5, T_MMS});
            sIcons.put("com.android.calculator2", new int[]{0xFF6D4C41, T_CALC});
            sIcons.put("com.watch.wearcam", new int[]{0xFF455A64, T_CAMERA});
            sIcons.put("com.watch.deepseek", new int[]{0xFF4D6BFE, T_CHAT});
            sIcons.put("com.watch.clock", new int[]{0xFF26C6DA, T_CLOCK});
            sIcons.put("com.watch.gallery", new int[]{0xFF8E24AA, T_GALLERY});
            sIcons.put("com.watch.notify", new int[]{0xFFFF7043, T_BELL});
            sIcons.put("com.watch.toggles", new int[]{0xFF00897B, T_SWITCH});
            sIcons.put("me.zhanghai.android.files", new int[]{0xFFF4511E, T_FILES});
            sIcons.put("com.ttxapps.wifiadb", new int[]{0xFF263238, T_TERM});
            sIcons.put("com.oasisfeng.greenify", new int[]{0xFF2E7D32, T_LEAF});
            sIcons.put("folder", new int[]{0xFF37474F, T_FOLDER});   // v31：文件夹
        }
        return sIcons;
    }

    /** 绘制现代图标；包名无映射返回 null（调用方回退原图标） */
    private Drawable paintIcon(String pkg, int size) {
        int[] spec = iconMap().get(pkg);
        if (spec == null) return null;
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(size, size,
                android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(b);
        android.graphics.Paint p = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        // 圆角方块背景
        p.setColor(spec[0]);
        c.drawRoundRect(0, 0, size, size, size * 0.22f, size * 0.22f, p);
        p.setColor(0xFFFFFFFF);
        p.setStyle(android.graphics.Paint.Style.STROKE);
        p.setStrokeWidth(size * 0.075f);
        p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        p.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        float cx = size / 2f, cy = size / 2f, r = size * 0.28f;
        switch (spec[1]) {
            case T_GEAR:   // 齿轮：8 齿 + 圆环
                p.setStyle(android.graphics.Paint.Style.FILL);
                android.graphics.RectF gr = new android.graphics.RectF(
                        cx - r * 0.55f, cy - r * 0.55f, cx + r * 0.55f, cy + r * 0.55f);
                for (int k = 0; k < 8; k++) {
                    c.save();
                    c.rotate(k * 45f, cx, cy);
                    c.drawRoundRect(gr, size * 0.04f, size * 0.04f, p);
                    c.restore();
                }
                c.drawCircle(cx, cy, r * 0.88f, p);
                p.setColor(spec[0]);
                c.drawCircle(cx, cy, r * 0.42f, p);
                break;
            case T_PHONE:  // 听筒：粗弧 + 圆头
                android.graphics.RectF pr = new android.graphics.RectF(
                        cx - r, cy - r, cx + r, cy + r);
                p.setStrokeWidth(size * 0.13f);
                c.drawArc(pr, 25f, 130f, false, p);
                break;
            case T_CLOCK:  // 表盘 + 12:00/3:00 指针
                c.drawCircle(cx, cy, r, p);
                c.drawLine(cx, cy, cx, cy - r * 0.55f, p);
                c.drawLine(cx, cy, cx + r * 0.78f, cy, p);
                break;
            case T_GALLERY:  // 两山 + 太阳
                android.graphics.Path m = new android.graphics.Path();
                m.moveTo(cx - r * 1.15f, cy + r * 0.95f);
                m.lineTo(cx - r * 0.45f, cy - r * 0.35f);
                m.lineTo(cx + r * 0.15f, cy + r * 0.4f);
                m.lineTo(cx + r * 0.5f, cy - r * 0.05f);
                m.lineTo(cx + r * 1.15f, cy + r * 0.95f);
                c.drawPath(m, p);
                c.drawCircle(cx + r * 0.6f, cy - r * 0.55f, r * 0.28f, p);
                break;
            case T_MMS:    // 信封
                android.graphics.RectF er = new android.graphics.RectF(
                        cx - r, cy - r * 0.72f, cx + r, cy + r * 0.72f);
                c.drawRoundRect(er, size * 0.06f, size * 0.06f, p);
                android.graphics.Path fl = new android.graphics.Path();
                fl.moveTo(cx - r, cy - r * 0.72f);
                fl.lineTo(cx, cy + r * 0.12f);
                fl.lineTo(cx + r, cy - r * 0.72f);
                c.drawPath(fl, p);
                break;
            case T_CAMERA: // 相机机身 + 镜头
                android.graphics.RectF cr = new android.graphics.RectF(
                        cx - r, cy - r * 0.62f, cx + r, cy + r * 0.62f);
                c.drawRoundRect(cr, size * 0.1f, size * 0.1f, p);
                c.drawCircle(cx, cy, r * 0.38f, p);
                break;
            case T_CHAT:   // 对话气泡
                android.graphics.RectF br = new android.graphics.RectF(
                        cx - r, cy - r * 0.85f, cx + r, cy + r * 0.5f);
                c.drawRoundRect(br, size * 0.14f, size * 0.14f, p);
                android.graphics.Path tl = new android.graphics.Path();
                tl.moveTo(cx - r * 0.3f, cy + r * 0.5f);
                tl.lineTo(cx - r * 0.1f, cy + r * 0.95f);
                tl.lineTo(cx + r * 0.15f, cy + r * 0.5f);
                p.setStyle(android.graphics.Paint.Style.FILL);
                c.drawPath(tl, p);
                break;
            case T_CONTACTS: // 人像：头 + 肩
                c.drawCircle(cx, cy - r * 0.35f, r * 0.36f, p);
                android.graphics.RectF sh = new android.graphics.RectF(
                        cx - r * 0.62f, cy + r * 0.15f, cx + r * 0.62f, cy + r * 1.3f);
                c.drawArc(sh, 180f, 180f, false, p);
                break;
            case T_FILES:  // 文件夹
                android.graphics.Path fd = new android.graphics.Path();
                fd.moveTo(cx - r, cy - r * 0.55f);
                fd.lineTo(cx - r * 0.1f, cy - r * 0.55f);
                fd.lineTo(cx + r * 0.15f, cy - r * 0.3f);
                fd.lineTo(cx + r, cy - r * 0.3f);
                fd.lineTo(cx + r, cy + r * 0.7f);
                fd.lineTo(cx - r, cy + r * 0.7f);
                fd.close();
                c.drawPath(fd, p);
                break;
            case T_FOLDER:  // v31：文件夹（和 T_FILES 同形，底色区分）
                android.graphics.Path f2 = new android.graphics.Path();
                f2.moveTo(cx - r, cy - r * 0.55f);
                f2.lineTo(cx - r * 0.1f, cy - r * 0.55f);
                f2.lineTo(cx + r * 0.15f, cy - r * 0.3f);
                f2.lineTo(cx + r, cy - r * 0.3f);
                f2.lineTo(cx + r, cy + r * 0.7f);
                f2.lineTo(cx - r, cy + r * 0.7f);
                f2.close();
                c.drawPath(f2, p);
                break;
            case T_CALC:   // 计算器网格
                float g = r * 0.52f;
                for (int yy = -1; yy <= 1; yy++)
                    for (int xx = -1; xx <= 1; xx++)
                        if (!(xx == 0 && yy == 1))
                            c.drawCircle(cx + xx * g, cy + yy * g, r * 0.2f, p);
                break;
            case T_TERM:   // 终端 >_
                android.graphics.Path tp = new android.graphics.Path();
                tp.moveTo(cx - r * 0.7f, cy - r * 0.6f);
                tp.lineTo(cx - r * 0.1f, cy);
                tp.lineTo(cx - r * 0.7f, cy + r * 0.6f);
                c.drawPath(tp, p);
                c.drawLine(cx + r * 0.1f, cy + r * 0.6f, cx + r * 0.7f, cy + r * 0.6f, p);
                break;
            case T_LEAF:   // 叶子
                android.graphics.Path lp = new android.graphics.Path();
                lp.moveTo(cx - r * 0.8f, cy + r * 0.8f);
                lp.quadTo(cx - r * 0.9f, cy - r * 0.9f, cx + r * 0.85f, cy - r * 0.85f);
                lp.quadTo(cx + r * 0.8f, cy + r * 0.9f, cx - r * 0.8f, cy + r * 0.8f);
                c.drawPath(lp, p);
                break;
            case T_BELL:  // 铃铛：上半圆钟身 + 底沿 + 铃舌
                c.drawArc(new android.graphics.RectF(cx - r * 0.75f, cy - r * 0.75f,
                        cx + r * 0.75f, cy + r * 0.75f), 180f, 180f, false, p);
                c.drawLine(cx - r * 0.75f, cy, cx - r * 0.75f, cy + r * 0.5f, p);
                c.drawLine(cx + r * 0.75f, cy, cx + r * 0.75f, cy + r * 0.5f, p);
                c.drawLine(cx - r * 0.95f, cy + r * 0.5f, cx + r * 0.95f, cy + r * 0.5f, p);
                c.drawCircle(cx, cy + r * 0.72f, r * 0.15f, p);
                break;
            case T_SWITCH: // 开关：轨道 + 圆钮（钮靠右=开）
                android.graphics.RectF tr = new android.graphics.RectF(cx - r * 1.0f,
                        cy - r * 0.45f, cx + r * 1.0f, cy + r * 0.45f);
                c.drawRoundRect(tr, r * 0.45f, r * 0.45f, p);
                c.drawCircle(cx + r * 0.5f, cy, r * 0.32f, p);
                break;
            case T_WIFI:   // WiFi 弧
                for (int k = 0; k < 3; k++)
                    c.drawArc(new android.graphics.RectF(cx - r * (0.95f - k * 0.3f),
                            cy + r * 0.25f - r * (0.95f - k * 0.3f),
                            cx + r * (0.95f - k * 0.3f),
                            cy + r * 0.25f + r * (0.95f - k * 0.3f)), 225f, 90f, false, p);
                break;
        }
        return new android.graphics.drawable.BitmapDrawable(getResources(), b);
    }
}
